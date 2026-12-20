#!/usr/bin/env python3
"""
DeltaBox ML Service - Flask REST API
Serves race predictions from the v3 RF model with an empirical prediction interval.
"""

import os
import sys
import json
import hmac
import logging
import pandas as pd
from typing import Dict, Any, List, Optional
from flask import Flask, request, jsonify
from flask_cors import CORS
import psycopg2
from psycopg2 import pool as psycopg2_pool
from deltabox_ml.features import (
    FEATURE_NAMES,
    DriverNotFound,
    RaceNotFound,
    build_features_for_race,
)

# Configure logging
logging.basicConfig(
    level=logging.INFO,
    format='%(asctime)s - %(name)s - %(levelname)s - %(message)s'
)
logger = logging.getLogger(__name__)

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
MODELS_DIR = os.path.join(BASE_DIR, "models")

# Add script directories to path. The Render ML service runs from ml-service/,
# while the FastF1 telemetry script is shared with the backend ML folder.
SCRIPT_DIRS = [
    os.path.join(BASE_DIR, "scripts"),
    os.path.abspath(os.path.join(BASE_DIR, "..", "backend", "ml", "scripts")),
]
for script_dir in SCRIPT_DIRS:
    if os.path.isdir(script_dir) and script_dir not in sys.path:
        sys.path.insert(0, script_dir)

# Initialize Flask app
app = Flask(__name__)
ml_service_token = os.getenv("ML_SERVICE_TOKEN")
ml_auth_disabled = os.getenv("ML_AUTH_DISABLED", "").lower() == "true"
if ml_service_token:
    logger.warning("ML service internal token authentication is enabled")
elif ml_auth_disabled:
    logger.warning("ML service internal token authentication is disabled for local development")
else:
    logger.warning("ML_SERVICE_TOKEN is not configured; protected ML routes will return 503")

CORS(app, resources={
    r"/*": {
        "origins": "*",
        "methods": ["GET", "POST", "OPTIONS"],
        "allow_headers": ["Content-Type", "Authorization"]
    }
})


@app.before_request
def require_internal_token():
    if request.method == "GET" and request.path == "/health":
        return None
    if not ml_service_token:
        if ml_auth_disabled:
            return None
        return jsonify({"error": "ml_service_token_not_configured"}), 503
    if not hmac.compare_digest(request.headers.get("X-Internal-Token", ""), ml_service_token):
        return jsonify({"error": "unauthorized"}), 401
    return None

# Global model cache
models = {}
v3_models_loaded = False
v3_pool = None
v3_database_url = os.getenv("DATABASE_URL")
interval_v3 = None
interval_v3_loaded = False

os.makedirs(MODELS_DIR, exist_ok=True)
logger.info(f"Models directory: {MODELS_DIR}")


def load_v3_models():
    """Load v3 models only when their feature contract exactly matches."""
    global v3_models_loaded
    try:
        import joblib

        with open(os.path.join(MODELS_DIR, "feature_names_v3.json"), encoding="utf-8") as file:
            feature_names = json.load(file)
        if feature_names != FEATURE_NAMES:
            logger.error("V3 feature names do not match the shared feature contract")
            v3_models_loaded = False
            return False
        models["rf_v3"] = joblib.load(os.path.join(MODELS_DIR, "rf_v3.joblib"))
        models["xgb_v3"] = joblib.load(os.path.join(MODELS_DIR, "xgb_v3.joblib"))
        models["rf_v3"].n_jobs = 1
        models["feature_names_v3"] = feature_names
        v3_models_loaded = True
        logger.info("V3 models loaded successfully")
        return True
    except Exception as exc:
        logger.error("Error loading v3 models: %s", exc)
        v3_models_loaded = False
        return False


load_v3_models()


def load_interval_v3():
    """Load the empirical 80% prediction interval calibrated on held-out residuals."""
    global interval_v3, interval_v3_loaded
    try:
        with open(os.path.join(MODELS_DIR, "interval_v3.json"), encoding="utf-8") as file:
            data = json.load(file)
        residual_pmf = {
            int(offset): float(fraction)
            for offset, fraction in data["residual_pmf"].items()
        }
        interval_v3 = {
            "q80": float(data["q80"]),
            "validated_coverage": float(data["validated_coverage"]),
            "residual_pmf": residual_pmf,
        }
        interval_v3_loaded = True
        logger.info("V3 prediction interval loaded successfully")
        return True
    except Exception as exc:
        logger.error("Error loading v3 prediction interval: %s", exc)
        interval_v3_loaded = False
        return False


load_interval_v3()


def _get_v3_pool():
    global v3_pool
    if v3_pool is None:
        if not v3_database_url:
            raise psycopg2.OperationalError("DATABASE_URL is not configured")
        v3_pool = psycopg2_pool.SimpleConnectionPool(
            1, 4, dsn=v3_database_url
        )
    return v3_pool


def _run_v3_db_work(work):
    for attempt in range(2):
        connection_pool = None
        connection = None
        try:
            connection_pool = _get_v3_pool()
            connection = connection_pool.getconn()
            result = work(connection)
        except (psycopg2.OperationalError, psycopg2.InterfaceError):
            if connection is not None and connection_pool is not None:
                connection_pool.putconn(connection, close=True)
            if attempt == 1:
                raise
            continue
        except Exception:
            if connection is not None and connection_pool is not None:
                try:
                    connection.rollback()
                except Exception:
                    logger.exception("Failed to roll back v3 database connection")
                finally:
                    connection_pool.putconn(connection)
            raise
        else:
            try:
                connection.rollback()
            finally:
                connection_pool.putconn(connection)
            return result


def _v3_feature_explanation(name, value):
    if not value:
        return f"{name}: Insufficient data"
    if name == "grid_position":
        return f"Grid position: Starting from P{int(value)}"
    if name.endswith("_avg_finish"):
        return f"{name}: Average finish P{float(value):.1f}"
    if name == "career_race_count":
        return f"Career races before target: {int(value)}"
    if name.endswith("_wins"):
        return f"{name}: {int(value)}"
    if name == "career_poles":
        return f"Career poles: {int(value)}"
    if name == "circuit_appearances":
        return f"Circuit appearances: {int(value)}"
    return f"{name}: {value}"


def _run_v3_prediction(features):
    feature_values = pd.DataFrame(
        [[features[name] for name in FEATURE_NAMES]],
        columns=FEATURE_NAMES,
    )
    rf_prediction = float(models["rf_v3"].predict(feature_values)[0])
    xgb_prediction = float(models["xgb_v3"].predict(feature_values)[0])
    rf_prediction = max(1.0, min(22.0, rf_prediction))
    xgb_prediction = max(1.0, min(22.0, xgb_prediction))

    importances = getattr(models["xgb_v3"], "feature_importances_", [])
    ranked = sorted(
        zip(FEATURE_NAMES, importances),
        key=lambda item: item[1],
        reverse=True,
    )
    top_features = [
        {
            "feature": name,
            "importance": round(float(importance), 4),
            "explanation": _v3_feature_explanation(name, features[name]),
        }
        for name, importance in ranked[:3]
    ]

    career_avg = float(features["career_avg_finish"])
    season_avg = float(features["season_avg_finish"])
    recent_avg = float(features["recent_5_avg"])
    trend = calculate_trend(recent_avg, season_avg)
    consistency = 70
    disagreement = abs(rf_prediction - xgb_prediction)
    if disagreement <= 1:
        confidence, confidence_label = 0.85, "HIGH"
    elif disagreement <= 3:
        confidence, confidence_label = 0.65, "MEDIUM"
    elif disagreement <= 5:
        confidence, confidence_label = 0.40, "LOW"
    else:
        confidence, confidence_label = 0.20, "VERY LOW"
    avg_finish = compute_weighted_finish(
        career_avg, season_avg, recent_avg, trend, consistency
    )
    impact = simulate_impact(rf_prediction, avg_finish)
    q80 = interval_v3["q80"]
    interval_low = max(1, round(rf_prediction - q80))
    interval_high = min(22, round(rf_prediction + q80))
    predicted_range = f"P{interval_low}–P{interval_high}"
    insights = get_final_insights(
        get_dynamic_weights(trend, consistency),
        trend,
        career_avg,
        season_avg,
        recent_avg,
    )
    return {
        "rf_prediction": rf_prediction,
        "xgb_prediction": xgb_prediction,
        "insufficient_data": all(
            float(features[name]) == 0
            for name in FEATURE_NAMES
            if name != "grid_position"
        ),
        "confidence": confidence,
        "confidence_label": confidence_label,
        "simulation_impact": impact,
        "final_insight": insights[0] if insights else "",
        "top_features": top_features,
        "predicted_range": predicted_range,
        "interval": {
            "low": interval_low,
            "high": interval_high,
            "coverage_target": 0.8,
            "validated_coverage": interval_v3["validated_coverage"],
            "method": "empirical held-out residuals",
        },
        "probability_distribution": calculate_probability_distribution_from_residuals(
            rf_prediction, interval_v3["residual_pmf"]
        ),
        "trend": trend,
        "uncertainty_factors": calculate_uncertainty_factors(
            confidence * 100, trend, 3.0, impact
        ),
        "performance_breakdown": {
            "career": career_avg,
            "season": season_avg,
            "recent": recent_avg,
            "weighted": avg_finish,
        },
        "applied_weights": get_dynamic_weights(trend, consistency),
        "insights": insights,
        "divergence": get_divergence(career_avg, recent_avg),
        "confidence_reason": generate_confidence_reason(
            career_avg, season_avg, recent_avg, confidence * 100
        ),
        "features": features,
        "model_version": "v3",
    }


def simulate_impact(predicted: float, avg_last5: float) -> str:
    """Determine if prediction is positive, negative, or neutral compared to average"""
    if predicted < avg_last5:
        return "positive"
    if predicted > avg_last5:
        return "negative"
    return "neutral"


def calculate_trend(recent_avg_finish: float, season_avg_finish: float) -> str:
    """Calculate trend based on recent vs season performance"""
    if recent_avg_finish < season_avg_finish - 1:
        return "IMPROVING"
    elif recent_avg_finish > season_avg_finish + 1:
        return "DECLINING"
    else:
        return "STABLE"


def get_dynamic_weights(trend: str, consistency: float) -> Dict[str, float]:
    """Calculate dynamic weights based on trend and consistency"""
    # High consistency + stable trend → trust career more
    if consistency > 90 and trend == "STABLE":
        return {"career": 0.30, "season": 0.45, "recent": 0.25}
    
    # Declining performance → recent matters more
    if trend == "DECLINING":
        return {"career": 0.15, "season": 0.40, "recent": 0.45}
    
    # Improving trend → lean into recent performance
    if trend == "IMPROVING":
        return {"career": 0.15, "season": 0.35, "recent": 0.50}
    
    # Default balanced case
    return {"career": 0.20, "season": 0.50, "recent": 0.30}


def compute_weighted_finish(career_avg: float, season_avg: float, recent_avg: float, 
                            trend: str, consistency: float) -> float:
    """Compute weighted average finish using dynamic multi-timescale model"""
    weights = get_dynamic_weights(trend, consistency)
    return (
        weights["career"] * career_avg +
        weights["season"] * season_avg +
        weights["recent"] * recent_avg
    )


def generate_advanced_insight(weights: Dict[str, float], trend: str, 
                              career_avg: float, season_avg: float, recent_avg: float) -> str:
    """Generate advanced insight with contextual reasoning"""
    parts = []
    
    max_weight = max(weights["career"], weights["season"], weights["recent"])
    
    # Dominant factor
    if max_weight == weights["season"]:
        parts.append("Current season performance is the primary driver of this prediction")
    elif max_weight == weights["recent"]:
        if trend == "DECLINING":
            parts.append("Recent performance decline is heavily influencing the prediction")
        elif trend == "IMPROVING":
            parts.append("Recent improvement is boosting expected performance")
        else:
            parts.append("Recent performance trends are shaping the prediction")
    else:
        parts.append("Strong long-term consistency is stabilizing the prediction")
    
    # Add supporting context
    if abs(career_avg - recent_avg) < 1:
        parts.append("performance across timeframes is well aligned")
    else:
        parts.append("there is variation between long-term and recent performance")
    
    return ", ".join(parts) + "."


def generate_divergence_insight(career_avg: float, recent_avg: float) -> Optional[str]:
    """Generate insight based on divergence between career and recent performance"""
    diff = abs(career_avg - recent_avg)
    
    if diff > 3:
        return "High variance between long-term and recent performance reduces prediction reliability."
    
    if diff > 1.5:
        return "Moderate variation between career and recent performance detected."
    
    return None


def generate_confidence_reason(career_avg: float, season_avg: float, 
                               recent_avg: float, confidence: float) -> str:
    """Generate dynamic confidence reason based on data differences"""
    reasons = []
    
    diff_cr = abs(career_avg - recent_avg)
    diff_sr = abs(season_avg - recent_avg)
    
    if diff_cr > 2:
        reasons.append("high variance between long-term and recent performance")
    
    if diff_sr > 1.5:
        reasons.append("recent form deviates from current season trends")
    
    if confidence < 15:
        reasons.append("overall prediction uncertainty is extremely high")
    
    return ", ".join(reasons) if reasons else "prediction uncertainty due to performance variability"


def get_divergence(career_avg: float, recent_avg: float) -> Dict[str, Any]:
    """Calculate divergence between career and recent performance"""
    diff = abs(career_avg - recent_avg)
    
    return {
        "diff": diff,
        "message": "High divergence detected" if diff > 2 else "Performance is relatively stable"
    }


def get_final_insights(weights: Dict[str, float], trend: str, 
                       career_avg: float, season_avg: float, recent_avg: float) -> List[str]:
    """Combine all insights into a list"""
    main_insight = generate_advanced_insight(weights, trend, career_avg, season_avg, recent_avg)
    divergence_insight = generate_divergence_insight(career_avg, recent_avg)
    
    insights = [main_insight]
    if divergence_insight:
        insights.append(divergence_insight)
    
    return insights


def calculate_uncertainty_factors(confidence: float, trend: str, 
                                  std_last5: float, simulation_impact: str) -> List[str]:
    """Calculate factors contributing to low confidence"""
    factors = []
    
    if confidence < 30:
        factors.append("Low confidence due to limited data or inconsistent performance")
    
    if trend == "DECLINING":
        factors.append("Declining recent performance trend")
    
    if std_last5 > 3:
        factors.append("High performance variance (unstable results)")
    
    if simulation_impact == "negative":
        factors.append("Projected performance drop in simulation")
    
    if confidence < 15:
        factors.append("Outcome variance is very high")
    
    return factors if factors else ["Prediction based on stable performance data"]


def calculate_probability_distribution_from_residuals(
    rf_prediction: float, residual_pmf: Dict[int, float]
) -> List[Dict[str, float]]:
    """Build the finish-position distribution from empirical held-out RF residuals.

    r = round(clamped RF); for each held-out offset k with empirical mass pmf[k],
    that mass lands on clamp(r + k, 1, 22). Same shape/units as the old heuristic:
    a list of {"position": int, "probability": fraction}, summing to 1.0.
    """
    served = round(rf_prediction)
    mass = {position: 0.0 for position in range(1, 23)}
    for offset, fraction in residual_pmf.items():
        position = min(22, max(1, served + offset))
        mass[position] += fraction
    return [
        {"position": position, "probability": mass[position]}
        for position in range(1, 23)
    ]


# ==================== API ENDPOINTS ====================

@app.route('/health', methods=['GET'])
def health_check():
    """Health check endpoint for Render deployment.
    Reports v3 model + prediction-interval readiness and returns 503 when either is
    missing, so Render (or any caller) can tell real unavailability from a slow start.
    """
    ready = v3_models_loaded and interval_v3_loaded

    response = jsonify({
        "status": "ok" if ready else "model_unavailable",
        "models_loaded": ready,
        "models_v3_loaded": v3_models_loaded,
        "interval_loaded": interval_v3_loaded,
        "database_configured": bool(v3_database_url),
        "service": "deltabox-ml-service",
        "version": "1.0.0"
    })
    return response, (200 if ready else 503)


@app.route('/v3/predict', methods=['POST'])
def predict_v3():
    """Compute shared database features and predict with v3 models."""
    if not v3_models_loaded or not interval_v3_loaded:
        return jsonify({"error": "model_unavailable"}), 503
    data = request.get_json(silent=True)
    if not isinstance(data, dict):
        return jsonify({"error": "request JSON object is required"}), 400

    driver_code = data.get("driver_code")
    season = data.get("season")
    round_number = data.get("round")
    grid_position = data.get("grid_position")
    if not isinstance(driver_code, str) or not driver_code.strip():
        return jsonify({"error": "driver_code must be a non-empty string"}), 400
    if (
        isinstance(season, bool)
        or not isinstance(season, int)
        or isinstance(round_number, bool)
        or not isinstance(round_number, int)
    ):
        return jsonify({"error": "season and round must be integers"}), 400
    if (
        isinstance(grid_position, bool)
        or not isinstance(grid_position, int)
        or not 1 <= grid_position <= 22
    ):
        return jsonify({"error": "grid_position must be an integer from 1 to 22"}), 400

    try:
        features = _run_v3_db_work(
            lambda connection: build_features_for_race(
                connection,
                driver_code.strip(),
                season,
                round_number,
                grid_position,
            )
        )
        return jsonify(_run_v3_prediction(features))
    except RaceNotFound as exc:
        return jsonify({"error": "race_not_found", "message": str(exc)}), 404
    except DriverNotFound as exc:
        return jsonify({"error": "driver_not_found", "message": str(exc)}), 404
    except (psycopg2.OperationalError, psycopg2.InterfaceError):
        return jsonify({"error": "database_unavailable"}), 503
    except Exception:
        logger.exception("V3 prediction failed")
        return jsonify({"error": "prediction_failed"}), 500


if __name__ == '__main__':
    port = int(os.environ.get('PORT', 5000))
    app.run(host='0.0.0.0', port=port, debug=False)
