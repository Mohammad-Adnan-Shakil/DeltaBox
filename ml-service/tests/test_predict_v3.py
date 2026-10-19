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
    assert response.json["models_v3_loaded"] is True
    assert response.json["database_configured"] is False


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
