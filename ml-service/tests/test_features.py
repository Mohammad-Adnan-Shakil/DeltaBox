import os
from datetime import date

import pytest

from deltabox_ml.features import (
    FEATURE_NAMES,
    DriverNotFound,
    RaceNotFound,
    build_features_for_race,
    build_training_dataset,
    resolve_driver,
    resolve_race,
)


def test_feature_names_are_ordered_and_exclude_championship_position():
    assert FEATURE_NAMES == [
        "career_avg_finish",
        "career_wins",
        "career_poles",
        "recent_5_avg",
        "recent_10_avg",
        "circuit_avg_finish",
        "circuit_appearances",
        "season_avg_finish",
        "grid_position",
        "team_circuit_avg_finish",
        "career_race_count",
    ]
    assert len(FEATURE_NAMES) == 11
    assert len(set(FEATURE_NAMES)) == 11
    assert "championship_position" not in FEATURE_NAMES


def _database_connection():
    psycopg2 = pytest.importorskip("psycopg2")
    password = os.environ.get("DB_PASS")
    if not password:
        pytest.skip("DB_PASS is not set")
    return psycopg2.connect(
        host=os.environ.get("DB_HOST", "localhost"),
        port=os.environ.get("DB_PORT", "5432"),
        database=os.environ.get("DB_NAME", "deltabox"),
        user=os.environ.get("DB_USER", "postgres"),
        password=password,
    )


@pytest.fixture
def db_connection():
    conn = _database_connection()
    try:
        yield conn
    finally:
        conn.close()


def test_training_and_serving_features_have_parity(db_connection):
    dataset = build_training_dataset(db_connection, min_season=2025)
    rows = dataset.drop_duplicates("race_date").head(5)
    assert len(rows) == 5

    for row in rows.to_dict("records"):
        cursor = db_connection.cursor()
        try:
            cursor.execute(
                """
                SELECT hd.code, r.round
                FROM historical_driver hd
                JOIN historical_result hr ON hr.driver_id = hd.id
                JOIN historical_race r ON r.id = hr.race_id
                WHERE hd.id = %s
                  AND r.season_year = %s
                  AND r.race_date = %s
                ORDER BY r.round
                LIMIT 1
                """,
                (row["driver_id"], 2025, row["race_date"]),
            )
            driver_code, race_round = cursor.fetchone()
        finally:
            cursor.close()

        serving_features = build_features_for_race(
            db_connection,
            driver_code,
            2025,
            race_round,
            row["grid_position"],
        )
        for name in FEATURE_NAMES:
            assert serving_features[name] == pytest.approx(row[name])


def test_resolve_race_rejects_unknown_round(db_connection):
    with pytest.raises(RaceNotFound):
        resolve_race(db_connection, 2025, 99)


def test_resolve_driver_rejects_unknown_code(db_connection):
    with pytest.raises(DriverNotFound):
        resolve_driver(db_connection, "ZZZ", 2025, date(2025, 12, 31))
