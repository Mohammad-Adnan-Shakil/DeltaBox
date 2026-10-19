"""Point-in-time F1 features shared by training and model serving.

Missing statistics use 0 as a sentinel. This is outside the valid finish/grid
position range of 1-20, so callers can distinguish missing values from a
real finishing position. The model predicts finishing position for classified
finishers; retirements, DNS and DSQ are excluded because their position
reflects when the car stopped, not its pace.
"""

import pandas as pd


CLASSIFIED_FINISHER_STATUSES = (
    "(hr.status = 'Finished' OR hr.status = 'Lapped' "
    "OR hr.status ~ '^\\+[0-9]+ Laps?$')"
)


FEATURE_NAMES = [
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


class RaceNotFound(LookupError):
    """Raised when a season/round does not identify a historical race."""


class DriverNotFound(LookupError):
    """Raised when a driver code cannot be resolved before a target date."""


def _fetch_driver_statistics(driver_id, race_date, conn):
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT
                COUNT(*) AS total_races,
                SUM(CASE WHEN finish_position = 1 THEN 1 ELSE 0 END) AS total_wins,
                SUM(CASE WHEN finish_position <= 3 THEN 1 ELSE 0 END) AS total_podiums,
                SUM(CASE WHEN grid_position = 1 THEN 1 ELSE 0 END) AS total_poles,
                AVG(CASE WHEN finish_position IS NOT NULL THEN finish_position ELSE NULL END)
                    AS career_avg_finish
            FROM historical_result
            WHERE driver_id = %s
              AND (SELECT race_date FROM historical_race WHERE id = race_id) < %s
            """,
            (driver_id, race_date),
        )
        career = cursor.fetchone()

        cursor.execute(
            """
            SELECT AVG(finish_position) AS recent_5_avg
            FROM (
                SELECT hr.finish_position
                FROM historical_result hr
                JOIN historical_race r ON hr.race_id = r.id
                WHERE hr.driver_id = %s AND r.race_date < %s
                ORDER BY r.race_date DESC
                LIMIT 5
            ) AS t
            """,
            (driver_id, race_date),
        )
        recent_5 = cursor.fetchone()[0]

        cursor.execute(
            """
            SELECT AVG(finish_position) AS recent_10_avg
            FROM (
                SELECT hr.finish_position
                FROM historical_result hr
                JOIN historical_race r ON hr.race_id = r.id
                WHERE hr.driver_id = %s AND r.race_date < %s
                ORDER BY r.race_date DESC
                LIMIT 10
            ) AS t
            """,
            (driver_id, race_date),
        )
        recent_10 = cursor.fetchone()[0]
    finally:
        cursor.close()

    return {
        "total_races": career[0] or 0,
        "total_wins": career[1] or 0,
        "total_poles": career[3] or 0,
        "career_avg_finish": float(career[4] or 0),
        "recent_5_avg": float(recent_5 or 0),
        "recent_10_avg": float(recent_10 or 0),
    }


def _fetch_circuit_statistics(driver_id, circuit_name, race_date, conn):
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT
                COUNT(*) AS races_at_circuit,
                AVG(finish_position) AS circuit_avg_finish,
                SUM(CASE WHEN finish_position = 1 THEN 1 ELSE 0 END) AS wins_at_circuit,
                SUM(CASE WHEN grid_position = 1 THEN 1 ELSE 0 END) AS poles_at_circuit
            FROM historical_result hr
            JOIN historical_race r ON hr.race_id = r.id
            WHERE hr.driver_id = %s
              AND r.circuit_name = %s
              AND r.race_date < %s
            """,
            (driver_id, circuit_name, race_date),
        )
        result = cursor.fetchone()
    finally:
        cursor.close()

    return {
        "circuit_races": result[0] or 0,
        "circuit_avg_finish": float(result[1] or 0),
        "circuit_wins": result[2] or 0,
        "circuit_poles": result[3] or 0,
    }


def _fetch_constructor_circuit_stats(constructor_id, circuit_name, race_date, conn):
    if constructor_id is None:
        return {
            "team_circuit_races": 0,
            "team_circuit_avg_finish": 0,
            "team_circuit_wins": 0,
        }

    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT
                COUNT(*) AS races_at_circuit,
                AVG(finish_position) AS circuit_avg_finish,
                SUM(CASE WHEN finish_position = 1 THEN 1 ELSE 0 END) AS wins_at_circuit
            FROM historical_result hr
            JOIN historical_race r ON hr.race_id = r.id
            WHERE hr.constructor_id = %s
              AND r.circuit_name = %s
              AND r.race_date < %s
            """,
            (constructor_id, circuit_name, race_date),
        )
        result = cursor.fetchone()
    finally:
        cursor.close()

    return {
        "team_circuit_races": result[0] or 0,
        "team_circuit_avg_finish": float(result[1] or 0),
        "team_circuit_wins": result[2] or 0,
    }


def _fetch_season_statistics(driver_id, season_year, race_date, conn):
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT
                COUNT(*) AS season_races,
                AVG(finish_position) AS season_avg_finish,
                SUM(CASE WHEN finish_position = 1 THEN 1 ELSE 0 END) AS season_wins
            FROM historical_result hr
            JOIN historical_race r ON hr.race_id = r.id
            WHERE hr.driver_id = %s
              AND r.season_year = %s
              AND r.race_date < %s
            """,
            (driver_id, season_year, race_date),
        )
        result = cursor.fetchone()
    finally:
        cursor.close()

    return {
        "season_races": result[0] or 0,
        "season_avg_finish": float(result[1] or 0),
        "season_wins": result[2] or 0,
    }


def compute_features(
    conn,
    driver_id,
    constructor_id,
    circuit_name,
    season_year,
    race_date,
    grid_position,
):
    """Compute the canonical feature vector for one race entry."""
    driver_stats = _fetch_driver_statistics(driver_id, race_date, conn)
    circuit_stats = _fetch_circuit_statistics(
        driver_id, circuit_name, race_date, conn
    )
    constructor_stats = _fetch_constructor_circuit_stats(
        constructor_id, circuit_name, race_date, conn
    )
    season_stats = _fetch_season_statistics(
        driver_id, season_year, race_date, conn
    )

    features = {
        "career_avg_finish": driver_stats["career_avg_finish"],
        "career_wins": driver_stats["total_wins"],
        "career_poles": driver_stats["total_poles"],
        "recent_5_avg": driver_stats["recent_5_avg"],
        "recent_10_avg": driver_stats["recent_10_avg"],
        "circuit_avg_finish": circuit_stats["circuit_avg_finish"],
        "circuit_appearances": circuit_stats["circuit_races"],
        "season_avg_finish": season_stats["season_avg_finish"],
        "grid_position": int(grid_position or 20),
        "team_circuit_avg_finish": constructor_stats["team_circuit_avg_finish"],
        "career_race_count": driver_stats["total_races"],
    }
    return {name: features[name] for name in FEATURE_NAMES}


def build_training_dataset(conn, min_season=None):
    """Build the point-in-time training dataset from completed results."""
    cursor = conn.cursor()
    try:
        query = """
            SELECT
                hr.id,
                hr.driver_id,
                hr.constructor_id,
                hr.grid_position,
                hr.finish_position,
                r.season_year,
                r.circuit_name,
                r.race_date
            FROM historical_result hr
            JOIN historical_race r ON hr.race_id = r.id
            WHERE hr.finish_position IS NOT NULL
              AND {classified_finisher_statuses}
              AND r.race_date < NOW()
        """.format(classified_finisher_statuses=CLASSIFIED_FINISHER_STATUSES)
        params = []
        if min_season is not None:
            query += " AND r.season_year >= %s"
            params.append(min_season)
        query += " ORDER BY r.race_date"
        cursor.execute(query, params)
        rows = cursor.fetchall()
    finally:
        cursor.close()

    samples = []
    skipped_errors = []
    for row in rows:
        (
            result_id,
            driver_id,
            constructor_id,
            grid_position,
            finish_position,
            season_year,
            circuit_name,
            race_date,
        ) = row
        try:
            features = compute_features(
                conn,
                driver_id,
                constructor_id,
                circuit_name,
                season_year,
                race_date,
                grid_position,
            )
        except Exception as exc:
            skipped_errors.append(f"result {result_id}: {exc}")
            continue

        samples.append(
            {
                **features,
                "target_finish_position": finish_position,
                "season_year": season_year,
                "race_date": race_date,
                "driver_id": driver_id,
            }
        )

    print(f"Skipped {len(skipped_errors)} of {len(rows)} training rows.")
    if skipped_errors:
        print("First skipped-row errors:")
        for error in skipped_errors[:5]:
            print(f"  {error}")
    if rows and len(skipped_errors) > len(rows) * 0.01:
        raise RuntimeError(
            f"Skipped {len(skipped_errors)} of {len(rows)} training rows, "
            "exceeding the 1% limit."
        )

    return pd.DataFrame(
        samples,
        columns=[
            *FEATURE_NAMES,
            "target_finish_position",
            "season_year",
            "race_date",
            "driver_id",
        ],
    )


def resolve_race(conn, season, round):
    """Resolve a historical race by season and round."""
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT id, race_date, circuit_name
            FROM historical_race
            WHERE season_year = %s AND round = %s
            """,
            (season, round),
        )
        result = cursor.fetchone()
    finally:
        cursor.close()

    if result is None:
        raise RaceNotFound(f"Historical race not found: season={season}, round={round}")
    return result


def resolve_driver(conn, driver_code, race_id, season, before_date):
    """Resolve a driver code using target qualifying, then historical fallbacks."""
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT hd.id
            FROM historical_driver hd
            JOIN historical_qualifying hq ON hq.driver_id = hd.id
            WHERE hd.code = %s AND hq.race_id = %s
            LIMIT 1
            """,
            (driver_code, race_id),
        )
        result = cursor.fetchone()
        if result is not None:
            return result[0]

        cursor.execute(
            """
            SELECT hd.id
            FROM historical_driver hd
            JOIN historical_result hr ON hr.driver_id = hd.id
            JOIN historical_race r ON r.id = hr.race_id
            WHERE hd.code = %s
              AND r.season_year = %s
              AND r.race_date < %s
            ORDER BY r.race_date DESC
            LIMIT 1
            """,
            (driver_code, season, before_date),
        )
        result = cursor.fetchone()
        if result is None:
            cursor.execute(
                """
                SELECT hd.id
                FROM historical_driver hd
                JOIN historical_result hr ON hr.driver_id = hd.id
                JOIN historical_race r ON r.id = hr.race_id
                WHERE hd.code = %s
                  AND r.race_date < %s
                ORDER BY r.race_date DESC
                LIMIT 1
                """,
                (driver_code, before_date),
            )
            result = cursor.fetchone()
    finally:
        cursor.close()

    if result is None:
        raise DriverNotFound(
            f"Historical driver not found before {before_date}: code={driver_code}"
        )
    return result[0]


def resolve_constructor(conn, driver_id, race_id, season, before_date):
    """Resolve the target constructor using qualifying and result fallbacks."""
    cursor = conn.cursor()
    try:
        cursor.execute(
            """
            SELECT constructor_id
            FROM historical_qualifying
            WHERE race_id = %s AND driver_id = %s
            LIMIT 1
            """,
            (race_id, driver_id),
        )
        result = cursor.fetchone()
        if result is not None and result[0] is not None:
            return result[0]

        cursor.execute(
            """
            SELECT hr.constructor_id
            FROM historical_result hr
            JOIN historical_race r ON r.id = hr.race_id
            WHERE hr.driver_id = %s
              AND r.season_year = %s
              AND r.race_date < %s
              AND hr.constructor_id IS NOT NULL
            ORDER BY r.race_date DESC
            LIMIT 1
            """,
            (driver_id, season, before_date),
        )
        result = cursor.fetchone()
        if result is not None:
            return result[0]

        cursor.execute(
            """
            SELECT hr.constructor_id
            FROM historical_result hr
            JOIN historical_race r ON r.id = hr.race_id
            WHERE hr.driver_id = %s
              AND r.race_date < %s
              AND hr.constructor_id IS NOT NULL
            ORDER BY r.race_date DESC
            LIMIT 1
            """,
            (driver_id, before_date),
        )
        result = cursor.fetchone()
    finally:
        cursor.close()
    return result[0] if result is not None else None


def build_features_for_race(conn, driver_code, season, round, grid_position):
    """Resolve race entities and compute features for a prediction request."""
    race_id, race_date, circuit_name = resolve_race(conn, season, round)
    driver_id = resolve_driver(conn, driver_code, race_id, season, race_date)
    constructor_id = resolve_constructor(
        conn, driver_id, race_id, season, race_date
    )
    return compute_features(
        conn,
        driver_id,
        constructor_id,
        circuit_name,
        season,
        race_date,
        grid_position,
    )
