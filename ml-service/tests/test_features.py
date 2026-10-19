import os
from datetime import date

import pytest

from deltabox_ml.features import (
    FEATURE_NAMES,
    DriverNotFound,
    RaceNotFound,
    build_features_for_race,
    build_training_dataset,
    resolve_constructor,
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
        resolve_driver(db_connection, "ZZZ", 0, 2025, date(2025, 12, 31))


def _driver_id(db_connection, code):
    cursor = db_connection.cursor()
    try:
        cursor.execute(
            "SELECT id FROM historical_driver WHERE code = %s",
            (code,),
        )
        return cursor.fetchone()[0]
    finally:
        cursor.close()


def _training_row_for_race(db_connection, dataset, code, race_date):
    driver_id = _driver_id(db_connection, code)
    rows = dataset[
        (dataset["driver_id"] == driver_id)
        & (dataset["race_date"] == race_date)
    ]
    assert not rows.empty, f"No finished training row for {code} on {race_date}"
    return rows.iloc[0]


def _require_target_qualifying(db_connection, code):
    cursor = db_connection.cursor()
    try:
        cursor.execute(
            """
            SELECT 1
            FROM historical_driver hd
            JOIN historical_qualifying hq ON hq.driver_id = hd.id
            JOIN historical_race r ON r.id = hq.race_id
            WHERE hd.code = %s
              AND r.season_year = 2025
              AND r.round = 1
            LIMIT 1
            """,
            (code,),
        )
        if cursor.fetchone() is None:
            pytest.skip(
                f"No 2025 round 1 qualifying row exists for {code} in the test database"
            )
    finally:
        cursor.close()


def test_parity_for_team_switchers(db_connection):
    dataset = build_training_dataset(db_connection, min_season=2025)
    _, race_date, _ = resolve_race(db_connection, 2025, 1)
    checked = []
    skipped = []

    for code in ("HAM", "SAI", "HUL", "OCO"):
        cursor = db_connection.cursor()
        try:
            cursor.execute(
                """
                SELECT 1
                FROM historical_driver hd
                JOIN historical_qualifying hq ON hq.driver_id = hd.id
                JOIN historical_race r ON r.id = hq.race_id
                WHERE hd.code = %s
                  AND r.season_year = 2025
                  AND r.round = 1
                LIMIT 1
                """,
                (code,),
            )
            has_qualifying = cursor.fetchone() is not None
        finally:
            cursor.close()

        if not has_qualifying:
            skipped.append((code, "no 2025 round 1 qualifying row"))
            continue

        driver_id = _driver_id(db_connection, code)
        rows = dataset[
            (dataset["driver_id"] == driver_id)
            & (dataset["race_date"] == race_date)
        ]
        if rows.empty:
            skipped.append((code, "no Finished training row for 2025 round 1"))
            continue

        checked.append(code)
        row = rows.iloc[0]
        serving_features = build_features_for_race(
            db_connection, code, 2025, 1, row["grid_position"]
        )
        for name in FEATURE_NAMES:
            message = (
                f"{code} {name} mismatch at 2025 round 1; "
                f"team_circuit_avg_finish={serving_features['team_circuit_avg_finish']}"
            )
            assert serving_features[name] == pytest.approx(row[name]), message

    print(f"Checked team-switchers: {', '.join(checked) or 'none'}")
    print(
        "Skipped team-switchers: "
        + (", ".join(f"{code} ({reason})" for code, reason in skipped) or "none")
    )
    assert len(checked) >= 2, (
        "Fewer than two team-switchers were checkable: "
        + ", ".join(f"{code}: {reason}" for code, reason in skipped)
    )


def test_resolve_constructor_uses_target_qualifying_constructor(db_connection):
    race_id, race_date, _ = resolve_race(db_connection, 2025, 1)
    _require_target_qualifying(db_connection, "HAM")
    ham_id = _driver_id(db_connection, "HAM")
    constructor_id = resolve_constructor(
        db_connection, ham_id, race_id, 2025, race_date
    )

    cursor = db_connection.cursor()
    try:
        cursor.execute(
            "SELECT id FROM historical_constructor WHERE constructor_ref = 'ferrari'"
        )
        ferrari_id = cursor.fetchone()[0]
        cursor.execute(
            "SELECT id FROM historical_constructor WHERE constructor_ref = 'mercedes'"
        )
        mercedes_id = cursor.fetchone()[0]
    finally:
        cursor.close()

    assert constructor_id == ferrari_id
    assert constructor_id != mercedes_id
