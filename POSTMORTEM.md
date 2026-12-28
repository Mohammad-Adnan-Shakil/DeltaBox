# DeltaBox Postmortem: Claims vs. Reality

**Scope:** Full audit of DeltaBox (frontend, Spring Boot backend, Flask ML service, data pipeline, deployment), followed by fixes, December 2026.
**Outcome:** Every public claim about the model, the data and the system was checked against the code and re-measured. False claims were either made true or removed. The README now describes only what the code does.

---

## 1. Summary

DeltaBox had shipped, and its README and portfolio made strong claims: a model trained on 77 years of F1 data, "79.6% Top-3 accuracy", a model-agreement confidence score, 13.4 ms inference. When I audited the system end to end, most of those claims were inaccurate, and several live features did something different from what the UI said.

The core problems were:

1. **Training/serving skew.** The model was trained on features computed in Python, but live predictions used features computed separately in Java. Some of those were hardcoded, and the rest had drifted from the training definitions.
2. **Truncated production data.** The ingestion job read only the first page (100 rows) of each Jolpica response, so production held a fraction of the historical results while reporting success.
3. **Unmeasured claims.** Accuracy, latency and confidence numbers were written before being measured, or measured on the wrong thing, and then copied across many documents.
4. **Cosmetic features.** The what-if simulator and the driver comparison returned plausible-looking output that was not derived from the model.

All four are fixed. The rest of this document records what was wrong, how it was found, and what changed.

---

## 2. Claims vs. reality

| Claim (before) | Reality (found in audit) | Now |
|---|---|---|
| Trained on 77 years of F1 data (1950–2025) | The training set was 2020+; the 1950 date referred to the ingestion archive, not training | Trained on 2020+ classified finishers. Windows from 2010+ to 2022+ were evaluated, and extra history did not improve MAE (all ~2.35–2.37) |
| "79.6% Top-3 accuracy" | No Top-3 metric existed; the number was the share of predictions within ±3 positions | Reported: MAE 2.37 / R² 0.65 on held-out 2025; MAE 2.23 / R² 0.70 on 2026. On podium precision the model is slightly **worse** than grid order (72.2% vs 77.8% in 2025) |
| RF + XGBoost ensemble served | The served value was the average of RF and XGBoost, and the blend was worse than RF alone | RF served alone; XGBoost kept as a reference |
| Confidence score from model agreement | RF/XGBoost disagreement had no relationship to actual error (Spearman 0.009 on 2025, 0.087 on 2026, p = 0.14) | Replaced by an 80% empirical prediction interval with 88.18% validated coverage on 2026 |
| 13.4 ms inference | Not reproducible; single-row RF with `n_jobs=-1` took ~43 ms because of thread start-up | Local measurement: ~9 ms RF, ~12 ms model inference, ~23 ms p50 end to end. Production latency is not claimed |
| Live predictions use real driver history | Features were computed in Java, with hardcoded and drifted values | Features computed by one Python module shared by training and serving, with parity tests |
| Historical archive in production | Production held ~100 truncated rows because of the page cap | Production holds complete 2020–2026 results (340 / 440 / 440 / 440 / 479 / 479 / 374 rows per season) |
| What-if simulation with weather, tyres, pit strategy | The frontend sent no request; the card rearranged numbers already on screen | Re-runs the real model for alternative grid positions (the only scenario input the model uses) |
| Driver comparison with win probability | Backend sent IDs only, so the v2 model received default features for every driver; the win probability was a formula over those defaults. No page called it | Deleted |
| LLM: DeepSeek R1 | Groq `llama-3.1-8b-instant` | Documented correctly |
| JWT access token lasts 24 h | Code default was 15 minutes | Documented correctly |

---

## 3. Findings and fixes by area

### 3.1 Machine learning

- **One feature module.** `ml-service/deltabox_ml/features.py` defines the 11 point-in-time features and is used by both `train.py` and `/v3/predict`. The backend now sends only driver code, season, round and grid position. Parity tests compare training-path and serving-path features for the same driver and race, including drivers who switched teams.
- **Point-in-time correctness.** Each feature uses only races before the target race. Team-at-circuit history resolves the constructor from the target race's qualifying entry first, then the same season, then prior seasons.
- **Classified finishers only.** Training excludes DNFs, using the predicate `status = 'Finished' OR status = 'Lapped' OR status ~ '^\+[0-9]+ Laps?$'`. The build fails if more than 1% of rows are skipped unexpectedly.
- **Baselines first.** A grid-position-only baseline (MAE 2.80 in 2025, 2.75 in 2026) is reported next to every model, so every claim is relative.
- **Time-based evaluation.** Evaluation A trains through 2024 and tests on 2025; evaluation B tests on 2026; evaluation C varies the training window. An earlier mistake had A/B on 2010+ while the final model used 2020+; this was corrected.
- **Uncertainty.** q80 of absolute residuals on 419 held-out 2025 rows = 3.75 positions. Validated on 296 rows from 2026: 88.18% coverage. The position distribution comes from the empirical residual PMF.
- **Latency.** RF `n_jobs` set to 1 for single-row inference (~43 ms → ~9 ms). Measured with a stage breakdown on the deployed configuration.
- **Honest API.** `/v3/predict` returns only model output, the interval, real features and global RF importances labelled as global. Eleven heuristic helpers that produced "insights", "confidence reasons" and "trend" text were deleted.

### 3.2 Data pipeline

- **Pagination.** Ingestion now pages with `MRData.total` / `limit` (limit 100, 200-page safety cap) and runs each season in its own `REQUIRES_NEW` transaction.
- **Honest status.** Errors propagate, and a run with errors ends as `COMPLETED_WITH_ERRORS` instead of reporting success.
- **Upserts.** Results are upserted by (race, driver). A misnamed Spring Data finder (`findByIdAndDriverId` where `findByRaceIdAndDriverId` was meant) caused duplicate-key failures; fixed, with a `@DataJpaTest` that exercises the real finder names.
- **Race sync.** The hourly race sync deleted the entire `race` table and reinserted it, giving every row a new ID. Any client holding a race ID got a 404 after a sync. It now upserts in one transaction: schedule rows by (season, round) and result rows by (season, round, driver). Two unique indexes back this, a partial one for schedule rows because Postgres treats NULLs as distinct in a regular unique index.
- **Backfill runner.** A one-shot `ApplicationRunner` with explicit year range, force flag, timeout and a proper process exit code, so it is usable from scripts.

### 3.3 Security

- Refresh tokens were accepted as bearer tokens; now rejected (`isAccessToken` check), with an integration test covering no token → 401, refresh-as-bearer → 401, USER on admin route → 403, ADMIN → 200.
- `/api/debug/**` and `/api/admin/**` restricted to ADMIN; `/error` permitted so a 403 is not rewritten as a 401.
- The JWT secret had a hardcoded default. The app now fails fast on a missing secret or one under 32 bytes.
- The ML service was publicly callable. It now requires an internal token (compared in constant time) on every route except `/health`, and fails closed if the token is not configured.
- LLM endpoints had no rate limits. Now limited to 10/min and 50/day per IP plus 500/day globally, with `Retry-After`. The first version trusted the client-controlled first `X-Forwarded-For` entry and held its lock during the LLM call; both fixed, along with an eviction race.
- Swagger disabled in production; message length capped on the race-engineer endpoint.
- A third-party API key had been committed inside test-report documents. The key was revoked and the documents deleted.

### 3.4 Reliability and operations

- **Connection-pool leak.** `/v3/predict` did not return connections to the pool on not-found paths, and a catch-all mapped every failure to 503. Connections are now released in `finally` with a rollback, and errors map to 400 / 404 / 503 / 500 correctly.
- **Health checks.** ML `/health` returns 503 unless the v3 models and the interval file are loaded. The backend Docker healthcheck uses `$PORT` instead of a hardcoded 8080.
- **Keep-alive.** A self-ping job kept the free-tier services awake and used up the monthly instance hours. It also contained a no-op localhost ping. It is now disabled by default.
- **Scheduler.** Each sync step runs in isolation with its own error logging; the current year is computed from an injectable clock instead of being hardcoded.
- **Timeouts.** Outbound HTTP has explicit connect and read timeouts.

### 3.5 Cleanup

- Deleted the legacy `backend/ml/` FastAPI app, v2 models, nine old training scripts, the v1/v2 ML endpoints (`/predict`, `/compare`, `/simulate`, `/insights`, `/telemetry`), and unreachable backend routes and DTOs. Each was confirmed with a project-wide search first.
- Deleted 41 stale documents that repeated the old claims.
- Net change across the cleanup commits: roughly 21,000 lines removed.

---

## 4. Root causes

1. **Claims were written before they were measured.** Numbers went into the README first and were rarely re-checked once the code changed.
2. **Two implementations of the same logic.** Features existed in Java and Python, and nothing forced them to agree.
3. **Success was the default status.** Ingestion, the ML service and the scheduler reported success or 503 regardless of what actually happened, so failures stayed invisible.
4. **No baselines.** Without a grid-order baseline, an MAE number had no reference point, and the podium result could not be seen.
5. **The UI was ahead of the backend.** Features were built in the frontend first and wired to whatever endpoint existed, including ones returning defaults.

---

## 5. What I do differently now

- Measure first, then write the claim, and keep the number next to the script that produced it (`metrics_v3.json`, `interval_v3.json`, `latency_v3.json`).
- One feature definition, shared by training and serving, with a parity test.
- Every model is reported against a trivial baseline.
- Uncertainty is validated on data the model has not seen, not inferred from model agreement.
- Every external API call is checked for pagination and every status field for honesty.
- Auth is tested as a matrix (no token, wrong token type, wrong role, right role), not one happy path.
- Secrets live only in the deployment platform and a password manager, never in the repo or in file names.

---

## 6. Known remaining debt

| Item | Impact | Plan |
|---|---|---|
| Feature computation runs 9 sequential SQL queries | Fine locally (~7 ms); slower against a remote database | Collapse into one query |
| Grid scenarios call the model once per grid position | 5 positions is fine; 22 takes seconds | Batch endpoint that computes features once |
| Mild pessimistic RF bias (most common residual −1) | Predictions skew slightly worse than actual | Evaluate a residual bias correction on held-out data |
| No DNF probability | Predictions assume the driver finishes | Separate classifier for DNF risk |
| Refresh tokens are stateless | No server-side revocation | Rotation with storage |
| Flyway disabled in production | Schema changes are applied by hand | Enable with a baseline |
| `race.date` stored as text | Ordering relies on ISO date format from the API | Migrate to a date type |
| Production latency not measured | Only local numbers are reported | Measure after deploy |
| Ingestion is N+1 against the database | Slow backfills over a remote connection | Batch lookups |

---

## 7. Reference numbers

| Metric | Value |
|---|---|
| Training data | 2020+ classified finishers |
| Features | 11, point-in-time |
| RF, held-out 2025 | MAE 2.37, R² 0.65 (419 rows) |
| RF, 2026 | MAE 2.23, R² 0.70 (296 rows) |
| Grid baseline | MAE 2.80 (2025), 2.75 (2026) |
| XGBoost | MAE 2.50 (2025), 2.36 (2026) |
| RF + XGB blend | MAE 2.42 (2025), 2.27 (2026) |
| Podium precision, RF vs grid | 72.2% vs 77.8% (2025), 72.5% vs 74.5% (2026) |
| 80% interval | q80 = 3.75 positions, 88.18% coverage on 2026 |
| Disagreement vs error | Spearman 0.009 (2025), 0.087 (2026) |
| Latency (local) | ~12 ms model, ~7 ms features, ~23 ms p50 end to end |
| Tests | Backend 77, ML service 24 + 8 database-gated |
