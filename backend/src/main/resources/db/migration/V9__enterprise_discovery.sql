-- Phase 5b: Common Crawl discovery for the enterprise platforms (Workday, Oracle, iCIMS, SmartRecruiters,
-- Jobvite, Workable, BambooHR, SuccessFactors), with paced first syncs.

-- Enterprise boards need more than a token: the adapter config (Workday host/tenant/site, Oracle host/siteNumber,
-- ...). For them `token` is the source key (workday:acme/external), so a board found again in another crawl, or
-- already registered by the Phase 5 seed, is never duplicated.
ALTER TABLE discovered_boards
    ADD COLUMN config      JSONB,
    ADD COLUMN name_source TEXT,          -- where company_name came from: page-title, hiring-org, site, tenant, ...
    ADD COLUMN requests    INT;           -- requests the validation made (load accounting)

-- NO_US: live but no US jobs (skipped). BLOCKED_ROBOTS: robots.txt disallows the list (iCIMS). UNSUPPORTED: a
-- platform variant without an adapter (SuccessFactors classic career sites).
ALTER TABLE discovered_boards DROP CONSTRAINT discovered_boards_status_check;
ALTER TABLE discovered_boards ADD CONSTRAINT discovered_boards_status_check
    CHECK (status IN ('PENDING', 'VALID', 'EMPTY', 'NOT_FOUND', 'ERROR', 'NO_US', 'BLOCKED_ROBOTS', 'UNSUPPORTED'));

-- QUEUED: registered, first (baseline) sync not admitted yet. BaselineAdmission starts first syncs only while
-- every platform stays under 80% of its rate limit; claimDue never picks QUEUED sources.
ALTER TABLE company_sources DROP CONSTRAINT company_sources_status_check;
ALTER TABLE company_sources ADD CONSTRAINT company_sources_status_check
    CHECK (status IN ('QUEUED', 'ACTIVE', 'DEGRADED', 'BROKEN', 'DISABLED'));
ALTER TABLE company_sources
    ADD COLUMN us_jobs_estimate INT,          -- from discovery validation: admission order (most US jobs first)
    ADD COLUMN admitted_at      TIMESTAMPTZ,  -- when its first sync was admitted
    ADD COLUMN baseline_estimate INT;         -- requests reserved for that first sync

CREATE INDEX company_sources_queued_idx ON company_sources (status, us_jobs_estimate DESC) WHERE status = 'QUEUED';

-- How the company's display name was derived (discovered companies only; NULL = given by a person or seed).
ALTER TABLE companies ADD COLUMN name_source TEXT;
