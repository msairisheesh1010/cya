# Cya — real-time US IT job tracker

Detects newly posted IT jobs directly from company career sites and their hiring platforms
(Greenhouse, Lever, Ashby, Workday, …) and shows them in a live, searchable web app.
Full spec: [CLAUDE.md](CLAUDE.md) · Build phases: [BUILD_PLAN.md](BUILD_PLAN.md)

## Prerequisites
- JDK 21 (`java -version`)
- Node.js 20+ (`node -v`)
- Docker Desktop (`docker compose version`)
- Maven is optional — use the bundled wrapper `backend/mvnw`.

## First-time setup
```bash
cp .env.example .env
# Edit .env and set real secrets, e.g.:
#   POSTGRES_PASSWORD=$(openssl rand -hex 16)
#   MEILI_MASTER_KEY=$(openssl rand -hex 24)
```

## Run (development)
```bash
# 1. Infrastructure: PostgreSQL 16 + Meilisearch
docker compose up -d
docker compose ps                 # both should show (healthy)

# 2. Backend (Spring Boot, Java 21, virtual threads) — http://localhost:8080
cd backend
./cya run                         # API + continuous polling; reads ../.env automatically
# Different port: SERVER_PORT=8081 ./cya run

# 3. Web (Vite + React + TS + Tailwind + shadcn/ui) — http://localhost:5173
cd web
npm install
npm run dev                       # proxies /api to http://localhost:8080
# Backend on another port: VITE_API_TARGET=http://localhost:8081 npm run dev
```

`backend/cya` rebuilds the jar (incremental, tests skipped) and picks JDK 21 via `/usr/libexec/java_home`
if `JAVA_HOME` isn't set. Plain `./mvnw spring-boot:run` also works (API only, polling off).

## Polling commands
```bash
cd backend
./cya poll-once --dry-run     # fetch + parse every source, print counts and samples, write nothing
./cya poll-once               # poll every source once and store results, then exit
./cya poll-once --company=stripe --type=GREENHOUSE   # filter (company/key substring, source type)
./cya run                     # API server + scheduler (polls due sources every 5s tick)
./cya                         # API server only (polls if CYA_POLLING_ENABLED=true)
```
The first successful poll of a source stores its jobs as **baseline** (they existed before we watched,
so they are not "new"). Later polls send `If-None-Match`; unchanged boards answer `304` and cost almost
nothing. Sources live in `backend/src/main/resources/seed/companies.yml`, upserted at every startup.

Useful queries:
```bash
docker compose exec postgres psql -U cya -d cya -c \
  "select outcome, count(*), sum(new_jobs) from poll_runs group by outcome"
docker compose exec postgres psql -U cya -d cya -c \
  "select source_key, poll_tier, status, last_job_count, consecutive_errors, next_poll_at from company_sources"
```

## Discovery (Greenhouse, Lever, Ashby boards from Common Crawl)
```bash
cd backend
./cya discover --limit=500    # test run: crawl the index, validate up to 500 boards, register, sync, report
./cya discover                # full run (resumes where the last run stopped)
./cya discover --crawls=2     # how many recent Common Crawl indexes to read (default 4)
./cya discover --skip-crawl   # don't read the index again; only validate/register/sync what is known
./cya discover --no-sync      # register valid boards but leave their first (baseline) poll to the scheduler
./cya discover --retier       # re-apply the tier rule to all synced sources, then report (no network)
./cya discover --report       # print the report only
```
Steps:
1. Query the Common Crawl CDX index for `boards.greenhouse.io`, `job-boards.greenhouse.io`,
   `jobs.lever.co` and `jobs.ashbyhq.com` URLs and extract unique board tokens.
2. Check that each token returns jobs, using a light request with no descriptions. This is rate-limited
   per host.
3. Register valid boards as **COLD** sources (`origin = DISCOVERY`).
4. Run their first sync, which stores the jobs as baseline.
5. Re-tier: sources with US jobs or frequent postings are promoted to WARM or HOT.

Progress is stored in `discovery_pages` and `discovered_boards`, so re-running is idempotent and
resumes after a crash or Ctrl-C. Boards already in the seed are linked, not duplicated.

## Check it works
```bash
curl localhost:8080/api/health
# {"status":"OK","db":"UP","search":"UP","virtualThreads":true,...}
```
`/api/health` returns **503** with `"status":"DEGRADED"` if Postgres or Meilisearch is down.

## Common commands
| What | Command |
|---|---|
| Backend tests | `cd backend && ./mvnw test` |
| Backend jar | `cd backend && ./mvnw package` → `target/cya-backend.jar` |
| Web production build | `cd web && npm run build` |
| Web lint | `cd web && npm run lint` |
| Add a shadcn/ui component | `cd web && npx shadcn@latest add <name>` |
| Stop infrastructure | `docker compose down` (data kept in volumes) |
| Wipe all data | `docker compose down -v` |
| Postgres shell | `docker compose exec postgres psql -U cya -d cya` |

## Configuration (.env)
| Variable | Purpose |
|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_HOST`, `POSTGRES_PORT` | Database |
| `MEILI_MASTER_KEY` (16+ bytes), `MEILI_URL`, `MEILI_PORT` | Meilisearch |
| `SERVER_PORT` | Backend HTTP port (default 8080) |
| `CYA_CONTACT_EMAIL` | Contact address sent in the crawler User-Agent |
| `CYA_POLLING_ENABLED` | Continuous polling for a plain `./cya` start (default `false`) |

Polling knobs (tiers, jitter, backoff, per-host rate limits, concurrency) are under `cya.polling` in
`backend/src/main/resources/application.yml`; override any of them with env vars, e.g.
`CYA_POLLING_RATE_LIMIT_DEFAULT_PER_SECOND=1`.

| Setting | Default | Purpose |
|---|---|---|
| `cya.polling.rate-limit.hosts."[index.commoncrawl.org]"` | 0.5 req/s, burst 1 | Be gentle with the shared CDX server |
| `cya.polling.tiering.hot-open-us-jobs` / `warm-open-us-jobs` | 150 / 10 | Open US jobs needed for HOT / WARM. A board with 0 open US jobs is always COLD |
| `cya.polling.tiering.hot-new-per-week` / `warm-new-per-week` | 5 / 1 | New jobs per week needed for HOT / WARM |
| `cya.polling.tiering.frequency-min-age` | 7d | A source must be this old before its posting frequency counts |
| `cya.discovery.crawls` | 4 | Recent Common Crawl indexes to read |
| `cya.discovery.request-timeout` | 90s | CDX requests are slow |
| `cya.discovery.max-page-attempts` / `max-token-attempts` | 5 / 3 | Retries before giving up on an index page or a board |
| `cya.discovery.validation-concurrency` | 6 | Concurrent validations per ATS (the host rate limit still applies) |

Re-tiering runs once right after a source's first sync, and daily at 04:15 (`cya.polling.retier-cron`).
The thresholds are sized so the steady-state polling load stays under 80% of every host's rate limit.
The discover report's "projected steady state" section marks any host above 80%. If you change the
thresholds, run `./cya discover --retier` to check.

## Layout
```
backend/   Spring Boot app (com.cya.*: config, registry, discovery, adapters, polling,
           pipeline, search, events, api, alerts, health); Flyway migrations in
           src/main/resources/db/migration; recorded fixtures in src/test/resources/fixtures
web/       React app (src/components, pages, hooks, api, lib; shadcn/ui in components/ui)
```

### Notes
- Playwright for Java downloads its browsers on first use (Phase 6). To pre-install:
  `cd backend && ./mvnw exec:java -e -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"`
- The Meilisearch Java client uses OkHttp 5; `okhttp-jvm` is declared explicitly in `pom.xml`
  because Maven resolves the plain `okhttp` 5 artifact to an empty jar.
