"""Measure v3 prediction latency by stage against the local Postgres dataset."""

import json
import os
import platform
import sys
import time
from datetime import datetime, timezone
from importlib.metadata import version
from pathlib import Path

import joblib
import pandas as pd
import psycopg2

from deltabox_ml.features import FEATURE_NAMES, build_features_for_race


BASE_DIR = Path(__file__).resolve().parents[1]
MODELS_DIR = BASE_DIR / "models"
DB_URL = (
    f"postgresql://{os.environ['DB_USER'] if os.getenv('DB_USER') else 'postgres'}:"
    f"{os.environ['DB_PASS']}@{os.getenv('DB_HOST', 'localhost')}:"
    f"{os.getenv('DB_PORT', '5432')}/{os.getenv('DB_NAME', 'deltabox')}"
)


class CountingCursor:
    def __init__(self, cursor, counter):
        self._cursor = cursor
        self._counter = counter

    def execute(self, *args, **kwargs):
        self._counter[0] += 1
        return self._cursor.execute(*args, **kwargs)

    def __enter__(self):
        self._cursor.__enter__()
        return self

    def __exit__(self, exc_type, exc_value, traceback):
        return self._cursor.__exit__(exc_type, exc_value, traceback)

    def __getattr__(self, name):
        return getattr(self._cursor, name)


class CountingConnection:
    def __init__(self, connection):
        self._connection = connection
        self.counter = [0]

    def cursor(self, *args, **kwargs):
        return CountingCursor(self._connection.cursor(*args, **kwargs), self.counter)

    def __getattr__(self, name):
        return getattr(self._connection, name)


def percentile(values, quantile):
    return float(pd.Series(values).quantile(quantile, interpolation="linear"))


def summarize(samples_ns):
    samples_ms = [value / 1_000_000 for value in samples_ns]
    return {
        "p50_ms": percentile(samples_ms, 0.50),
        "p95_ms": percentile(samples_ms, 0.95),
        "p99_ms": percentile(samples_ms, 0.99),
        "mean_ms": float(sum(samples_ms) / len(samples_ms)),
        "iterations": len(samples_ms),
    }


def measure(function, iterations, warmups=20):
    for _ in range(warmups):
        function()
    samples = []
    for _ in range(iterations):
        started = time.perf_counter_ns()
        function()
        samples.append(time.perf_counter_ns() - started)
    return summarize(samples)


def load_features(connection):
    return build_features_for_race(connection, "HAM", 2025, 5, 3)


def load_combinations(connection):
    with connection.cursor() as cursor:
        cursor.execute(
            """
            SELECT DISTINCT hd.code, hr.season_year, hr.round,
                   hres.grid_position
            FROM historical_result hres
            JOIN historical_driver hd ON hd.id = hres.driver_id
            JOIN historical_race hr ON hr.id = hres.race_id
            WHERE hr.season_year = 2025
              AND hres.grid_position BETWEEN 1 AND 22
            ORDER BY hr.round, hd.code
            LIMIT 5
            """
        )
        return [
            (code, int(season), int(round_number), int(grid))
            for code, season, round_number, grid in cursor.fetchall()
        ]


def frame_for(features):
    return pd.DataFrame(
        [[features[name] for name in FEATURE_NAMES]],
        columns=FEATURE_NAMES,
    )


def main():
    if not os.getenv("DB_PASS"):
        raise SystemExit("DB_PASS must be set in the environment")

    connection = psycopg2.connect(DB_URL)
    try:
        combinations = load_combinations(connection)
        if len(combinations) < 5:
            raise SystemExit(f"Expected 5 benchmark combinations, found {len(combinations)}")
        ham_features = load_features(connection)
        ham_frame = frame_for(ham_features)

        rf = joblib.load(MODELS_DIR / "rf_v3.joblib")
        xgb = joblib.load(MODELS_DIR / "xgb_v3.joblib")
        rf_as_is = measure(lambda: rf.predict(ham_frame), 500)
        xgb_as_is = measure(lambda: xgb.predict(ham_frame), 500)
        both_as_is = measure(
            lambda: (rf.predict(ham_frame), xgb.predict(ham_frame)), 500
        )
        original_rf_jobs = getattr(rf, "n_jobs", None)
        rf.n_jobs = 1
        rf_single_thread = measure(lambda: rf.predict(ham_frame), 500)
        rf.n_jobs = original_rf_jobs
        original_xgb_jobs = getattr(xgb, "n_jobs", None)
        xgb.n_jobs = 1
        xgb_single_thread = measure(lambda: xgb.predict(ham_frame), 500)
        xgb.n_jobs = original_xgb_jobs

        feature_index = [0]

        def feature_work():
            code, season, round_number, grid = combinations[feature_index[0] % 5]
            feature_index[0] += 1
            build_features_for_race(connection, code, season, round_number, grid)

        counting_connection = CountingConnection(connection)
        query_count_before = counting_connection.counter[0]
        build_features_for_race(counting_connection, *combinations[0])
        query_count = counting_connection.counter[0] - query_count_before
        feature_latency = measure(feature_work, 100)

        os.environ["DATABASE_URL"] = DB_URL
        os.environ["ML_AUTH_DISABLED"] = "true"
        import app

        app.v3_pool = None
        app.v3_database_url = DB_URL
        client = app.app.test_client()
        request_index = [0]

        def endpoint_work():
            code, season, round_number, grid = combinations[request_index[0] % 5]
            request_index[0] += 1
            response = client.post(
                "/v3/predict",
                json={
                    "driver_code": code,
                    "season": season,
                    "round": round_number,
                    "grid_position": grid,
                },
            )
            if response.status_code != 200:
                raise RuntimeError(f"Unexpected /v3/predict status: {response.status_code}")

        end_to_end_latency = measure(endpoint_work, 100)
    finally:
        connection.close()

    try:
        libraries = {
            name: version(name)
            for name in ("numpy", "pandas", "scikit-learn", "xgboost", "joblib", "psycopg2-binary")
        }
    except Exception:
        libraries = {}

    result = {
        "environment": {
            "cpu_model": platform.processor(),
            "python_version": sys.version,
            "os": platform.platform(),
            "library_versions": libraries,
            "db_host_type": "local Postgres",
            "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        },
        "combinations": combinations,
        "sql_queries_per_build_features_for_race": query_count,
        "model_inference": {
            "rf_as_saved": rf_as_is,
            "rf_n_jobs_1": rf_single_thread,
            "xgb": xgb_as_is,
            "xgb_n_jobs_1": xgb_single_thread,
            "rf_and_xgb": both_as_is,
        },
        "feature_computation": feature_latency,
        "end_to_end_flask": end_to_end_latency,
    }
    output = MODELS_DIR / "latency_v3.json"
    output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")

    print("v3 latency benchmark (warm-ups excluded; milliseconds)")
    print("| Stage | p50 | p95 | p99 | mean | iterations |")
    print("|---|---:|---:|---:|---:|---:|")
    for name, summary in (
        ("RF as saved", rf_as_is),
        ("RF n_jobs=1", rf_single_thread),
        ("XGB", xgb_as_is),
        ("XGB n_jobs=1", xgb_single_thread),
        ("RF + XGB", both_as_is),
        ("Feature computation", feature_latency),
        ("Flask /v3/predict", end_to_end_latency),
    ):
        print(
            f"| {name} | {summary['p50_ms']:.3f} | {summary['p95_ms']:.3f} | "
            f"{summary['p99_ms']:.3f} | {summary['mean_ms']:.3f} | {summary['iterations']} |"
        )
    print(f"SQL queries per feature computation: {query_count}")


if __name__ == "__main__":
    main()
