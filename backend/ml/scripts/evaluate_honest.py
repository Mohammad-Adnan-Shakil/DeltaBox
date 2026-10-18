"""Evaluate v2 race-finish models with random and time-based splits."""

import json
import os
import sys
from datetime import datetime

import numpy as np
import pandas as pd
import psycopg2
import xgboost as xgb
from sklearn.ensemble import RandomForestRegressor
from sklearn.metrics import mean_absolute_error, r2_score
from sklearn.model_selection import train_test_split

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from utils.feature_engineering_v2 import build_training_dataset, get_feature_names

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")


DB_HOST = os.getenv("DB_HOST", "localhost")
DB_PORT = os.getenv("DB_PORT", "5432")
DB_NAME = os.getenv("DB_NAME", "deltabox")
DB_USER = os.getenv("DB_USER", "postgres")
DB_PASS = os.getenv("DB_PASS")
REPORT_PATH = os.path.join(os.path.dirname(__file__), "..", "reports", "honest_eval.json")


def create_models():
    return {
        "random_forest": RandomForestRegressor(
            n_estimators=200,
            max_depth=15,
            min_samples_split=5,
            min_samples_leaf=2,
            random_state=42,
            n_jobs=-1,
        ),
        "xgboost": xgb.XGBRegressor(
            n_estimators=300,
            max_depth=7,
            learning_rate=0.05,
            subsample=0.8,
            colsample_bytree=0.8,
            random_state=42,
            n_jobs=-1,
            verbosity=0,
        ),
    }


def metrics(y_true, predictions):
    return {
        "mae": float(mean_absolute_error(y_true, predictions)),
        "r2": float(r2_score(y_true, predictions)),
        "within_3_positions_pct": float(
            np.mean(np.abs(np.asarray(y_true) - np.asarray(predictions)) <= 3) * 100
        ),
    }


def clipped(values):
    return np.clip(np.asarray(values), 1, 22)


def evaluate_models(X_train, y_train, X_test, y_test):
    results = {}
    models = create_models()
    for name, model in models.items():
        model.fit(X_train, y_train)
        predictions = model.predict(X_test)
        results[name] = {
            "metrics": metrics(y_test, predictions),
            "top_5_feature_importances": [
                {"feature": feature, "importance": float(importance)}
                for feature, importance in sorted(
                    zip(X_train.columns, model.feature_importances_),
                    key=lambda item: item[1],
                    reverse=True,
                )[:5]
            ],
        }
    return results


def print_metrics(title, result):
    print(f"{title:<34} "
          f"MAE {result['mae']:.4f} | "
          f"R² {result['r2']:.4f} | "
          f"within ±3 {result['within_3_positions_pct']:.2f}%")


def main():
    if not DB_PASS:
        print("DB_PASS must be set to evaluate the training dataset.", file=sys.stderr)
        return 1

    print("=" * 78)
    print("DeltaBox - HONEST MODEL EVALUATION (v2)")
    print("=" * 78)
    print(f"Evaluation started: {datetime.now().strftime('%Y-%m-%d %H:%M:%S')}")
    print("Connecting to PostgreSQL...")

    conn = psycopg2.connect(
        host=DB_HOST,
        port=DB_PORT,
        database=DB_NAME,
        user=DB_USER,
        password=DB_PASS,
    )
    try:
        df = build_training_dataset(conn)
    finally:
        conn.close()

    feature_names = get_feature_names()
    X = df[feature_names].fillna(0)
    y = df["target_finish_position"].fillna(df["target_finish_position"].median())
    metadata = df[["season_year", "race_date"]].copy()

    valid_indices = X.index
    X = X.loc[valid_indices]
    y = y.loc[valid_indices]
    metadata = metadata.loc[valid_indices]
    if X.isnull().any().any() or y.isnull().any():
        raise ValueError("Dataset still contains null values after preprocessing.")

    random_train, random_test = train_test_split(
        X.index, test_size=0.2, random_state=42
    )
    random_results = evaluate_models(
        X.loc[random_train], y.loc[random_train],
        X.loc[random_test], y.loc[random_test],
    )

    time_train = metadata["season_year"] <= 2024
    time_test = metadata["season_year"] == 2025
    if not time_train.any() or not time_test.any():
        raise ValueError("Time split requires both pre-2025 training rows and 2025 test rows.")

    time_results = evaluate_models(
        X.loc[time_train], y.loc[time_train],
        X.loc[time_test], y.loc[time_test],
    )

    y_2025 = y.loc[time_test]
    grid_predictions = clipped(X.loc[time_test, "grid_position"])
    recent_predictions = X.loc[time_test, "recent_5_avg"].to_numpy()
    recent_predictions = np.where(recent_predictions == 0, grid_predictions, recent_predictions)
    recent_predictions = clipped(recent_predictions)
    baselines = {
        "grid_position": metrics(y_2025, grid_predictions),
        "recent_5_avg_fallback_grid": metrics(y_2025, recent_predictions),
    }

    report = {
        "generated_at": datetime.now().isoformat(),
        "feature_names": feature_names,
        "dataset": {"samples": int(len(df)), "features": len(feature_names)},
        "splits": {
            "random_80_20": {
                "train_samples": len(random_train),
                "test_samples": len(random_test),
                "models": random_results,
            },
            "time_based_2024_to_2025": {
                "train_condition": "season_year <= 2024",
                "test_condition": "season_year == 2025",
                "train_samples": int(time_train.sum()),
                "test_samples": int(time_test.sum()),
                "models": time_results,
                "baselines": baselines,
            },
        },
    }

    os.makedirs(os.path.dirname(REPORT_PATH), exist_ok=True)
    with open(REPORT_PATH, "w", encoding="utf-8") as report_file:
        json.dump(report, report_file, indent=2)

    print(f"Dataset samples: {len(df)} | Features: {len(feature_names)}")
    print()
    print("Random 80/20 split (random_state=42)")
    print(f"  Train samples: {len(random_train)} | Test samples: {len(random_test)}")
    for name, result in random_results.items():
        print_metrics(name, result["metrics"])
    print()
    print("Time-based split (train season_year <= 2024, test season_year == 2025)")
    print(f"  Train samples: {int(time_train.sum())} | Test samples: {int(time_test.sum())}")
    for name, result in time_results.items():
        print_metrics(name, result["metrics"])
        print("  Top 5:", ", ".join(
            f"{item['feature']}={item['importance']:.4f}"
            for item in result["top_5_feature_importances"]
        ))
    print()
    print("2025 baselines")
    for name, result in baselines.items():
        print_metrics(name, result)
    print()
    print(f"Report written to {REPORT_PATH}")
    print("=" * 78)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
