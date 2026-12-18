"""Train and evaluate the shared DeltaBox feature pipeline."""

import argparse
import json
import os
import subprocess
import sys
from collections import Counter
from datetime import datetime, timezone
from importlib import metadata
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
import psycopg2
import xgboost as xgb
from sklearn.ensemble import RandomForestRegressor
from sklearn.metrics import mean_absolute_error, r2_score
from scipy.stats import spearmanr

from deltabox_ml.features import FEATURE_NAMES, build_training_dataset


ROOT = Path(__file__).resolve().parents[1]
CACHE_DIR = ROOT / "training" / ".cache"
MODEL_DIR = ROOT / "models"
REQUIREMENTS = ROOT / "requirements.txt"
VERSION_PACKAGES = {
    "scikit-learn": "scikit-learn",
    "xgboost": "xgboost",
    "numpy": "numpy",
    "pandas": "pandas",
    "joblib": "joblib",
}
RF_PARAMS = {
    "n_estimators": 200,
    "max_depth": 15,
    "min_samples_split": 5,
    "min_samples_leaf": 2,
    "random_state": 42,
    "n_jobs": -1,
}
XGB_PARAMS = {
    "n_estimators": 300,
    "max_depth": 7,
    "learning_rate": 0.05,
    "subsample": 0.8,
    "colsample_bytree": 0.8,
    "random_state": 42,
    "n_jobs": -1,
    "verbosity": 0,
}


def _read_pinned_versions():
    versions = {}
    for line in REQUIREMENTS.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        name, separator, version = line.partition("==")
        if separator and name in VERSION_PACKAGES:
            versions[name] = version
    return versions


def verify_versions(allow_mismatch=False):
    expected = _read_pinned_versions()
    actual = {}
    mismatches = []
    for requirement_name, package_name in VERSION_PACKAGES.items():
        expected_version = expected.get(requirement_name)
        if expected_version is None:
            continue
        try:
            installed = metadata.version(package_name)
        except metadata.PackageNotFoundError:
            installed = "not installed"
        actual[requirement_name] = installed
        if installed != expected_version:
            mismatches.append(
                f"{requirement_name}: required {expected_version}, installed {installed}"
            )
    if mismatches and not allow_mismatch:
        raise RuntimeError(
            "Installed ML library versions do not match requirements.txt:\n- "
            + "\n- ".join(mismatches)
            + "\nInstall the pinned versions or pass --allow-version-mismatch."
        )
    return expected, actual, mismatches


def _connect():
    password = os.getenv("DB_PASS")
    if not password:
        raise RuntimeError(
            "DB_PASS is unset. Set DB_PASS in the terminal before running training."
        )
    return psycopg2.connect(
        host=os.getenv("DB_HOST", "localhost"),
        port=os.getenv("DB_PORT", "5432"),
        database=os.getenv("DB_NAME", "deltabox"),
        user=os.getenv("DB_USER", "postgres"),
        password=password,
    )


def load_or_build_dataset(conn, rebuild=False):
    parquet_path = CACHE_DIR / "dataset.parquet"
    csv_path = CACHE_DIR / "dataset.csv"
    if not rebuild:
        if parquet_path.exists():
            return pd.read_parquet(parquet_path), parquet_path
        if csv_path.exists():
            return pd.read_csv(csv_path, parse_dates=["race_date"]), csv_path

    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    dataset = build_training_dataset(conn, min_season=2010)
    try:
        dataset.to_parquet(parquet_path, index=False)
        return dataset, parquet_path
    except (ImportError, ModuleNotFoundError):
        dataset.to_csv(csv_path, index=False)
        return dataset, csv_path


def _prepare(dataset, train_mask=None, test_mask=None):
    if train_mask is None:
        train_mask = pd.Series(True, index=dataset.index)
    if test_mask is None:
        test_mask = pd.Series(True, index=dataset.index)
    train = dataset.loc[train_mask].copy()
    test = dataset.loc[test_mask].copy()
    X_train = train[FEATURE_NAMES].fillna(0)
    y_train = train["target_finish_position"].fillna(
        train["target_finish_position"].median()
    )
    X_test = test[FEATURE_NAMES].fillna(0)
    y_test = test["target_finish_position"]
    return train, test, X_train, y_train, X_test, y_test


def spearman_per_race_mean(dataset, predictions):
    """Return mean Spearman correlation of predicted and actual race order."""
    values = dataset.copy()
    values["_prediction"] = np.asarray(predictions)
    correlations = []
    for _, race in values.groupby(["season_year", "race_date"], sort=False):
        if len(race) < 2:
            continue
        predicted_rank = race["_prediction"].rank(method="average")
        actual_rank = race["target_finish_position"].rank(method="average")
        if predicted_rank.nunique() < 2 or actual_rank.nunique() < 2:
            continue
        correlations.append(float(predicted_rank.corr(actual_rank)))
    return float(np.mean(correlations)) if correlations else 0.0


def podium_precision(dataset, predictions):
    """Return mean per-race precision of the predicted top three."""
    values = dataset.copy()
    values["_prediction"] = np.asarray(predictions)
    precisions = []
    for _, race in values.groupby(["season_year", "race_date"], sort=False):
        if len(race) < 3:
            continue
        predicted_top_three = race.nsmallest(3, "_prediction")
        precisions.append(float((predicted_top_three["target_finish_position"] <= 3).mean()))
    return float(np.mean(precisions)) if precisions else 0.0


def _metrics(test, predictions):
    return {
        "mae": float(mean_absolute_error(test["target_finish_position"], predictions)),
        "r2": float(r2_score(test["target_finish_position"], predictions)),
        "spearman_per_race_mean": spearman_per_race_mean(test, predictions),
        "podium_precision": podium_precision(test, predictions),
    }


def _served_blend(rf_predictions, xgb_predictions):
    """Match Spring's served position: clamp each model, then average."""
    rf_clamped = np.clip(np.asarray(rf_predictions, dtype=float), 1, 22)
    xgb_clamped = np.clip(np.asarray(xgb_predictions, dtype=float), 1, 22)
    return (rf_clamped + xgb_clamped) / 2.0


def _confidence_check(test, rf_predictions, xgb_predictions):
    disagreement = np.abs(
        np.asarray(rf_predictions, dtype=float)
        - np.asarray(xgb_predictions, dtype=float)
    )
    blend_predictions = _served_blend(rf_predictions, xgb_predictions)
    error = np.abs(blend_predictions - test["target_finish_position"].to_numpy())
    correlation, p_value = spearmanr(disagreement, error)
    buckets = {}
    for label, mask in (
        ("HIGH", disagreement <= 1),
        ("MEDIUM", (disagreement > 1) & (disagreement <= 3)),
        ("LOW", (disagreement > 3) & (disagreement <= 5)),
        ("VERY LOW", disagreement > 5),
    ):
        bucket_errors = error[mask]
        buckets[label] = {
            "row_count": int(mask.sum()),
            "mae": (
                float(bucket_errors.mean()) if len(bucket_errors) else None
            ),
        }
    return {
        "spearman_disagreement_error": {
            "correlation": float(correlation),
            "p_value": float(p_value),
        },
        "buckets": buckets,
    }


def _train_and_measure(train, test, model_kind):
    X_train = train[FEATURE_NAMES].fillna(0)
    y_train = train["target_finish_position"].fillna(
        train["target_finish_position"].median()
    )
    X_test = test[FEATURE_NAMES].fillna(0)
    if model_kind == "rf":
        model = RandomForestRegressor(**RF_PARAMS)
    else:
        model = xgb.XGBRegressor(**XGB_PARAMS)
    model.fit(X_train, y_train)
    return model, _metrics(test, model.predict(X_test))


def _baseline_metrics(test, column, fallback_grid=False):
    predictions = test[column].copy()
    if fallback_grid:
        predictions = predictions.where(predictions != 0, test["grid_position"])
    return _metrics(test, predictions.to_numpy())


def _split_results(dataset, final_min_season, train_max_season, test_season):
    train = dataset[
        (dataset["season_year"] >= final_min_season)
        & (dataset["season_year"] <= train_max_season)
    ]
    test = dataset[dataset["season_year"] == test_season]
    rf_model, rf_metrics = _train_and_measure(train, test, "rf")
    xgb_model, xgb_metrics = _train_and_measure(train, test, "xgb")
    rf_predictions = rf_model.predict(test[FEATURE_NAMES].fillna(0))
    xgb_predictions = xgb_model.predict(test[FEATURE_NAMES].fillna(0))
    results = {
        "row_counts": {"train": len(train), "test": len(test)},
        "random_forest": rf_metrics,
        "xgboost": xgb_metrics,
        "blend_mean": _metrics(
            test, _served_blend(rf_predictions, xgb_predictions)
        ),
        "baseline_grid_position": _baseline_metrics(test, "grid_position"),
        "baseline_recent_5_avg": _baseline_metrics(
            test, "recent_5_avg", fallback_grid=True
        ),
        "confidence_check": _confidence_check(
            test, rf_predictions, xgb_predictions
        ),
    }
    raw = {
        "rf_served": np.clip(np.asarray(rf_predictions, dtype=float), 1, 22),
        "actual": test["target_finish_position"].to_numpy(dtype=float),
    }
    return results, raw


def _prediction_interval(abs_errors_calibration, rf_validation, actual_validation):
    """80th-percentile interval from calibration residuals, validated on held-out data."""
    q80 = float(np.percentile(abs_errors_calibration, 80))
    low = np.clip(np.round(rf_validation - q80), 1, 22)
    high = np.clip(np.round(rf_validation + q80), 1, 22)
    within_interval = (actual_validation >= low) & (actual_validation <= high)
    return {
        "q80": q80,
        "calibration_season": 2025,
        "validation_season": 2026,
        "coverage_target": 0.8,
        "validated_coverage": float(within_interval.mean()),
        "row_counts": {
            "calibration": int(len(abs_errors_calibration)),
            "validation": int(len(actual_validation)),
        },
        "method": (
            "80th percentile of |actual finish - clamped RF prediction| on "
            "held-out 2025 (train 2020-2024), validated on held-out 2026 "
            "(train 2020-2025)"
        ),
    }


def _residual_pmf(actual, rf_clamped):
    """Empirical PMF of signed residuals (actual - round(clamped RF)), offset -> fraction."""
    rf_rounded = np.round(np.asarray(rf_clamped, dtype=float)).astype(int)
    actual_rounded = np.round(np.asarray(actual, dtype=float)).astype(int)
    residuals = actual_rounded - rf_rounded
    counts = Counter(int(offset) for offset in residuals)
    total = len(residuals)
    pmf = {
        str(offset): count / total
        for offset, count in sorted(counts.items())
    }
    return pmf, total


def _git_sha():
    return subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=ROOT.parent, text=True
    ).strip()


def _status_breakdown(conn):
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT hr.status, COUNT(*)
            FROM historical_result hr
            JOIN historical_race r ON r.id = hr.race_id
            WHERE r.season_year BETWEEN 2020 AND 2026
            GROUP BY hr.status
            ORDER BY hr.status NULLS FIRST
            """
        )
        status_counts = {
            (status if status is not None else "NULL"): count
            for status, count in cursor.fetchall()
        }
        cursor.execute(
            """
            SELECT r.season_year,
                   COUNT(*) AS total_rows,
                   COUNT(*) FILTER (WHERE hr.status = 'Finished') AS finished_rows
            FROM historical_result hr
            JOIN historical_race r ON r.id = hr.race_id
            WHERE r.season_year BETWEEN 2020 AND 2026
            GROUP BY r.season_year
            ORDER BY r.season_year
            """
        )
        finished_by_season = {
            str(season): {
                "total_rows": total,
                "finished_kept": finished,
                "finished_dropped": total - finished,
            }
            for season, total, finished in cursor.fetchall()
        }
    finally:
        cursor.close()
    return {
        "status_counts": status_counts,
        "finished_filter_by_season": finished_by_season,
    }


def _save_final_models(dataset, final_min_season):
    train = dataset[dataset["season_year"] >= final_min_season]
    rf, _ = _train_and_measure(train, train, "rf")
    xgb_model, _ = _train_and_measure(train, train, "xgb")
    MODEL_DIR.mkdir(parents=True, exist_ok=True)
    joblib.dump(rf, MODEL_DIR / "rf_v3.joblib")
    joblib.dump(xgb_model, MODEL_DIR / "xgb_v3.joblib")
    (MODEL_DIR / "feature_names_v3.json").write_text(
        json.dumps(FEATURE_NAMES, indent=2) + "\n", encoding="utf-8"
    )
    return {
        "row_count": len(train),
        "min_season_year": int(train["season_year"].min()),
        "max_season_year": int(train["season_year"].max()),
        "min_race_date": str(train["race_date"].min()),
        "max_race_date": str(train["race_date"].max()),
    }


def _print_summary(evaluations):
    print("\nEvaluation summary")
    print("split/model                  rows      MAE       R2      Spearman   Podium")
    for split_name, result in evaluations.items():
        if split_name == "C":
            for window, window_result in result.items():
                for model_name in ("random_forest", "xgboost"):
                    metrics = window_result[model_name]
                    print(
                        f"C/{window}/{model_name:12s} "
                        f"{window_result['row_counts']['test']:4d} "
                        f"{metrics['mae']:8.4f} {metrics['r2']:8.4f} "
                        f"{metrics['spearman_per_race_mean']:10.4f} "
                        f"{metrics['podium_precision']:8.4f}"
                    )
        else:
            for model_name in (
                "random_forest",
                "xgboost",
                "blend_mean",
                "baseline_grid_position",
                "baseline_recent_5_avg",
            ):
                metrics = result[model_name]
                print(
                    f"{split_name}/{model_name:24s} "
                    f"{result['row_counts']['test']:4d} "
                    f"{metrics['mae']:8.4f} {metrics['r2']:8.4f} "
                    f"{metrics['spearman_per_race_mean']:10.4f} "
                    f"{metrics['podium_precision']:8.4f}"
                )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--allow-version-mismatch", action="store_true")
    parser.add_argument("--rebuild", action="store_true")
    parser.add_argument("--final-min-season", type=int, default=2020)
    args = parser.parse_args()

    expected_versions, actual_versions, mismatches = verify_versions(
        args.allow_version_mismatch
    )
    conn = _connect()
    try:
        dataset, cache_path = load_or_build_dataset(conn, args.rebuild)
    finally:
        conn.close()
    if dataset.empty:
        raise RuntimeError("Training dataset is empty.")

    results_a, raw_a = _split_results(dataset, args.final_min_season, 2024, 2025)
    results_b, raw_b = _split_results(dataset, args.final_min_season, 2025, 2026)
    evaluations = {
        "A": results_a,
        "B": results_b,
        "C": {},
    }
    for min_season in (2010, 2014, 2018, 2020, 2022):
        train = dataset[
            (dataset["season_year"] >= min_season)
            & (dataset["season_year"] <= 2024)
        ]
        test = dataset[dataset["season_year"] == 2025]
        evaluations["C"][str(min_season)] = {
            "row_counts": {"train": len(train), "test": len(test)},
            "random_forest": _train_and_measure(train, test, "rf")[1],
            "xgboost": _train_and_measure(train, test, "xgb")[1],
        }

    interval_report = _prediction_interval(
        np.abs(raw_a["rf_served"] - raw_a["actual"]),
        raw_b["rf_served"],
        raw_b["actual"],
    )
    residual_pmf, residual_pmf_row_count = _residual_pmf(
        raw_a["actual"], raw_a["rf_served"]
    )
    interval_report["residual_pmf"] = residual_pmf
    interval_report["residual_pmf_row_count"] = residual_pmf_row_count
    interval_report["git_commit_sha"] = _git_sha()
    interval_report["timestamp_utc"] = datetime.now(timezone.utc).isoformat()
    (MODEL_DIR / "interval_v3.json").write_text(
        json.dumps(interval_report, indent=2) + "\n", encoding="utf-8"
    )

    final_model = _save_final_models(dataset, args.final_min_season)
    status_conn = _connect()
    try:
        status_breakdown = _status_breakdown(status_conn)
    finally:
        status_conn.close()
    metrics = {
        "evaluations": evaluations,
        "dataset_rows": len(dataset),
        "feature_names": FEATURE_NAMES,
        "hyperparameters": {"random_forest": RF_PARAMS, "xgboost": XGB_PARAMS},
        "library_versions": {
            "required": expected_versions,
            "installed": actual_versions,
            "mismatches": mismatches,
        },
        "final_min_season": args.final_min_season,
        "final_model": final_model,
        "status_breakdown": status_breakdown,
        "cache_path": str(cache_path.relative_to(ROOT)),
        "git_commit_sha": _git_sha(),
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
    }
    (MODEL_DIR / "metrics_v3.json").write_text(
        json.dumps(metrics, indent=2, default=str) + "\n", encoding="utf-8"
    )
    _print_summary(evaluations)
    print(f"\nDataset cache: {cache_path}")
    print(f"Final training rows: {final_model['row_count']}")
    print(f"Final training range: {final_model}")
    print(f"Status breakdown: {status_breakdown}")
    print(
        f"\nPrediction interval: q80={interval_report['q80']:.4f} "
        f"validated_2026_coverage={interval_report['validated_coverage']:.4f}"
    )
    print(
        f"Residual PMF: {residual_pmf_row_count} rows, "
        f"{len(residual_pmf)} distinct offsets"
    )
    print(
        "Saved rf_v3.joblib, xgb_v3.joblib, feature_names_v3.json, "
        "metrics_v3.json, interval_v3.json"
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"Training failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
