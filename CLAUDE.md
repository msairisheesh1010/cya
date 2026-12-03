# Cya — Real-time US IT job tracker (direct from company career sites)

## 1. What this project is
A personal web app that detects **newly posted IT jobs** directly from **company career
sites across the US** and shows them in a live, searchable website within minutes of posting,
with instant notifications for saved searches.

### Goals
- Source jobs ONLY from company career sites / their hiring platforms (ATS).
  NEVER scrape LinkedIn, Indeed, Glassdoor, ZipRecruiter, or other aggregators/social media.
- Cover companies on hiring platforms (Greenhouse, Lever, Ashby, Workday, iCIMS,
  SuccessFactors, Oracle, etc.) AND companies with their own custom career sites.
- Detect new jobs within ~5 min (hot companies) to ~30 min (others).
- All IT roles (not just SDE), US only, classified so the user can filter.
- Polished, fast, dynamic UI: live feed, instant search, rich filters.
- Notifications (browser push + Telegram) for saved searches.

### Honest constraint
Companies don't push events to us. Everything is polling. "Immediate" = within the
company's polling interval. Show `firstSeenAt` ("Detected 3 min ago") separately from the
company's own `postedAt` (which can be stale or reposted).

---

## 2. Tech stack
| Layer | Choice |
|---|---|
| Backend | Java 21, Spring Boot 3.x, Maven, virtual threads enabled |
| HTTP client | `java.net.http.HttpClient` (HTTP/2) |
| Headless browser | Playwright for Java (only for discovery/learning + last-resort fallback) |
| Database | PostgreSQL 16 (source of truth), Flyway migrations |
| Search | Meilisearch (instant search, typo tolerance, facets) |
| Live updates | Server-Sent Events (Spring `SseEmitter`) |
| Notifications | Web Push (VAPID) + Telegram Bot API + daily digest email (optional) |
| Frontend | React + Vite + TypeScript + Tailwind + shadcn/ui + TanStack Query |
| Infra | Docker Compose (postgres, meilisearch, backend, web) |
| Tests | JUnit 5, AssertJ, Testcontainers, recorded fixtures (no live network in unit tests) |

`spring.threads.virtual.enabled=true`

---

## 3. Repository layout
```
Cya/
├── CLAUDE.md
├── BUILD_PLAN.md
├── docker-compose.yml
├── .env.example
├── backend/
│   ├── pom.xml
│   └── src/main/java/com/cya/
│       ├── CyaApplication.java
│       ├── config/          # properties, http client, executors, meili client
│       ├── registry/        # Company, CompanySource entities + repositories
│       ├── discovery/       # CommonCrawlDiscovery, CareersUrlResolver, PlatformFingerprinter
│       ├── adapters/        # JobSourceAdapter interface + one package per source type
│       │   ├── greenhouse/ lever/ ashby/ workday/ icims/ successfactors/
│       │   ├── oracle/ smartrecruiters/ jobvite/ workable/ bamboohr/ ...
│       │   ├── learned/     # learned JSON endpoint (captured via Playwright)
│       │   ├── jsonld/      # schema.org JobPosting extraction
│       │   ├── sitemap/     # job sitemaps with lastmod
│       │   ├── pagediff/    # last-resort headless link diff
│       │   └── custom/      # amazon/ microsoft/ google/ apple/ meta/ ...
│       ├── polling/         # Scheduler, PollWorker, HostRateLimiter, TierManager
│       ├── pipeline/        # Normalizer, Deduper, ItClassifier, LocationParser, SalaryParser, TechTagger
│       ├── search/          # MeiliIndexer, SearchService
│       ├── events/          # NewJobEvent, in-process event bus
│       ├── api/             # REST controllers + SSE stream
│       ├── alerts/          # AlertMatcher, WebPushNotifier, TelegramNotifier, DigestJob
│       └── health/          # SourceHealthMonitor, admin stats
│   └── src/main/resources/
│       ├── application.yml
│       ├── db/migration/    # Flyway V1__init.sql, ...
│       └── seed/companies.yml
│   └── src/test/resources/fixtures/<source>/...   # recorded API responses
└── web/
    ├── package.json
    └── src/  (components/, pages/, hooks/, api/, lib/, sw.ts)
```

---

## 4. Data model (PostgreSQL)
- **companies**: id, name, domain, careers_url, hq_state, created_at
- **company_sources**: id, company_id, source_type (GREENHOUSE, LEVER, ASHBY, WORKDAY, ICIMS,
  SUCCESSFACTORS, ORACLE, SMARTRECRUITERS, JOBVITE, WORKABLE, BAMBOOHR, LEARNED_ENDPOINT,
  JSONLD, SITEMAP, PAGE_DIFF, CUSTOM_AMAZON, ...), config JSONB (board token / tenant /
  learned request + field mapping), poll_tier (HOT/WARM/COLD), next_poll_at, etag,
  last_modified, last_hash, last_success_at, last_job_count, consecutive_errors, status
  (ACTIVE/DEGRADED/BROKEN/DISABLED)
- **jobs**: id, company_id, source_id, external_id, url, title, description_text,
  location_raw, city, state, country, work_mode (REMOTE/HYBRID/ONSITE/UNKNOWN),
  category, subcategory, level, tech_tags text[], salary_min, salary_max, salary_currency,
  posted_at, first_seen_at, last_seen_at, closed_at, content_hash
  UNIQUE(source_id, external_id)
- **poll_runs**: source_id, started_at, duration_ms, http_status, jobs_seen, new_jobs, error
- **saved_searches**: id, name, query, filters JSONB, alerts_enabled, created_at
- **job_user_status**: job_id, status (SAVED/APPLIED/HIDDEN), updated_at
- **push_subscriptions**: endpoint, p256dh, auth, created_at

---

## 5. Adapter contract
```java
public interface JobSourceAdapter {
    SourceType type();
    FetchResult fetch(CompanySource source, FetchContext ctx); // must be fast & side-effect free
}
// FetchResult = NotModified | Success(List<RawJob> jobs, String etag, String lastModified) | Failure(reason, retryable)
// RawJob = externalId, title, url, locationRaw, descriptionHtml?, postedAt?, salaryRaw?, extra map
```
Rules:
- Use conditional requests (If-None-Match / If-Modified-Since) when supported.
- Fetch newest-first, first page(s) only during regular polls; full sync only on first poll.
- Every adapter has unit tests using recorded fixtures in `src/test/resources/fixtures`.
- Adding a new adapter must not require changes to polling/pipeline code.

---

## 6. Source resolution order (per company careers URL)
1. **Known ATS fingerprint** (redirects, HTML, script src, iframes, network calls) → ATS adapter.
2. **Learned JSON endpoint**: Playwright loads the page ONCE, captures XHR/fetch responses,
   picks the one containing an array of job-like objects (title + location + url/id),
   saves request (method, url, headers, body, pagination) + field mapping → poll directly via HttpClient.
3. **schema.org JobPosting (JSON-LD)** and/or **job sitemap with lastmod**.
4. **PAGE_DIFF**: headless render, extract job links, diff. (Optionally an LLM proposes
   CSS selectors ONCE per site; never call an LLM on every poll.)
5. Top employers get hand-written `custom/` adapters.

---

## 7. Polling engine
- Tiers: HOT = 5 min, WARM = 30 min, COLD = 6 h. TierManager re-tiers daily based on
  new-jobs-per-week (e.g., ≥5/week → HOT, ≥1/week → WARM, else COLD). Add ±20% jitter.
- Scheduler picks sources where `next_poll_at <= now`, runs them on virtual threads.
- **Per-host rate limiter** (token bucket keyed by host; e.g., boards-api.greenhouse.io,
  *.myworkdayjobs.com). Defaults conservative (2–5 req/s per host), configurable.
- Timeouts: connect 5s, request 15s. Exponential backoff on 429/5xx; honor Retry-After.
- Descriptive User-Agent with contact email from config. Respect robots.txt for HTML pages.
- Record every run in `poll_runs`.

## 8. Pipeline (for each fetched job)
1. Normalize → canonical Job.
2. Dedupe by (source_id, external_id); fallback key = hash(canonical URL).
   New → insert with first_seen_at = now. Existing → update last_seen_at (+ content if changed).
   Jobs missing for 3 consecutive successful polls → closed_at = now.
3. US filter (LocationParser: states, cities, "Remote - US", "United States"; drop non-US).
4. ItClassifier → category/subcategory/level/work_mode/employment type/sponsorship; non-IT jobs are
   marked (`is_it = false`) and kept, but never indexed or shown in search.
5. TechTagger + SalaryParser.
6. Save → index in Meilisearch → publish NewJobEvent (SSE + AlertMatcher).

## 9. IT taxonomy
Categories (subcategories in parentheses):
- Software Engineering (Backend, Frontend, Full-Stack, Mobile, Platform, Embedded/Firmware, Game)
- Data (Data Engineering, Data Analyst/BI, Data Science, Analytics Engineering)
- AI/ML (ML Engineer, Applied Scientist, MLOps, AI Research)
- Cloud/DevOps/SRE (DevOps, SRE, Cloud Engineer, Platform/Infra)
- Cybersecurity (SecOps/SOC, AppSec, Cloud Security, GRC, IAM)
- QA/Test (Manual QA, SDET/Automation)
- IT Support & Operations (Help Desk, Desktop Support, IT Ops)
- Systems & Network (SysAdmin, Network Engineer, Linux/Windows Admin)
- Database (DBA, Database Engineer)
- Business/Systems Analysis (Business Analyst, Systems Analyst)
- Enterprise Apps (SAP, Salesforce, Oracle, ServiceNow, Workday, Dynamics)
- Technical Product/Program/Project Management
- UI/UX Design (only tech product design)
- Solutions/Sales Engineering, Technical Writing
Levels: INTERN, ENTRY, MID, SENIOR, STAFF_PLUS, MANAGER (from title keywords + years-of-experience in description).
Classifier is rule-based (ordered regex/keyword rules, title first, description fallback),
with 100+ real-title unit tests. Keep rules in a YAML file so they can be tuned without code changes.

## 10. Search (Meilisearch index `jobs`)
- searchable: title, company, techTags, category, subcategory, city, state, description (truncated)
- filterable: category, subcategory, level, workMode, state, company, firstSeenAt, salaryMin, closed
- sortable: firstSeenAt, postedAt, salaryMax
- Default sort: firstSeenAt desc. Closed jobs hidden by default.

## 11. API
- `GET /api/jobs?q=&category=&level=&workMode=&state=&company=&since=1h|24h|7d&salaryMin=&page=&size=&sort=` → results + facet counts
- `GET /api/jobs/{id}`
- `GET /api/stream` → SSE `new-job` events (JobSummary JSON); heartbeat every 25s
- `GET/POST/PUT/DELETE /api/saved-searches`
- `PUT /api/jobs/{id}/status` (SAVED/APPLIED/HIDDEN)
- `POST /api/push/subscribe`, `GET /api/push/vapid-public-key`
- `GET /api/admin/sources`, `GET /api/admin/stats`, `POST /api/admin/companies` (add a careers URL → auto-resolve)

## 12. Alerts
- AlertMatcher evaluates each NewJobEvent against saved searches with alerts enabled.
- Web Push + Telegram message: title, company, location, level, "Detected X min ago", apply link.
- Batch: if >10 matches in 1 minute, send one grouped notification.
- Optional daily digest email.

## 13. UI requirements (web/)
- Three-panel layout: filter sidebar (with facet counts) | job feed | slide-in detail panel.
- Instant search (debounced ~150ms), filters synced to URL query params.
- Live SSE feed: "↑ N new jobs" banner (no list jumping), NEW badge (<1h), relative "Detected X min ago".
- Job card: title, company + logo (favicon), location, work mode, level, category chip, tech tags, salary.
- Detail panel: full description, metadata, Apply button → company career URL (new tab).
- Saved / Applied / Hidden actions; tabs to view each.
- Saved searches with alert toggle; push-permission prompt; service worker.
- Admin page: sources by type/status, last success, errors, job counts, "add company" form.
- Dark mode, responsive, keyboard shortcuts (`/` search, `j/k` navigate, `s` save, `a` applied, `h` hide),
  skeleton loaders, empty states. Must look polished and modern.
- Single-user app; when deployed publicly, protect with HTTP basic auth or a login.

## 14. Conventions for Claude Code
- Always show a plan before writing code for a phase; build in small steps; run tests after each step.
- Java 21: records for DTOs, sealed interfaces for results, no Lombok.
- Flyway for every schema change. Never edit an applied migration.
- Unit tests never hit the live network; use fixtures. Integration tests use Testcontainers.
- Secrets only in `.env` (gitignored). Keep `.env.example` updated.
- Log with structured key=value fields (source, company, durationMs, newJobs).
- Update README.md with any new command or setting.
- Be polite to sites: rate limits, backoff, caching, robots.txt. Only public job data.
