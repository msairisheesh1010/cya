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
./mvnw spring-boot:run            # reads ../.env automatically
# Different port: SERVER_PORT=8081 ./mvnw spring-boot:run

# 3. Web (Vite + React + TS + Tailwind + shadcn/ui) — http://localhost:5173
cd web
npm install
npm run dev                       # proxies /api to http://localhost:8080
# Backend on another port: VITE_API_TARGET=http://localhost:8081 npm run dev
```

If your shell's default JDK isn't 21, point the wrapper at one:
`JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw spring-boot:run`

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
| Backend jar | `cd backend && ./mvnw package` → `target/cya-backend-*.jar` |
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
