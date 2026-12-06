# Cya — real-time US IT job tracker

Detects newly posted IT jobs directly from company career sites and their hiring platforms
(Greenhouse, Lever, Ashby, Workday, …) and shows them in a live, searchable web app.
Full spec: [CLAUDE.md](CLAUDE.md) · Build phases: [BUILD_PLAN.md](BUILD_PLAN.md)

## Coverage

As of December 5, 2026 (end of Phase 5b):

| | |
|---|---|
| Companies | 8,791 |
| Sources polled | 8,579 of 8,757 (10 platforms) |
| Open US jobs | 322,847 |
| Open US IT jobs | 44,126, at 4,218 companies |

| Platform | Sources polled | Open US IT jobs |
|---|---:|---:|
| Greenhouse | 4,285 | 21,537 |
| Ashby | 1,974 | 9,703 |
| Workday | 174 | 5,448 |
| SmartRecruiters | 397 | 2,979 |
| Oracle | 45 | 1,486 |
| Lever | 201 | 1,198 |
| Jobvite | 218 | 696 |
| iCIMS | 127 | 607 |
| BambooHR | 1,081 | 389 |
| Workable | 77 | 83 |

- **Load:** every host and platform stays under 80% of its rate limit. The busiest is Greenhouse at about 62%;
  Workday as a whole is at 35% measured and 50% projected.
- **Not covered:** SuccessFactors. The 34 classic career sites found aren't supported, and no RMK sites were found.
- **Still being crawled:** 295 Common Crawl index pages are unread (249 for enterprise platforms, 46 for Greenhouse,
  Lever and Ashby) because the index often returns 504s. The crawl runs daily until they're all read.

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

## Enterprise platforms (Workday, iCIMS, Oracle, SuccessFactors, ...)
### Add a company by careers URL
Open **http://localhost:5173/admin** (gear icon in the header), paste any careers page and press **Detect**,
then **Add and start polling**. Or use the API:
```bash
curl -s "localhost:8081/api/admin/companies/resolve?url=https://www.capitalonecareers.com/"   # dry run
curl -s -XPOST localhost:8081/api/admin/companies -H 'Content-Type: application/json' \
     -d '{"careersUrl":"https://www.capitalonecareers.com/","name":"Capital One"}'
# 201 created · 200 already registered · 422 platform without an adapter / nothing found (still recorded)
curl -s localhost:8081/api/admin/companies?status=UNSUPPORTED                                  # Phase 6 candidates
```
The **PlatformFingerprinter** checks, in order:
1. The URL itself. A pasted `*.myworkdayjobs.com` link is conclusive, so no request is made.
2. The page after redirects: iframes, script and stylesheet sources, links, forms, inline config, and
   platform markers.
3. Up to two "Search jobs" links on the same site.
4. A headless Chromium load (Playwright) that records the page's network requests. This only runs when
   adding a company, never on a poll. On first use, Playwright downloads its browsers (about 300 MB) to
   `~/Library/Caches/ms-playwright`. To turn this step off, set `cya.discovery.browser-fallback: false`.

robots.txt is honored. Sites that refuse automated requests (HTTP 403) are reported as *blocked* and left
alone. Cya does not try to get around bot protection.

It detects Greenhouse, Lever, Ashby, Workday, iCIMS, SuccessFactors, Oracle, SmartRecruiters, Jobvite,
Workable and BambooHR, which can all be polled. It also detects Taleo, Phenom, Eightfold, Avature, UKG,
ADP, Dayforce and Paylocity, but those have no adapter yet.

### Large employers seed
```bash
cd backend
./cya resolve --write=src/main/resources/seed/enterprise.yml   # resolve all, write the seed, baseline polls, report
./cya resolve --only=walmart --no-sync                         # one company, no polling
./cya resolve --full                                           # full sync of every enterprise source now (learns IT scopes), re-tier
./cya resolve --repoll                                         # poll them again: counts jobs posted since baseline
./cya resolve --report | tee ../reports/phase5-resolve.log     # report only
```
- **Input:** `seed/enterprise-candidates.yml`, with careers URLs only.
- **Output:** `seed/enterprise.yml`, loaded at startup with no network calls.
- **Report sections:** companies by platform, jobs per company (tier, steady and full-sync requests),
  learned IT scopes, unresolved companies (Phase 6), and per-host and per-platform load.

### Enterprise discovery (Common Crawl)
```bash
./cya discover-enterprise --limit=200      # test run: crawl, validate up to 200 boards, queue, pace first syncs, report
./cya discover-enterprise                  # full run (resumable; re-running skips index pages and boards already done)
./cya discover-enterprise --only=WORKDAY   # one platform (WORKDAY, ORACLE, ICIMS, SMARTRECRUITERS, JOBVITE, WORKABLE, BAMBOOHR, SUCCESSFACTORS)
./cya discover-enterprise --skip-crawl     # validate/register/sync what is already found
./cya discover-enterprise --no-sync        # queue valid boards; the running server admits them
./cya discover-enterprise --sync-minutes=240  # how long the command paces first syncs before handing over (default 120)
./cya discover-enterprise --report         # print the report only
./cya discover-enterprise --rename-preview # clean all stored company names again with today's rules (no network): list changes
./cya discover-enterprise --rename         # ... and apply them (renamed companies' jobs are re-indexed by a running server)
```
- **What is searched** (`cya.discovery.enterprise`): `*.myworkdayjobs.com` / `*.myworkdaysite.com`
  (tenant, wdN, site), Oracle Candidate Experience URLs on `*.oraclecloud.com` (host + siteNumber; if the domain
  is too big for the index, the regional suffixes `fa.*` listed in the config are searched instead, and the
  report lists them), `careers-*.icims.com`, `jobs.smartrecruiters.com/{company}`, `jobs.jobvite.com/{company}`,
  `apply.workable.com/{account}`, `*.bamboohr.com/careers` and SuccessFactors career sites.
- **SuccessFactors classic links** (`career?company=X`) get one fingerprinter fetch to find the RMK site.
  Sites without RMK are `UNSUPPORTED`: counted in the report, never polled.
- **Validation:** one light fetch per board (robots.txt respected) that also reads its US share. Boards with
  0 US jobs are `NO_US` and not registered. Where the probe can't tell the US share (Oracle without a country
  facet, iCIMS), the first sync decides: a discovered source whose first sync finds no US job is `DISABLED`
  and its board `NO_US`. All validations together are paced under 80% of every host and platform. Outcomes: `VALID`, `NO_US`, `EMPTY`, `NOT_FOUND`, `BLOCKED_ROBOTS`,
  `UNSUPPORTED`, `ERROR`.
- **Company names:** Workday uses the words the `hiringOrganization` of 3 jobs share (codes and legal suffixes
  stripped: "AllianceBernstein Investments Taiwan" + "AllianceBernstein L.P." -> "AllianceBernstein"; a plant
  named by one job is not the company), then the site name; SmartRecruiters and Workable use the platform's company name; others the careers page title
  (`og:site_name` or `<title>`, with "Careers", "Jobs", "External", "Powered by ..." removed). Only legal forms
  are removed from names (Inc, LLC, Ltd, Corp, LP, GmbH, SE, KG, N.A., Pty Ltd, "Co. Ltd", "& Co. KG"), never
  "Company" or "of America" ("The Weather Company", "Bank of America"). The tenant ID is
  the fallback. `companies.name_source` records which one was used.
- **Index outages:** each index page is retried with backoff. After 3 pages in a row fail, the crawl stops with
  `COMMON CRAWL INDEX UNAVAILABLE` (exit code 3 if nothing is left to validate) instead of looping. Re-run later.

**Pacing first syncs.** Valid boards are registered as `QUEUED` (never polled). `BaselineAdmission` (every
minute in a running server, and inside the command) moves them to `ACTIVE`, most US jobs first, per rate-limit
group (a platform with an aggregate limit, e.g. all Workday tenants, else one host):
- Each full sync is paced at 80% of its host's limit, so a group fits
  `slots = (80% x group limit - regular polls) / pace` full syncs at once. One slot is kept for daily full syncs.
- At most `cya.discovery.admission.max-per-hour` (60) first syncs start per group per hour (BambooHR: 180, set in
  `max-per-hour-by-group`: one company per subdomain, about 1% platform load), and their estimated
  requests must fit the hour's spare budget (the first one always does).
- Nothing is admitted while regular polls already use the group's 80%.
- Small Workday tenants (200 jobs or fewer) are read in full, without job-family reads or an IT scope.
- In `run`, admission runs every `cya.discovery.admission.interval` (1m). A group with one slot admits at most one
  first sync per run, so to reach a cap above 60/h shorten it (e.g. `CYA_DISCOVERY_ADMISSION_INTERVAL=20s` for 180/h).

**Discovery inside `./cya run`.** `run` holds the network lock, so `discover-enterprise` can't start beside it.
Instead `run` crawls, validates and registers by itself, on a schedule and on demand. The schedule
(`cya.discovery.background.cron`) runs daily at 03:00 while enterprise index pages are left to read (unread, or
failed with attempts left; the index often returns 504 and a run stops after a few pages). Once none are left, it
runs only on `cya.discovery.background.weekly-day` (Sunday) to pick up new crawls, and goes back to daily if those
add pages. Each switch is logged ("background discovery schedule: switching to weekly ..."), and so is the mode at
startup. The same run also reads the Phase 1b pages (Greenhouse, Lever and Ashby boards, for the domains in
`cya.discovery.domains`) that are unread or failed with attempts left, and they count toward the schedule. A crawl
stops after 3 index failures in a row and tries again next run. New boards are validated within the same 10% share
as enterprise sites (see below) and registered as `QUEUED`, so admission paces their first syncs.
On demand:
```bash
curl -s -XPOST localhost:8081/api/admin/discovery/crawl   # 202 started; 409 if one runs or the process doesn't poll
curl -s localhost:8081/api/admin/discovery                # state, crawl/validate/register counts, groups
```
It reads the index pages not read yet (and new crawls), validates the new boards, and registers the valid ones as
`QUEUED`; admission then starts their first syncs as usual. Validation shares the run's rate limiter and reserves
`cya.discovery.background.share` (10%) of each group whose boards it validates: the reservation counts as steady
load, so polling, full syncs, first syncs and validation stay under 80% together. A group without 10% to spare
is skipped and its boards stay `PENDING` until the next run. The crawl only queries index.commoncrawl.org, which
polling never uses. The API-only server refuses the trigger (409): it holds no lock.

### Paging and per-job details
| Platform | List | Newest-first forced? | Regular poll |
|---|---|---|---|
| Workday | POST `/wday/cxs/{tenant}/{site}/jobs`, 20 per page, US country facet. A search returns at most 2,000 jobs, so a search at that cap is split by the facet that costs the fewest searches (see below) | no (no sort parameter) | all list pages of the **IT job families** only |
| Oracle | `recruitingCEJobRequisitions`, 200 per page, US location facet. At most 10,000 per search (offset + limit ≤ 10,000): a full sync over the cap is split by posting date (last 30 days / older) | yes, `sortBy=POSTING_DATES_DESC` | stops at a page of known jobs older than the last poll; full list every 24 h |
| iCIMS | `/jobs/search?pr=N&in_iframe=1`, 50 per page | no | all list pages |
| SmartRecruiters | `/v1/companies/{id}/postings?country=us`, 100 per page | no | all list pages |
| SuccessFactors (RMK) | `/sitemap.xml`, complete | n/a | one request |
| Jobvite, Workable, BambooHR | one complete list | n/a | one request |

The description comes from one detail request per job. Detail requests are prioritised like this:
- New jobs posted after the baseline always get their detail, and so do jobs whose list fields changed.
- The baseline backlog is capped at `cya.polling.details.backlog-per-poll` (200) per poll. Jobs whose
  title is clearly not IT never get a detail.
- Jobs already stored are not re-fetched. The pipeline keeps their description, compares a hash of the
  list fields, and leaves unchanged rows alone.

### Poll kinds and IT-scoped polls
Every poll is recorded in `poll_runs.poll_kind`:

| Kind | When | Reads | Closes jobs? |
|---|---|---|---|
| `BASELINE` | first poll of a source | everything | — |
| `FULL` | every 24 h for HOT/WARM, 7 days for COLD (`full-sync-interval`, `full-sync-interval-cold`); Workday/Oracle/iCIMS/SmartRecruiters full syncs wait for a free slot in `FullSyncGate`, else a regular poll runs | everything, one job family at a time | yes |
| `SCOPED` | HOT/WARM/COLD polls of a source with a learned IT scope | only the IT job families | no |
| `REGULAR` | HOT/WARM/COLD polls of other sources | the platform's regular poll (table above) | if the list was complete |

- **Learning the scope (Workday):** a full sync reads the tenant's family facet (`jobFamilyGroup`,
  `Job_Family_Group`, `jobFamily`, job category or job classification) one value at a time and tags each job
  with its family. `ItScopeLearner` then marks a family IT if its name says so (Technology, Engineering, Data,
  Cyber, Digital, Product, ...), or if the classifier found IT jobs in it (at least 2 and at least 15%, or any in
  a family whose name says nothing, unless it is big and almost all non-IT: more than 200 jobs and more than
  50 per IT job, like CVS "Internships and Devlpmt Pgms" with 5 IT jobs among 2,833; those IT jobs arrive with
  the daily full sync). The scope goes to `company_sources.it_scope` with its recall: the share of
  the source's IT jobs that the scoped families hold. Families whose name maps to neither are logged as
  `it-scope unmapped families`. It is re-learned on every full sync.
- **Closures** are only detected on full syncs, because a scoped poll doesn't list jobs outside its families.
  A job is closed after 3 polls without it, so closures show up within about 3 days.
- **No usable family facet** (Home Depot, non-Workday sources): there is no scope, and cost-aware tiering
  (below) keeps the source within its limits.
- **Oracle is not scoped:** its categories facet lists only the largest categories (JPMC: 40 categories
  covering 5,193 of 6,531 jobs), so a scope would silently miss jobs. Its newest-first early stop already
  costs 1–2 pages per poll.
- **Capped slices:** a Workday family slice still at 2,000 is split by the facet that costs the fewest searches:
  every value under the cap, fewest values, never a facet where one value holds 90% or more, and never a facet
  whose values don't add up to the slice (a capped search can list only some of them: Target "Stores" showed
  55 of 2,117 locations, about 600 of its 13,770 jobs). A facet with more
  than 500 values (CVS: 4,872 locations) is used only for families that are IT by name or by the learned scope.
  Other capped families are read to the cap (logged `capped non-IT family read to the cap`).

### Cost-aware tiering
`PollCost` measures what each source costs:
- **Steady:** the median requests of its SCOPED/REGULAR polls over 7 days, or an estimate before it has any.
- **Full:** the median of its FULL polls, spread over 24 h.

`TierManager` first picks a tier from activity (open IT jobs, new IT jobs per week). It then demotes the most
expensive sources one tier at a time until every host and every platform needs at most 80% of its limit.

### Rate limits
Every tenant host has its own limit, and the tenants of one platform also share an aggregate limit:
```yaml
cya.polling.rate-limit:
  hosts:     { "[.myworkdayjobs.com]": { per-second: 1.0, burst: 2 }, ... }   # each tenant host
  platforms: { "[.myworkdayjobs.com]": { per-second: 5.0, burst: 5 }, ... }   # all tenants together
```
`GET /api/admin/stats` returns `projectedLoad`, `projectedPlatformLoad`, `measuredLoad` and
`measuredPlatformLoad`. The projections use the steady and full-sync costs above (baseline polls are excluded). Measured averages
are hidden until there are at least 10 requests.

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
| `GET /api/admin/discovery` | The current or last in-process discovery run: state, crawl / validate / register counts, groups validated and deferred |
| `POST /api/admin/discovery/crawl` | Starts crawl + validate + register inside `./cya run` (202); 409 if one is running or the process doesn't poll |
| `GET /api/admin/stats` | Jobs, sources by tier and status, new IT jobs (1h/24h/7d), polls in the last hour, index state, projected per-host load |
| `GET /api/push/vapid-public-key` | Push config: `enabled`, `publicKey` (for `pushManager.subscribe`), `reason` when disabled, `subscriptions` |
| `POST /api/push/subscribe` | Body: the browser's `PushSubscription.toJSON()` (`endpoint`, `keys.p256dh`, `keys.auth`). Only https endpoints of known push services (Google, Mozilla, Apple, Microsoft) |
| `POST /api/push/unsubscribe` | Body `{"endpoint": ...}` |
| `POST /api/push/test` | Sends "Cya notifications are on" to every subscribed browser: `{sent, failed, removed}`; 409 with no subscriptions, 503 without VAPID keys |
| `POST /api/dev/emit-test-job` | Only with `CYA_DEV_ENABLED=true`: sends a fake `new-job` event, to test the live feed |
| `POST /api/dev/replay-job/{id}` | Only with `CYA_DEV_ENABLED=true`: publishes a real job's `new-job` event again, so alerts run for it (a job alerts a search only once) |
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

## Alerts (browser push)
A saved search with alerts on notifies every subscribed browser when polling finds a new job that matches it.

**Set up once**
```bash
./cya vapid-keys        # prints VAPID_PUBLIC_KEY, VAPID_PRIVATE_KEY and VAPID_SUBJECT: add the lines to .env
./cya run               # restart so it reads them
```
Then, in the web app, open the bell in the header and choose **Enable notifications** (the browser asks for
permission) and **Send test notification**. Each browser subscribes on its own. Push works on `localhost` and over
https.
- **Brave:** turn on "Use Google services for push messaging" in `brave://settings/privacy`, or subscribing fails.
- **macOS:** the browser itself must be allowed to notify (System Settings → Notifications).
- Changing the VAPID keys invalidates every subscription: enable notifications again in each browser.

**Saving a search.** **Save search** (above the job list) stores the search text and filters under a name, with
alerts on by default. The bell lists saved searches: click one to open it, toggle its alerts, or delete it.

**What alerts on.** Only jobs a poll finds new: open, IT, and not part of a board's first (baseline) sync. Matching
runs in Meilisearch with the same filters as `GET /api/jobs` (search text, facets, salary, location confidence),
restricted to the new jobs (`id` is a filterable attribute). A saved search's `since`, `fresh`, `sort`, paging and
status describe the view only, so alerts ignore them. Each (saved search, job) pair alerts once, recorded in
`alert_deliveries`; a job that matches two of a user's searches sends one notification.

**Notifications.** Title: the job title. Body: company · location · level · salary. A click opens the job in Cya
(`cya.alerts.app-url` + `/?job=<id>`), reusing an open Cya tab. The first 5 matches in a minute go out at once;
if more arrive in that minute they're held and sent as one grouped notification when it ends ("3 more new jobs:
Backend"), which opens the search. Subscriptions the push service reports gone (404/410) are deleted. Other errors
are counted on the subscription and it's kept.

**Settings** (`cya.alerts` in `application.yml`): `app-url`, `group-threshold` (5), `group-window` (1m),
`batch-delay` (2s, how long new-job events are gathered before matching), `ttl` (24h, how long a push service keeps
a message for an offline browser), `push-hosts` (allowed push service hosts).

**Channels.** Push is one `AlertChannel`. Another channel (e.g. email) is a new `@Component` implementing it, and
the dispatcher sends through every enabled channel. Saved searches and subscriptions carry a `user_id` (one user,
id 1, for now).

**Try it**
```bash
CYA_DEV_ENABLED=true ./cya run
curl -s -XPOST localhost:8081/api/dev/replay-job/<job id>   # alerts every saved search it matches, once
```

## Check it works
```bash
curl localhost:8081/api/health
# {"status":"OK","db":"UP","search":"UP","virtualThreads":true,...}
```
`/api/health` returns **503** with `"status":"DEGRADED"` if Postgres or Meilisearch is down.

## One network-heavy command at a time
`run`, `poll-once`, `discover`, `discover-enterprise` (including `--rename` and `--rename-workday`) and
`resolve`, and a plain `./cya` with `CYA_POLLING_ENABLED=true`, take a Postgres advisory lock at startup and
hold it until they exit. Each process has its own rate limiters and 80% pacers, so two at once could together go
over a host's limit. A second one stops before it sends anything, with exit code 4 and the holder's name:
```
Cannot start 'poll-once': another network-heavy Cya command is running: cya discover-enterprise pid=4242
started=2026-12-04 03:12, connected since 2026-12-04 03:12 from local. ...
```
Not locked: the API-only server (`./cya`), `classify`, `reindex`, and read-only runs (`--report`,
`--rename-preview`, `discover --retier`). The lock lives on a database session, so a crashed command never
leaves it behind. To see the holder: `SELECT application_name FROM pg_stat_activity WHERE application_name LIKE 'cya %';`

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
| Browser push keys | `cd backend && ./cya vapid-keys` (prints lines for `.env`) |

## Configuration (.env)
| Variable | Purpose |
|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_HOST`, `POSTGRES_PORT` | Database |
| `MEILI_MASTER_KEY` (16+ bytes), `MEILI_URL`, `MEILI_PORT` | Meilisearch |
| `SERVER_PORT` | Backend HTTP port (default 8081) |
| `CYA_CONTACT_EMAIL` | Contact address sent in the crawler User-Agent |
| `CYA_POLLING_ENABLED` | Continuous polling for a plain `./cya` start (default `false`) |
| `CYA_CLASSIFIER_RULES_PATH`, `CYA_CLASSIFIER_TAGS_PATH` | Optional edited copies of the classifier rule files |
| `CYA_DEV_ENABLED` | Dev endpoints (`POST /api/dev/emit-test-job`, `POST /api/dev/replay-job/{id}`); default `false` |
| `VAPID_PUBLIC_KEY`, `VAPID_PRIVATE_KEY`, `VAPID_SUBJECT` | Browser push keys from `./cya vapid-keys`; the subject is a `mailto:` or `https:` contact for push services |
| `CYA_ALERTS_APP_URL` | Where notification clicks go (`cya.alerts.app-url`, default `http://localhost:5173`); set it to the deployed URL |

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
| `cya.polling.lease` | 2h | A claimed source isn't claimed again for this long. It must be longer than the longest full sync (a big Workday tenant takes up to ~80 min) |
| `cya.polling.details.full-sync-interval` | 24h | How often a HOT/WARM source reads its complete list (FULL poll) |
| `cya.polling.details.full-sync-interval-cold` | 7d | Same for COLD sources |
| `cya.polling.tiering.frequency-min-age` | 7d | A source must be this old before its posting frequency counts |
| `cya.discovery.crawls` | 4 | Recent Common Crawl indexes to read |
| `cya.discovery.request-timeout` | 90s | CDX requests are slow |
| `cya.discovery.max-page-attempts` / `max-token-attempts` | 5 / 3 | Retries before giving up on an index page or a board |
| `cya.discovery.validation-concurrency` | 6 | Concurrent validations per ATS (the host rate limit still applies) |
| `cya.discovery.admission.max-utilization` | 0.8 | Share of a host/platform limit that regular polls plus full syncs may use |
| `cya.discovery.admission.max-per-hour` | 60 | First syncs started per rate-limit group per hour |
| `cya.discovery.background.enabled` | `true` | In-process discovery in `./cya run` |
| `cya.discovery.background.cron` | `0 0 3 * * *` | When the schedule checks (local time): runs daily while index pages are left |
| `cya.discovery.background.weekly-day` | `SUNDAY` | The only day it runs once no index pages are left |
| `cya.discovery.background.share` | `0.1` | Share of each rate-limit group reserved while validating its boards |
| `cya.discovery.admission.max-per-hour-by-group` | `[.bamboohr.com]: 180` | Per-group override of the cap above (key = the group in the admission log). Only a cap: the 80% checks and the hourly request budget still apply |
| `cya.discovery.admission.interval` | 1m | How often queued sources are considered |

Re-tiering runs once right after a source's first sync, and daily at 04:15 (`cya.polling.retier-cron`).
The thresholds are sized so the steady-state polling load stays under 80% of every host's rate limit, and
cost-aware tiering enforces the 80% limit for every host and platform.
That is the average; the moment-to-moment cap is a pacer: every request of every poll in the process (regular,
scoped, full and first syncs) goes through one pacer that spaces requests to at most 80% of each host's and each
platform's limit, less any share reserved for board validation. A full sync is additionally paced at its group's
share (`FullSyncGate.share`, never above 80%). Without it a many-request regular poll (a Workday scoped poll, an
iCIMS list plus details) ran at 100% of its host's token bucket while it lasted.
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
