-- Why each job was judged to be in the US (see com.cya.pipeline.LocationConfidence).
-- Nullable here; V4 (Java) backfills existing rows with the location parser, then sets NOT NULL.
ALTER TABLE jobs
    ADD COLUMN location_confidence TEXT
        CHECK (location_confidence IN ('US_EXPLICIT', 'US_FROM_OFFICE', 'REMOTE_UNSPECIFIED'));
