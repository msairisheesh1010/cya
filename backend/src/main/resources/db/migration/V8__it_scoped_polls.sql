-- IT-scoped polling for enterprise platforms with a job-family facet (Workday).

-- The learned scope: which of the tenant's job families hold IT jobs. Written after every full sync by
-- ItScopeLearner. HOT/WARM polls query only these families; full syncs query all of them. NULL = no usable
-- family facet (yet): every poll reads the whole list and cost-aware tiering keeps the load in check.
-- {"facet": "jobFamilyGroup", "itIds": [...], "families": [{"id","name","jobs","itJobs","verdict","reason"}],
--  "itJobs": n, "itJobsInScope": n, "recall": 0.97, "learnedAt": "..."}
ALTER TABLE company_sources ADD COLUMN it_scope JSONB;

-- What kind of poll this was: BASELINE (first sync), FULL (daily full list), SCOPED (IT families only),
-- REGULAR (whole list, no scope). Load projections use SCOPED/REGULAR for the steady state and amortize FULL.
ALTER TABLE poll_runs ADD COLUMN poll_kind TEXT;
