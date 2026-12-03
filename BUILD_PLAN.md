# Cya — Build Plan (from scratch)

Paste each phase prompt into Claude Code (VS Code) in order. Finish the **Verify** checklist
before moving to the next phase. CLAUDE.md holds the full spec; prompts refer to it.

---

## Step 0 — Install prerequisites (Mac)
| Tool | Check | Notes |
|---|---|---|
| JDK 21+ | `java -version` | e.g., Temurin 21 |
| Maven | `mvn -v` | or use the Maven wrapper Claude Code generates |
| Node.js 20+ | `node -v` | for the React frontend |
| Docker Desktop | `docker compose version` | runs Postgres + Meilisearch |
| Git | `git --version` | |
| VS Code + Claude Code extension | | |

## Step 1 — Create the project
```bash
mkdir ~/Cya && cd ~/Cya
git init
# copy CLAUDE.md and BUILD_PLAN.md into this folder
code .
```
Open Claude Code in VS Code and start with Phase 0.

## Telegram setup (needed in Phase 4)
1. In Telegram, message **BotFather** → `/newbot` → copy the **bot token**.
2. Send any message to your new bot.
3. Open `https://api.telegram.org/bot<TOKEN>/getUpdates` → copy `chat.id`.
4. Put both in `.env`.

---

## Phase 0 — Scaffold
> Read CLAUDE.md and BUILD_PLAN.md. Do Phase 0: scaffold the repo exactly per the layout in
> CLAUDE.md section 3. Create: Spring Boot 3 / Java 21 Maven project in `backend/` with virtual
> threads enabled, Flyway, Postgres driver, Meilisearch Java client, Playwright for Java;
> `docker-compose.yml` with postgres:16 and meilisearch (with volumes and a master key from .env);
> `.env.example`; `.gitignore` (incl. .env, node_modules, target); empty Vite + React + TS +
> Tailwind + shadcn/ui app in `web/`; README.md with run commands. Add a `/api/health` endpoint.
> Show the plan first, then build, then run `docker compose up -d`, start the backend, and confirm health works.

**Verify:** `docker compose ps` shows postgres + meilisearch healthy; `curl localhost:8080/api/health` returns OK; `npm run dev` in web/ shows a page.

---

## Phase 1 — Core pipeline + first 3 adapters
> Do Phase 1 per CLAUDE.md sections 4, 5, 7, 8:
> 1. Flyway V1 migration with all tables in section 4.
> 2. Adapter contract (section 5) + Greenhouse, Lever, Ashby adapters with fixture-based tests.
> 3. Polling engine: scheduler, virtual-thread workers, per-host token-bucket rate limiter,
>    tiers with jitter, conditional requests, backoff, poll_runs logging.
> 4. Pipeline: normalize, dedupe, closed-job detection, US location parser (with tests).
> 5. Seed `seed/companies.yml` with ~30 real US tech companies spread across Greenhouse, Lever
>    and Ashby — verify each board token returns jobs before adding it.
> 6. CLI/dev commands: `poll-once`, `poll-once --dry-run`, `run` (continuous).
> Show the plan first.

**Verify:** dry run shows jobs from all 3 platforms; second `poll-once` reports **0 new** (dedupe works); `poll_runs` has rows; no 429 errors.

---

## Phase 2 — IT classifier, search, API
> Do Phase 2 per CLAUDE.md sections 9, 10, 11:
> 1. ItClassifier with rules in YAML (title first, description fallback), level detection,
>    work-mode detection, TechTagger, SalaryParser. 100+ real-title unit tests; non-IT jobs marked and hidden from search (kept in Postgres).
> 2. Meilisearch indexer with the settings in section 10; reindex command.
> 3. REST API: jobs search with facets, job detail, job status, saved searches, admin sources/stats.
> 4. In-process NewJobEvent bus and the SSE `/api/stream` endpoint with heartbeat.
> Show the plan first.

**Verify:** `curl "localhost:8081/api/jobs?q=java&category=Software%20Engineering&since=24h"` returns results + facet counts; classifier tests pass; `curl -N localhost:8081/api/stream` receives a `new-job` event when a new job is detected.

---

## Phase 3 — The website
> Do Phase 3 per CLAUDE.md section 13. Build the React UI in `web/` with TanStack Query:
> three-panel layout, instant search, facet filters synced to URL, job cards, slide-in detail panel
> with Apply link, Saved/Applied/Hidden, live SSE feed with "↑ N new jobs" banner and NEW badges,
> relative "Detected X min ago" times, dark mode, responsive, keyboard shortcuts, skeletons and
> empty states. Make it look like a polished modern product (clean typography, subtle borders,
> good spacing, company favicons). Configure the Vite dev proxy to the backend.
> Show the plan and a short design description first.

**Verify:** search updates as you type; filters change counts; a newly detected job appears via the banner without a refresh; works on a phone-width screen.

---

## Phase 4 — Notifications
> Do Phase 4 per CLAUDE.md section 12: AlertMatcher for saved searches, Web Push with VAPID keys
> (key generation command + service worker in web/), Telegram notifier, grouping when >10 matches
> per minute, optional daily digest email. Add UI to create saved searches from the current
> filters and toggle alerts, plus the browser push-permission prompt.

**Verify:** create a saved search ("Java, Entry–Mid, Remote or NJ"); force a test job event → browser notification + Telegram message arrive.

---

## Phase 5 — Enterprise hiring platforms (company career sites)
> Do Phase 5 per CLAUDE.md section 6 step 1:
> 1. PlatformFingerprinter: given any careers URL, follow redirects and inspect HTML, script
>    srcs, iframes and network calls to detect Workday, iCIMS, SuccessFactors, Oracle/Taleo,
>    SmartRecruiters, Jobvite, Workable, BambooHR, Phenom, Eightfold, Avature, UKG, ADP,
>    Dayforce, Paylocity, plus Greenhouse/Lever/Ashby. Return source type + identifiers.
> 2. Adapters in this order with fixture tests: Workday, iCIMS, SuccessFactors, Oracle,
>    SmartRecruiters, Jobvite, Workable, BambooHR.
> 3. `POST /api/admin/companies` + admin UI form: paste a careers URL → auto-resolve → start polling.
> 4. Seed ~50 large US employers (banks, healthcare, retail, consulting) and verify each resolves.

**Verify:** pasting a Workday-based company's careers URL in the admin page auto-detects WORKDAY and jobs appear on the site.

---

## Phase 6 — Fully custom career sites
> Do Phase 6 per CLAUDE.md section 6 steps 2–5:
> 1. LEARNED_ENDPOINT: Playwright loads the careers search page once, captures XHR/fetch JSON
>    responses, detects the job-list response, stores request + pagination + field mapping,
>    then polls with HttpClient only.
> 2. JSONLD adapter (schema.org JobPosting) and SITEMAP adapter (lastmod-based diff).
> 3. PAGE_DIFF fallback (headless link extraction + diff).
> 4. Resolver tries the steps in order and records which method won.
> 5. Hand-written custom adapters for Amazon, Microsoft, Google, Apple, Meta (one at a time,
>    fixture tests for each).
> 6. SourceHealthMonitor: mark DEGRADED/BROKEN on sudden drop to 0 jobs or repeated errors,
>    auto re-learn, show status in admin page.

**Verify:** add 5 custom career sites; each resolves to a method, returns jobs, and health shows ACTIVE.

---

## Phase 7 — Nationwide discovery + adaptive scale
> Do Phase 7:
> 1. CommonCrawlDiscovery: query the Common Crawl CDX index for URL patterns of every supported
>    ATS (boards.greenhouse.io, job-boards.greenhouse.io, jobs.lever.co, jobs.ashbyhq.com,
>    *.myworkdayjobs.com, *.icims.com, etc.), extract identifiers, validate each returns jobs,
>    insert as COLD. Make it resumable and idempotent; run weekly.
> 2. Large-employer list import (CSV of company name + website) → find careers page → resolve.
> 3. TierManager: daily re-tiering by posting rate; metrics on requests/sec per host.
> 4. Load test the poller with 20k+ sources against a mock server; tune rate limits.

**Verify:** registry has thousands of companies; per-host request rate stays within limits; HOT companies are polled every ~5 min.

---

## Phase 8 — Deploy (always-on)
> Do Phase 8: production docker-compose with backend + built web served by Caddy (automatic HTTPS),
> HTTP basic auth, Postgres backups, log rotation, and a deployment guide for a small VPS
> (or Oracle Cloud free tier). Add uptime check endpoint.

**Verify:** site reachable over HTTPS from your phone, notifications arrive while your laptop is off.

---

## Tips
- Keep each Claude Code session focused on one phase; start a new session per phase.
- Commit after every verified step (`git commit`), so you can roll back.
- If something breaks, paste the error and ask Claude Code to fix it with a test that reproduces it.
- Resume line once done: *"Built a real-time job intelligence platform that monitors thousands of
  US company career sites across 15+ hiring platforms, detecting and classifying new IT postings
  within minutes (Java 21, Spring Boot, virtual threads, PostgreSQL, Meilisearch, SSE, React)."*
