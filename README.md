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

# 2. Backend (Spring Boot, Java 21, virtual threads) — http://localhost:8081
cd backend
./cya run                         # API + continuous polling; reads ../.env automatically
# Different port: SERVER_PORT=9090 ./cya run

# 3. Web (Vite + React + TS + Tailwind + shadcn/ui) — http://localhost:5173
cd web
npm install
npm run dev                       # proxies /api to http://localhost:8081
# Backend on another port: VITE_API_TARGET=http://localhost:9090 npm run dev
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

## Classification (IT or not, category, level, ...)
```bash
cd backend
./cya classify             # classify jobs never classified or classified by older rules, then print a report
./cya classify --all       # reclassify every job
./cya classify --report    # report only
```
Rules, not a model: `backend/src/main/resources/classifier/it-rules.yml` (IT/non-IT, category,
subcategory; title first, description decides ambiguous titles) and `tech-tags.yml`. Level, work mode,
employment type, visa sponsorship and salary come from small detectors in `pipeline/classify/`.
A `rescues:` section gives titles the rules called non-IT a second chance: for example, any
"Product Manager" title (not Product Marketing, not insurance) becomes a Technical PM if its description has
at least 3 distinct software terms (software, platform, API, data, engineering team...).
Every decision stores the rule id that made it (`jobs.classifier_rule`), so you can see why a job was
classified the way it was. To tune without rebuilding, point `CYA_CLASSIFIER_RULES_PATH` (or
`CYA_CLASSIFIER_TAGS_PATH`) at an edited copy, bump its `version:`, and run `./cya classify`.
The report lists 30 random titles per category and 30 random non-IT titles, for catching mistakes.

- **Non-IT jobs** are kept in Postgres (`is_it = false`) but never indexed.
- **Unknown level** stays empty in Postgres. In search it is `NOT_SPECIFIED` ("Not specified" in the UI).
- **Salary** is stored as posted: `salary_period` is `YEAR` or `HOUR`, and hourly figures stay hourly.
  `salary_min_annual` / `salary_max_annual` (hourly × 2080) exist only for filtering and sorting.

## Search index (Meilisearch)
```bash
./cya reindex              # rebuild index `jobs` from Postgres into `jobs_tmp`, then swap (no downtime)
```
- **What is indexed:** IT jobs only. A closed job stays indexed (`closed = true`) and is hidden by
  default; it is removed 30 days after closing.
- **How it stays in sync:** every change to a job sets `jobs.index_dirty_at`. The server applies dirty
  rows after each poll, and also every 30s as a safety net. If Meilisearch is down, nothing is lost:
  the rows stay dirty until it is back.
- **CLI commands** (`classify`, `discover`, `poll-once`) only mark rows. A running server, or
  `./cya reindex`, applies them.

## API (http://localhost:8081)
| Endpoint | What |
|---|---|
| `GET /api/jobs` | Search IT jobs. See the parameters below. |
| `GET /api/jobs/facets/{company\|state}?facetQuery=` | Search the values of a large facet (company, state) with counts that respect the other filters; takes the same parameters as `/api/jobs` |
| `GET /api/jobs/{id}` | Full job from Postgres: description, classification, and the rule that decided it |
| `PUT /api/jobs/{id}/status` | Body `{"status":"SAVED"\|"APPLIED"\|"HIDDEN"\|null}` |
| `GET/POST /api/saved-searches`, `GET/PUT/DELETE /api/saved-searches/{id}` | Saved searches: `name`, `query`, `filters` (same keys as `/api/jobs`), `alertsEnabled` |
| `GET /api/stream` | Server-Sent Events: `new-job` events (JobSummary JSON) plus a heartbeat comment every 25s |
| `GET /api/admin/sources` | Sources with open / open-IT job counts. Filters: `type`, `status`, `tier`, `q`, `page`, `size` |
| `GET /api/admin/stats` | Jobs, sources by tier and status, new IT jobs (1h/24h/7d), polls in the last hour, index state, projected per-host load |
| `POST /api/dev/emit-test-job` | Only with `CYA_DEV_ENABLED=true`: sends a fake `new-job` event, to test the live feed |
| `GET /api/health` | 503 if Postgres or Meilisearch is down |

**`GET /api/jobs` parameters**
- **Text search:** `q`.
- **Facet filters:** `category`, `subcategory`, `level` (`NOT_SPECIFIED` matches jobs with no level),
  `workMode`, `state`, `company`, `employmentType`, `sponsorship`, `locationConfidence`, `tags`.
  - Values are OR within one filter and AND across filters.
  - Repeat a parameter or use commas: `level=SENIOR,STAFF_PLUS`.
- **Other filters:**
  - `since=1h|24h|7d`: `freshAt` falls in that window (see below).
  - `fresh=true`: only jobs found after the baseline (`isBaseline=false`), i.e. genuinely new postings.
  - `salaryMin`: a yearly figure, compared with the top of the range (hourly pay × 2080).
  - `status=SAVED|APPLIED|HIDDEN`. Without it, hidden jobs are left out.
- **Sorting and paging:**
  - `sort=newest` (the default, by `freshAt`) `|posted|salary|relevance`.
  - `page` and `size` (at most 100). Up to 200,000 results can be paged through.

**Freshness (`freshAt`, `isBaseline`).** Jobs already listed when a source was first polled are
*baseline* jobs: we didn't see them appear, so their `freshAt` is the company's posted date (or first
detection if the company gives none). Jobs found later have `freshAt` = first detection. The UI shows
baseline jobs as "Posted <date>" and new ones as "Detected X min ago", with a NEW badge under an hour.

The response has `hits`, `totalHits`, `totalPages` and `facets`. Facet counts are disjunctive: the count
next to a value is what you would get by adding that value to your current selection. Errors are
`application/problem+json`.

```bash
curl "localhost:8081/api/jobs?q=backend&level=SENIOR&workMode=REMOTE&salaryMin=180000"
curl -N localhost:8081/api/stream
```

## Check it works
```bash
curl localhost:8081/api/health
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
| Web unit tests | `cd web && npm test` |
| UI screenshots (backend on 8081 with `CYA_DEV_ENABLED=true`, `npm run dev` running) | `cd web && npx playwright install chromium` once, then `node scripts/screenshots.mjs ../reports/screenshots` |
| Add a shadcn/ui component | `cd web && npx shadcn@latest add <name>` |
| Stop infrastructure | `docker compose down` (data kept in volumes) |
| Wipe all data | `docker compose down -v` |
| Postgres shell | `docker compose exec postgres psql -U cya -d cya` |

## Configuration (.env)
| Variable | Purpose |
|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_HOST`, `POSTGRES_PORT` | Database |
| `MEILI_MASTER_KEY` (16+ bytes), `MEILI_URL`, `MEILI_PORT` | Meilisearch |
| `SERVER_PORT` | Backend HTTP port (default 8081) |
| `CYA_CONTACT_EMAIL` | Contact address sent in the crawler User-Agent |
| `CYA_POLLING_ENABLED` | Continuous polling for a plain `./cya` start (default `false`) |
| `CYA_CLASSIFIER_RULES_PATH`, `CYA_CLASSIFIER_TAGS_PATH` | Optional edited copies of the classifier rule files |
| `CYA_DEV_ENABLED` | Dev endpoints (`POST /api/dev/emit-test-job`); default `false` |

Polling knobs (tiers, jitter, backoff, per-host rate limits, concurrency) are under `cya.polling` in
`backend/src/main/resources/application.yml`; override any of them with env vars, e.g.
`CYA_POLLING_RATE_LIMIT_DEFAULT_PER_SECOND=1`.

| Setting | Default | Purpose |
|---|---|---|
| `cya.polling.rate-limit.hosts."[index.commoncrawl.org]"` | 0.5 req/s, burst 1 | Be gentle with the shared CDX server |
| `cya.polling.tiering.hot-open-it-jobs` / `warm-open-it-jobs` | 30 / 3 | Open US IT jobs needed for HOT / WARM. A board with 0 open IT jobs is always COLD |
| `cya.polling.tiering.hot-new-per-week` / `warm-new-per-week` | 5 / 1 | New IT jobs per week needed for HOT / WARM |
| `cya.search.sync-enabled` | true | Apply job changes to Meilisearch after each poll (CLI commands turn it off) |
| `cya.search.flush-interval` | 30s | Safety-net flush of rows changed outside polls |
| `cya.search.purge-cron` | 04:30 daily | Remove jobs closed more than 30 days ago from the index |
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
