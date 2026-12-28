# DeltaBox

A Formula 1 data and race-prediction platform: live standings, telemetry comparison, race-strategy tooling, and a machine-learning model for finishing-position predictions.

Live: [delta-box.vercel.app](https://delta-box.vercel.app) · Repo: [github.com/Mohammad-Adnan-Shakil/DeltaBox](https://github.com/Mohammad-Adnan-Shakil/DeltaBox)

---

## What it does

- **Apex Intelligence** — race finishing-position prediction from a Random Forest model (XGBoost is evaluated alongside as a reference, not served), with an 80% empirical prediction interval and a grid-position what-if that re-runs the real model for alternative starting positions.
- **Race Engineer** — live or replay race-strategy tool pulling real session state from OpenF1, a rule-based scenario engine (undercut, overcut, pit window, threat assessment, safety car contingency, championship impact), plus a Groq-powered (`llama-3.1-8b-instant`) chat for strategy questions.
- **Delta Analyst** — lap-by-lap telemetry comparison between two drivers (speed, throttle, brake), sourced from OpenF1.
- **Live standings, race calendar, and driver pages** — synced daily from Jolpica (Ergast-compatible), backed by a historical archive going back to 1950.
- **Auth and activity history** — custom JWT + RBAC with refresh tokens, and per-user activity history across the three features above.

---

## Architecture

```mermaid
graph LR
    FE["React + Vite<br/>(Vercel)"] --> BE["Spring Boot 3.2.5 / Java 21<br/>(Render, Docker)"]
    BE --> ML["Flask ML service<br/>(Render, gunicorn)"]
    BE --> DB[("Neon Postgres")]
    ML --> DB
    BE --> JOLPICA["Jolpica"]
    BE --> OPENF1["OpenF1"]
    BE --> GROQ["Groq (llama-3.1-8b-instant)"]
```

Three independently deployed services: the React frontend on Vercel, the Spring Boot backend and the Flask ML service both on Render, sharing one Neon Postgres database. The backend is the only service that talks to Jolpica, OpenF1, and Groq; the ML service only talks to the database and the backend.

---

## Model and evaluation

The served model is a Random Forest regressor predicting finishing position. XGBoost is trained and evaluated alongside it as a reference, not served. Both use 11 point-in-time features (career and recent-form averages, circuit history, grid position, team-at-circuit history, career race count) computed directly in SQL from the database by one shared Python module used for both training and serving, so the features a model sees in training are exactly what it sees at inference time (parity-tested).

Training data is restricted to 2020+ classified finishers, with a time-based split (not a random split) so evaluation never trains on future races relative to the test set. Extending the training window further back (2010+, 2014+, 2018+, 2022+) was tested and did not improve MAE — it stayed in the ~2.35–2.37 range regardless of how much older data was added.

| Model | 2025 held-out MAE | 2025 held-out R² | 2026 MAE | 2026 R² |
|---|---|---|---|---|
| Random Forest (served) | 2.37 | 0.65 | 2.23 | 0.70 |
| XGBoost (reference) | 2.50 | 0.62 | 2.36 | 0.66 |
| RF + XGBoost blend | 2.42 | 0.64 | 2.27 | 0.69 |
| Grid-position-only baseline | 2.80 | 0.40 | 2.75 | 0.41 |

Blending RF and XGBoost performs worse than Random Forest alone on both years, which is why the blend isn't served.

Latency, measured locally (not production): ~23 ms p50 end to end, of which ~12 ms is model inference and ~7 ms is the feature queries.

---

## Uncertainty

Predictions ship with an 80% empirical prediction interval built from held-out residuals (q80 = 3.75 positions), plus a full finishing-position distribution derived from the residual PMF rather than just a point estimate. Coverage was validated against the actual 2026 season: 88.18% of results landed inside the interval.

RF/XGBoost disagreement was tested as a possible per-prediction confidence signal — the hypothesis that races where the two models disagree more are races where either is more likely to be wrong. Measured on the 2025 held-out set, the Spearman correlation between disagreement and actual error was 0.009: no usable relationship, so it was dropped rather than shipped as a confidence indicator.

---

## Security

- JWT access tokens expire in 15 minutes; refresh tokens in 7 days.
- Role-based access control gates admin routes.
- Refresh tokens are rejected if presented as a bearer (access) token.
- The two LLM-backed endpoints (Race Engineer chat, telemetry analysis) are rate-limited per-IP and globally.
- The backend and ML service authenticate to each other with a shared internal token.
- The backend fails fast at boot if the JWT signing secret is weak.

---

## Engineering highlights

- **Training/serving skew.** Feature computation used to live in two places — the offline training script and the Flask service — and they could silently drift apart. Moved both onto one shared Python module that builds the 11 features from SQL, so training and serving are now parity-tested against the same code path instead of two implementations that happened to agree.
- **A silent ingestion truncation.** Jolpica (the Ergast-compatible data source) paginates at 100 rows per page. Ingestion that didn't paginate past the first page silently truncated every season's results to 100 rows — no error, just an incomplete historical archive.
- **A confidence signal that didn't hold up.** RF/XGBoost disagreement looked like a reasonable proxy for prediction confidence. Measured against actual error on the 2025 held-out set, it had a Spearman correlation of 0.009 — effectively none — so it was removed instead of shipped.
- **A connection-pool leak on error paths.** The ML service's database work wrapper didn't release the pooled connection back on every exit path (including 404-style not-found cases), leaking one connection per miss until the pool was exhausted under sustained traffic. Fixed by routing every return path, success or failure, through the same release.
- **Race sync replaced delete-and-rebuild with upsert.** The daily sync job used to delete all races for a season and reinsert them, which is unsafe under concurrent reads and discards primary keys. Replaced with an upsert keyed on `(season, round)`.
- **Rate limiter lock scope and spoofable client IP.** The LLM rate limiter originally read the first entry in `X-Forwarded-For`, which a client can set to anything, letting a request claim a fresh per-IP bucket at will. Fixed to read the right-most entry (the one Render's proxy appends). The lock was also narrowed from one shared lock to a per-client lock, so unrelated clients no longer serialize behind each other's rate-limit checks.

---

## Known limitations

- Both Render services are on the free tier, so cold starts after idle periods are real and user-visible, despite a keep-alive job.
- The latency numbers above are local measurements, not production — production adds a network hop between services plus Render's cold-start variance.
- The Random Forest model carries a mild pessimistic bias (its predictions skew slightly worse than actual finishing position on average).
- The what-if simulator's only input is grid position; it doesn't model pit strategy, weather, or tyre choice.
- Feature importances are global (impurity-based from the trained trees), not per-prediction explanations.
- Flyway is disabled in production; schema changes are applied manually against Neon.

---

## Data

The historical archive (standings, race results, driver pages) is ingested from Jolpica back to 1950. The production database itself holds 2020–2026, which is also the model's training window. A daily sync job runs at 06:00 UTC and upserts races by `(season, round)`.

---

## Run locally

Prerequisites: Java 21+, Node.js 18+, Python 3.11+, a PostgreSQL connection (Neon or local).

```bash
# Backend
cd backend
./mvnw spring-boot:run

# ML service
cd ml-service
pip install -r requirements.txt
python app.py

# Frontend
cd frontend
npm install
npm run dev
```

Environment variables (names only — see [DEPLOY.md](./DEPLOY.md) for the full list, what each one does, and deployment steps):

**Backend:** `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `JWT_SECRET_KEY`, `JWT_EXPIRATION_MS`, `ML_SERVICE_URL`, `ML_SERVICE_TOKEN`, `GROQ_API_KEY`, `OPENF1_API_URL`, `FRONTEND_URL`, `PORT`

**ML service:** `DATABASE_URL`, `ML_SERVICE_TOKEN`, `PORT`

---

## Tests

Backend: 77 tests. ML service: 24 tests, plus 8 database-gated tests that only run with a live database connection.

---

## Author

**Mohammad Adnan Shakil**
CSE Student, Presidency University, Bengaluru

[GitHub](https://github.com/Mohammad-Adnan-Shakil) · [LinkedIn](https://linkedin.com/in/mohammadadnanshakil)
