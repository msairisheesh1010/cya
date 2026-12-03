-- Phase 2: IT classification, extra job facets, search-index bookkeeping.

ALTER TABLE jobs
    -- NULL = not classified yet. Non-IT jobs are kept (and stay out of search), never deleted.
    ADD COLUMN is_it              BOOLEAN,
    -- Version of the rules file that produced the classification; older rows are reclassified.
    ADD COLUMN classifier_version INT,
    -- Id of the rule that decided IT / non-IT, so every decision can be explained.
    ADD COLUMN classifier_rule    TEXT,
    ADD COLUMN employment_type    TEXT NOT NULL DEFAULT 'UNKNOWN'
        CHECK (employment_type IN ('FULL_TIME', 'CONTRACT', 'PART_TIME', 'INTERNSHIP', 'UNKNOWN')),
    ADD COLUMN sponsorship        TEXT NOT NULL DEFAULT 'NOT_MENTIONED'
        CHECK (sponsorship IN ('NO_SPONSORSHIP', 'SPONSORSHIP_AVAILABLE', 'NOT_MENTIONED')),
    -- salary_min / salary_max keep the figures as posted, in this period (an hourly rate stays hourly).
    ADD COLUMN salary_period      TEXT CHECK (salary_period IN ('YEAR', 'HOUR')),
    -- Yearly equivalents (hourly x 2080), only for filtering and sorting.
    ADD COLUMN salary_min_annual  NUMERIC(12, 2),
    ADD COLUMN salary_max_annual  NUMERIC(12, 2),
    -- Structured fields the ATS gave (RawJob.Extra), so classification can be re-run from the DB alone.
    ADD COLUMN source_hints       JSONB NOT NULL DEFAULT '{}'::jsonb,
    -- Set when the row changed and Meilisearch has not caught up yet (cleared by the indexer).
    ADD COLUMN index_dirty_at     TIMESTAMPTZ;

ALTER TABLE jobs ADD CONSTRAINT jobs_level_check
    CHECK (level IN ('INTERN', 'ENTRY', 'MID', 'SENIOR', 'STAFF_PLUS', 'MANAGER'));

-- Until now only yearly structured salaries were stored, so existing figures are yearly.
UPDATE jobs
SET salary_period = 'YEAR', salary_min_annual = salary_min, salary_max_annual = salary_max
WHERE salary_min IS NOT NULL OR salary_max IS NOT NULL;

-- Rebuild the structured hints we can still see (explicit work mode, structured salary); the next full
-- poll of each source replaces them with everything the ATS provides.
UPDATE jobs
SET source_hints = jsonb_strip_nulls(jsonb_build_object(
        'workMode', NULLIF(work_mode, 'UNKNOWN'),
        'salaryMin', salary_min::text,
        'salaryMax', salary_max::text,
        'salaryCurrency', salary_currency,
        'salaryInterval', CASE WHEN salary_min IS NOT NULL OR salary_max IS NOT NULL THEN 'YEAR' END))
WHERE work_mode <> 'UNKNOWN' OR salary_min IS NOT NULL OR salary_max IS NOT NULL;

-- Tiering counts open IT jobs per source.
CREATE INDEX jobs_open_it_by_source ON jobs (source_id) WHERE is_it AND closed_at IS NULL;
-- The indexer picks up changed rows.
CREATE INDEX jobs_index_dirty ON jobs (index_dirty_at) WHERE index_dirty_at IS NOT NULL;
