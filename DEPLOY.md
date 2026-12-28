# Deploy

Two Render services: `DeltaBox-2` (Spring Boot backend, Docker) and `DeltaBox-1`
(Flask ML service, root dir `ml-service/`, gunicorn). `render.yaml` at the repo root
describes both.

## Environment variables

Names and purpose only — no values live in this file, `render.yaml`, or git.

### Backend (`DeltaBox-2`)

| Variable | Required | Purpose |
|---|---|---|
| `PORT` | no (default 8080) | Server port |
| `SPRING_DATASOURCE_URL` | **yes** | Postgres JDBC connection string |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | no | Only needed if not embedded in the URL |
| `ML_SERVICE_URL` | **yes** | Base URL of the ML service |
| `ML_SERVICE_TOKEN` | no, but should be set | Shared secret sent as `X-Internal-Token` to the ML service — must match the ML service's `ML_SERVICE_TOKEN` |
| `JWT_SECRET_KEY` | **yes** | JWT signing secret |
| `JWT_EXPIRATION_MS` | no (default 900000) | Access-token lifetime |
| `GROQ_API_KEY` | **yes** | Groq chat API key |
| `OPENF1_API_URL` | no | OpenF1 base URL override |
| `FRONTEND_URL` | no | CORS allowed origins |
| `CACHE_TTL` | no | Cache TTL seconds |
| `ML_KEEPALIVE_ENABLED` | no (default false) | Internal ML keep-alive ping; leave off, GitHub Actions + UptimeRobot already cover this |
| `HTTP_CONNECT_TIMEOUT_MS` / `HTTP_READ_TIMEOUT_MS` | no | Outbound timeouts to the ML service |
| `SPRING_PROFILES_ACTIVE` | **yes** | Must be `production` |

### ML service (`DeltaBox-1`)

| Variable | Required | Purpose |
|---|---|---|
| `PORT` | no (default 5000) | Gunicorn bind port |
| `DATABASE_URL` | **yes** (for `/v3/predict`) | Postgres connection string for feature building |
| `ML_SERVICE_TOKEN` | no, but should be set | Shared secret checked against the backend's `X-Internal-Token` header — must match the backend's `ML_SERVICE_TOKEN` |

**`DATABASE_URL` on the ML service uses `postgres://` (or `postgresql://`) format, not
`jdbc:...`.** `psycopg2` connects with it directly; a JDBC-style URL will fail to parse.

Flyway is disabled in production (`spring.flyway.enabled=false` in
`application-production.properties`) — schema changes that aren't handled by
`ddl-auto` must be applied by hand against Neon (see below).

## Pre-merge checklist

- [ ] `render.yaml` service names match the live Render dashboard names (`DeltaBox-2`, `DeltaBox-1`)
- [ ] No real secret values committed anywhere (render.yaml, properties files, this file)
- [ ] All secrets in `render.yaml` are `sync: false` with no `value`
- [ ] Backend compiles: `cd backend && .\mvnw.cmd -q compile`
- [ ] New Flyway migrations reviewed for anything that needs a manual Neon step (see below)
- [ ] `ML_SERVICE_URL` (backend) and the ML service's actual hostname still match

## Post-merge verification

1. Backend health: `GET https://<backend-host>/api/health` → 200
2. ML health: `GET https://<ml-host>/health` → 200 with `models_loaded: true`
3. Run one prediction through the UI (Apex Intelligence) and confirm it returns a real result, not a 503
4. Run one grid-position what-if / scenario call and confirm it returns a result

## Neon manual schema step

Flyway is disabled in production, so migration files under
`backend/src/main/resources/db/migration/` are **not** auto-applied against Neon.
After the new code (from this branch) is deployed, run the following SQL once, by hand,
against the Neon database — this is the content of `V13__Add_Race_Season_Round_Unique_Constraint.sql`:

```sql
CREATE UNIQUE INDEX uq_race_season_round_schedule
    ON race (season, round)
    WHERE driver_id IS NULL;

ALTER TABLE race
    ADD CONSTRAINT uq_race_season_round_driver UNIQUE (season, round, driver_id);
```

This enforces at most one schedule row per `(season, round)` and at most one result row
per `(season, round, driver_id)`. It fails loudly (does not silently dedupe) if duplicates
already exist — check for and clean up duplicate rows first if it errors.
