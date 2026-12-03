-- Core schema (CLAUDE.md §4). Enums are TEXT + CHECK so adding a value is a one-line migration.

CREATE TABLE companies (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT        NOT NULL,
    domain      TEXT        NOT NULL UNIQUE,
    careers_url TEXT,
    hq_state    TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE company_sources (
    id                 BIGSERIAL PRIMARY KEY,
    company_id         BIGINT      NOT NULL REFERENCES companies (id) ON DELETE CASCADE,
    -- Stable human-readable identity, e.g. 'greenhouse:stripe'. Used by the seed loader and CLI filters.
    source_key         TEXT        NOT NULL UNIQUE,
    source_type        TEXT        NOT NULL,
    config             JSONB       NOT NULL DEFAULT '{}'::jsonb,
    poll_tier          TEXT        NOT NULL DEFAULT 'WARM' CHECK (poll_tier IN ('HOT', 'WARM', 'COLD')),
    next_poll_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    etag               TEXT,
    last_modified      TEXT,
    last_hash          TEXT,
    last_success_at    TIMESTAMPTZ,
    last_job_count     INT,
    consecutive_errors INT         NOT NULL DEFAULT 0,
    last_error         TEXT,
    status             TEXT        NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'DEGRADED', 'BROKEN', 'DISABLED')),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The scheduler's hot query: due, pollable sources ordered by due time.
CREATE INDEX company_sources_due_idx ON company_sources (next_poll_at)
    WHERE status IN ('ACTIVE', 'DEGRADED');

CREATE TABLE jobs (
    id               BIGSERIAL PRIMARY KEY,
    company_id       BIGINT      NOT NULL REFERENCES companies (id) ON DELETE CASCADE,
    source_id        BIGINT      NOT NULL REFERENCES company_sources (id) ON DELETE CASCADE,
    external_id      TEXT        NOT NULL,
    url              TEXT        NOT NULL,
    url_hash         TEXT        NOT NULL,
    title            TEXT        NOT NULL,
    description_text TEXT,
    location_raw     TEXT,
    city             TEXT,
    state            TEXT,
    country          TEXT,
    work_mode        TEXT        NOT NULL DEFAULT 'UNKNOWN'
        CHECK (work_mode IN ('REMOTE', 'HYBRID', 'ONSITE', 'UNKNOWN')),
    category         TEXT,
    subcategory      TEXT,
    level            TEXT,
    tech_tags        TEXT[]      NOT NULL DEFAULT '{}',
    salary_min       NUMERIC(12, 2),
    salary_max       NUMERIC(12, 2),
    salary_currency  TEXT,
    posted_at        TIMESTAMPTZ,
    first_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    closed_at        TIMESTAMPTZ,
    -- Consecutive complete polls in which this job was absent; closed at 3.
    missing_polls    INT         NOT NULL DEFAULT 0,
    -- TRUE for jobs found on a source's first sync: they existed before we watched, so they are not "new".
    baseline         BOOLEAN     NOT NULL DEFAULT FALSE,
    content_hash     TEXT        NOT NULL,
    UNIQUE (source_id, external_id)
);

CREATE INDEX jobs_first_seen_idx ON jobs (first_seen_at DESC);
CREATE INDEX jobs_company_idx ON jobs (company_id);
CREATE INDEX jobs_url_hash_idx ON jobs (url_hash);
CREATE INDEX jobs_open_by_source_idx ON jobs (source_id) WHERE closed_at IS NULL;

CREATE TABLE poll_runs (
    id          BIGSERIAL PRIMARY KEY,
    source_id   BIGINT      NOT NULL REFERENCES company_sources (id) ON DELETE CASCADE,
    started_at  TIMESTAMPTZ NOT NULL,
    duration_ms INT         NOT NULL,
    outcome     TEXT        NOT NULL CHECK (outcome IN ('SUCCESS', 'NOT_MODIFIED', 'FAILURE')),
    http_status INT,
    jobs_seen   INT,
    new_jobs    INT         NOT NULL DEFAULT 0,
    closed_jobs INT         NOT NULL DEFAULT 0,
    error       TEXT
);

CREATE INDEX poll_runs_source_idx ON poll_runs (source_id, started_at DESC);
CREATE INDEX poll_runs_started_idx ON poll_runs (started_at DESC);

CREATE TABLE saved_searches (
    id             BIGSERIAL PRIMARY KEY,
    name           TEXT        NOT NULL,
    query          TEXT,
    filters        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    alerts_enabled BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE job_user_status (
    job_id     BIGINT PRIMARY KEY REFERENCES jobs (id) ON DELETE CASCADE,
    status     TEXT        NOT NULL CHECK (status IN ('SAVED', 'APPLIED', 'HIDDEN')),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE push_subscriptions (
    id         BIGSERIAL PRIMARY KEY,
    endpoint   TEXT        NOT NULL UNIQUE,
    p256dh     TEXT        NOT NULL,
    auth       TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
