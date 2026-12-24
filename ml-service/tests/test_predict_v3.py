import importlib
import os
import warnings

import pytest

from deltabox_ml.features import build_features_for_race


def _database_url():
    return (
        f"postgresql://{os.getenv('DB_USER', 'postgres')}:"
        f"{os.environ['DB_PASS']}@{os.getenv('DB_HOST', 'localhost')}:"
        f"{os.getenv('DB_PORT', '5432')}/{os.getenv('DB_NAME', 'deltabox')}"
    )


def _load_app(monkeypatch, database_url=None):
    monkeypatch.setenv("ML_AUTH_DISABLED", "true")
    monkeypatch.delenv("ML_SERVICE_TOKEN", raising=False)
    if database_url is None:
        monkeypatch.delenv("DATABASE_URL", raising=False)
    else:
        monkeypatch.setenv("DATABASE_URL", database_url)
    import app
    return importlib.reload(app)


def test_v3_missing_fields_return_400(monkeypatch):
    module = _load_app(monkeypatch)
    response = module.app.test_client().post("/v3/predict", json={})
    assert response.status_code == 400
    assert "driver_code" in response.json["error"]


def test_v3_bad_grid_returns_400(monkeypatch):
    module = _load_app(monkeypatch)
    response = module.app.test_client().post(
        "/v3/predict",
        json={
            "driver_code": "HAM",
            "season": 2025,
            "round": 5,
            "grid_position": 23,
        },
    )
    assert response.status_code == 400
    assert "grid_position" in response.json["error"]


def test_v3_feature_order_mismatch_marks_unavailable(monkeypatch):
    module = _load_app(monkeypatch)
    monkeypatch.setattr(module, "FEATURE_NAMES", ["wrong_feature"])
    assert module.load_v3_models() is False
    assert module.v3_models_loaded is False


def test_health_reports_v3_and_database_flags(monkeypatch):
    module = _load_app(monkeypatch)
    response = module.app.test_client().get("/health")
    assert response.status_code == 200
    assert response.json["status"] == "ok"
    assert response.json["models_loaded"] is True
    assert response.json["models_v3_loaded"] is True
    assert response.json["interval_loaded"] is True
    assert response.json["database_configured"] is False


def test_health_returns_503_when_v3_models_not_loaded(monkeypatch):
    module = _load_app(monkeypatch)
    monkeypatch.setattr(module, "v3_models_loaded", False)

    response = module.app.test_client().get("/health")

    assert response.status_code == 503
    assert response.json["status"] == "model_unavailable"
    assert response.json["models_loaded"] is False


def test_health_returns_503_when_interval_not_loaded(monkeypatch):
    module = _load_app(monkeypatch)
    monkeypatch.setattr(module, "interval_v3_loaded", False)

    response = module.app.test_client().get("/health")

    assert response.status_code == 503
    assert response.json["status"] == "model_unavailable"
    assert response.json["models_loaded"] is False
    assert response.json["models_v3_loaded"] is True
    assert response.json["interval_loaded"] is False


class _FakeConnection:
    def __init__(self, events):
        self.events = events

    def rollback(self):
        self.events.append("rollback")


class _FakePool:
    def __init__(self):
        self.events = []
        self.getconn_calls = 0
        self.putconn_calls = 0
        self.connection = _FakeConnection(self.events)

    def getconn(self):
        self.getconn_calls += 1
        return self.connection

    def putconn(self, connection, close=False):
        self.putconn_calls += 1
        self.events.append(("putconn", close))


def test_v3_db_work_releases_connection_on_lookup_error(monkeypatch):
    module = _load_app(monkeypatch)
    pool = _FakePool()
    monkeypatch.setattr(module, "v3_pool", pool)

    def fail_lookup(*_args):
        raise module.DriverNotFound("missing driver")

    client = module.app.test_client()
    for _ in range(10):
        monkeypatch.setattr(module, "build_features_for_race", fail_lookup)
        response = client.post(
            "/v3/predict",
            json={
                "driver_code": "ZZZ",
                "season": 2025,
                "round": 5,
                "grid_position": 3,
            },
        )
        assert response.status_code == 404

    assert pool.putconn_calls == pool.getconn_calls == 10
    assert pool.events.count("rollback") == 10
    assert all(
        event == ("putconn", False)
        for event in pool.events
        if isinstance(event, tuple)
    )


def test_v3_db_work_rolls_back_before_releasing(monkeypatch):
    module = _load_app(monkeypatch)
    pool = _FakePool()
    monkeypatch.setattr(module, "v3_pool", pool)

    assert module._run_v3_db_work(lambda _connection: "ok") == "ok"
    assert pool.events == ["rollback", ("putconn", False)]


def test_v3_prediction_unexpected_error_returns_500(monkeypatch):
    module = _load_app(monkeypatch)
    monkeypatch.setattr(module, "_run_v3_db_work", lambda _work: {})

    def fail_prediction(_features):
        raise KeyError("unexpected")

    monkeypatch.setattr(module, "_run_v3_prediction", fail_prediction)
    response = module.app.test_client().post(
        "/v3/predict",
        json={
            "driver_code": "HAM",
            "season": 2025,
            "round": 5,
            "grid_position": 3,
        },
    )
    assert response.status_code == 500
    assert response.json == {"error": "prediction_failed"}


class _FakeV3Model:
    def __init__(self, value, feature_importances=None):
        self.value = value
        self.feature_importances_ = feature_importances if feature_importances is not None else []

    def predict(self, _feature_values):
        return [self.value]


_FAKE_RF_IMPORTANCES = [0.30, 0.05, 0.05, 0.15, 0.05, 0.05, 0.05, 0.10, 0.10, 0.05, 0.05]


def _fake_features():
    return {
        "career_avg_finish": 5.0,
        "career_wins": 2,
        "career_poles": 1,
        "recent_5_avg": 4.0,
        "recent_10_avg": 4.5,
        "circuit_avg_finish": 5.0,
        "circuit_appearances": 3,
        "season_avg_finish": 5.0,
        "grid_position": 5,
        "team_circuit_avg_finish": 5.0,
        "career_race_count": 10,
    }


def _stub_v3_prediction(monkeypatch, module, rf_value, xgb_value=5.0,
                         q80=2.3, validated_coverage=0.81, residual_pmf=None):
    monkeypatch.setattr(module, "_run_v3_db_work", lambda _work: _fake_features())
    monkeypatch.setitem(
        module.models, "rf_v3", _FakeV3Model(rf_value, list(_FAKE_RF_IMPORTANCES))
    )
    monkeypatch.setitem(module.models, "xgb_v3", _FakeV3Model(xgb_value))
    monkeypatch.setattr(
        module,
        "interval_v3",
        {
            "q80": q80,
            "validated_coverage": validated_coverage,
            "residual_pmf": residual_pmf if residual_pmf is not None else {0: 1.0},
        },
    )
    monkeypatch.setattr(module, "interval_v3_loaded", True)


def test_v3_predicted_range_matches_interval_from_json(monkeypatch):
    module = _load_app(monkeypatch)
    _stub_v3_prediction(monkeypatch, module, rf_value=5.6, q80=2.3, validated_coverage=0.81)

    response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )

    assert response.status_code == 200
    body = response.json
    assert body["predicted_range"] == "P3–P8"
    assert body["interval"] == {
        "low": 3,
        "high": 8,
        "coverage_target": 0.8,
        "validated_coverage": 0.81,
        "method": "empirical held-out residuals",
    }


def test_v3_predicted_range_clamps_to_valid_positions(monkeypatch):
    module = _load_app(monkeypatch)
    _stub_v3_prediction(monkeypatch, module, rf_value=1.0, q80=5.0)

    low_response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )
    assert low_response.status_code == 200
    assert low_response.json["interval"]["low"] >= 1
    assert low_response.json["interval"]["high"] <= 22

    _stub_v3_prediction(monkeypatch, module, rf_value=22.0, q80=5.0)
    high_response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )
    assert high_response.status_code == 200
    assert high_response.json["interval"]["low"] >= 1
    assert high_response.json["interval"]["high"] <= 22


def test_v3_predict_response_has_exact_key_set(monkeypatch):
    module = _load_app(monkeypatch)
    _stub_v3_prediction(monkeypatch, module, rf_value=5.6)

    response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )

    assert response.status_code == 200
    body = response.json
    assert set(body.keys()) == {
        "rf_prediction",
        "xgb_prediction",
        "predicted_range",
        "interval",
        "probability_distribution",
        "features",
        "insufficient_data",
        "model_version",
        "performance_breakdown",
        "top_features",
        "top_features_scope",
    }
    assert set(body["performance_breakdown"].keys()) == {"career", "season", "recent"}


def test_v3_top_features_come_from_served_rf_model(monkeypatch):
    module = _load_app(monkeypatch)
    _stub_v3_prediction(monkeypatch, module, rf_value=5.6)

    response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )

    assert response.status_code == 200
    body = response.json
    assert body["top_features_scope"] == "global"
    assert len(body["top_features"]) == 5
    assert all(set(item.keys()) == {"feature", "importance"} for item in body["top_features"])
    importances = [item["importance"] for item in body["top_features"]]
    assert importances == sorted(importances, reverse=True)
    assert body["top_features"][0]["feature"] == "career_avg_finish"
    assert sum(_FAKE_RF_IMPORTANCES) == pytest.approx(1.0)


def test_v3_predict_unavailable_when_interval_missing(monkeypatch):
    module = _load_app(monkeypatch)
    monkeypatch.setattr(module, "interval_v3_loaded", False)

    response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )

    assert response.status_code == 503
    assert response.json == {"error": "model_unavailable"}


def test_v3_probability_distribution_matches_shape_and_sums_to_one(monkeypatch):
    module = _load_app(monkeypatch)
    residual_pmf = {-1: 0.25, 0: 0.5, 1: 0.25}
    _stub_v3_prediction(monkeypatch, module, rf_value=5.0, residual_pmf=residual_pmf)

    response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )

    assert response.status_code == 200
    distribution = response.json["probability_distribution"]

    # same shape as the old heuristic: list of {"position": int, "probability": fraction}
    assert [item["position"] for item in distribution] == list(range(1, 23))
    assert all(set(item.keys()) == {"position", "probability"} for item in distribution)

    total = sum(item["probability"] for item in distribution)
    assert total == pytest.approx(1.0)

    by_position = {item["position"]: item["probability"] for item in distribution}
    assert by_position[4] == pytest.approx(0.25)
    assert by_position[5] == pytest.approx(0.5)
    assert by_position[6] == pytest.approx(0.25)


def test_v3_probability_distribution_clamps_residual_mass_to_edges(monkeypatch):
    module = _load_app(monkeypatch)

    _stub_v3_prediction(
        monkeypatch, module, rf_value=2.0, residual_pmf={-3: 0.4, 0: 0.6}
    )
    low_response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )
    assert low_response.status_code == 200
    low_by_position = {
        item["position"]: item["probability"]
        for item in low_response.json["probability_distribution"]
    }
    # r=2, offset=-3 -> position -1, clamped to P1
    assert low_by_position[1] == pytest.approx(0.4)
    assert low_by_position[2] == pytest.approx(0.6)
    assert sum(low_by_position.values()) == pytest.approx(1.0)

    _stub_v3_prediction(
        monkeypatch, module, rf_value=21.0, residual_pmf={0: 0.7, 5: 0.3}
    )
    high_response = module.app.test_client().post(
        "/v3/predict",
        json={"driver_code": "HAM", "season": 2026, "round": 5, "grid_position": 5},
    )
    assert high_response.status_code == 200
    high_by_position = {
        item["position"]: item["probability"]
        for item in high_response.json["probability_distribution"]
    }
    # r=21, offset=5 -> position 26, clamped to P22
    assert high_by_position[21] == pytest.approx(0.7)
    assert high_by_position[22] == pytest.approx(0.3)
    assert sum(high_by_position.values()) == pytest.approx(1.0)


@pytest.fixture
def database_app(monkeypatch):
    password = os.getenv("DB_PASS")
    if not password:
        pytest.skip("DB_PASS is not set")
    return _load_app(monkeypatch, _database_url())


def test_v3_prediction_returns_shared_features(database_app):
    import psycopg2

    client = database_app.app.test_client()
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        response = client.post(
            "/v3/predict",
            json={
                "driver_code": "HAM",
                "season": 2025,
                "round": 5,
                "grid_position": 3,
            },
        )
    feature_name_warnings = [
        warning for warning in caught
        if "does not have valid feature names" in str(warning.message)
    ]
    assert not feature_name_warnings
    assert response.status_code == 200
    body = response.json
    assert isinstance(body["rf_prediction"], (int, float))
    assert isinstance(body["xgb_prediction"], (int, float))
    assert body["model_version"] == "v3"

    connection = psycopg2.connect(_database_url())
    try:
        expected = build_features_for_race(
            connection, "HAM", 2025, 5, 3
        )
    finally:
        connection.close()
    assert body["features"] == expected


def test_v3_unknown_driver_returns_404(database_app):
    response = database_app.app.test_client().post(
        "/v3/predict",
        json={
            "driver_code": "ZZZ",
            "season": 2025,
            "round": 5,
            "grid_position": 3,
        },
    )
    assert response.status_code == 404
    assert response.json["error"] == "driver_not_found"


def test_v3_unknown_race_returns_404(database_app):
    response = database_app.app.test_client().post(
        "/v3/predict",
        json={
            "driver_code": "HAM",
            "season": 2025,
            "round": 99,
            "grid_position": 3,
        },
    )
    assert response.status_code == 404
    assert response.json["error"] == "race_not_found"
