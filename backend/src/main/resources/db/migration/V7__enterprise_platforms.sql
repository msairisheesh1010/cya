-- Phase 5: enterprise hiring platforms (Workday, iCIMS, SuccessFactors, Oracle, ...).

-- What the fingerprinter found for a company's careers URL. A company on a platform without an adapter
-- (Phenom, Taleo, ...) keeps its detection here and has no source: those are the Phase 6 candidates.
ALTER TABLE companies
    ADD COLUMN detected_platform TEXT,
    ADD COLUMN resolve_status    TEXT CHECK (resolve_status IN ('RESOLVED', 'UNSUPPORTED', 'UNRESOLVED', 'ERROR')),
    ADD COLUMN resolve_detail    TEXT,
    ADD COLUMN resolve_evidence  JSONB,
    ADD COLUMN resolved_at       TIMESTAMPTZ;

-- Hash of a job's list-level fields (everything but the description). Adapters that need one request per
-- job for the description skip that request for jobs already stored; this hash tells the pipeline whether
-- such a job changed without the description.
ALTER TABLE jobs ADD COLUMN list_hash TEXT;

-- Last poll that returned the complete job list. Sources whose adapter stops paging early (newest-first
-- ordering forced by a sort parameter) need a full sync now and then to detect closed jobs.
ALTER TABLE company_sources ADD COLUMN last_full_sync_at TIMESTAMPTZ;

-- Requests one poll made (list pages + detail calls); feeds the per-host load projection.
ALTER TABLE poll_runs ADD COLUMN requests INT;
