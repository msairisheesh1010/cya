-- Phase 1b: discover Greenhouse / Lever / Ashby boards from the Common Crawl index.

-- Discovered boards only tell us an ATS token, not the company's website.
ALTER TABLE companies ALTER COLUMN domain DROP NOT NULL;

ALTER TABLE company_sources
    ADD COLUMN origin TEXT NOT NULL DEFAULT 'SEED' CHECK (origin IN ('SEED', 'DISCOVERY', 'MANUAL'));

-- One row per Common Crawl index page to read; makes the crawl step resumable.
CREATE TABLE discovery_pages (
    crawl      TEXT        NOT NULL,                 -- e.g. CC-MAIN-2026-47
    domain     TEXT        NOT NULL,                 -- e.g. jobs.lever.co
    page       INT         NOT NULL,
    status     TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    attempts   INT         NOT NULL DEFAULT 0,
    tokens     INT,                                  -- unique tokens found on the page
    error      TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (crawl, domain, page)
);

-- Every board token ever seen, and what validating it found. Idempotent on (ats, token).
CREATE TABLE discovered_boards (
    id            BIGSERIAL PRIMARY KEY,
    ats           TEXT        NOT NULL,               -- GREENHOUSE / LEVER / ASHBY
    token         TEXT        NOT NULL,
    first_crawl   TEXT,
    status        TEXT        NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'VALID', 'EMPTY', 'NOT_FOUND', 'ERROR')),
    attempts      INT         NOT NULL DEFAULT 0,
    job_count     INT,
    us_job_count  INT,
    company_name  TEXT,
    error         TEXT,
    source_id     BIGINT REFERENCES company_sources (id) ON DELETE SET NULL,
    discovered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    validated_at  TIMESTAMPTZ,
    UNIQUE (ats, token)
);

CREATE INDEX discovered_boards_status_idx ON discovered_boards (status, ats);
