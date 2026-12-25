-- Enforce at most one schedule row per (season, round), and at most one
-- result row per (season, round, driver_id). Fails loudly (does not silently
-- dedupe) if duplicates already exist, so clean up data first if this errors.

CREATE UNIQUE INDEX uq_race_season_round_schedule
    ON race (season, round)
    WHERE driver_id IS NULL;

ALTER TABLE race
    ADD CONSTRAINT uq_race_season_round_driver UNIQUE (season, round, driver_id);
