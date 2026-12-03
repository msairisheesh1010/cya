-- Phase 0 baseline: proves Flyway runs against Postgres.
-- The real schema (CLAUDE.md §4) arrives in Phase 1 as V2__core_schema.sql.
-- Never edit this file once applied.
CREATE TABLE app_meta (
    key        TEXT PRIMARY KEY,
    value      TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO app_meta (key, value) VALUES ('schema_baseline', 'phase-0');
