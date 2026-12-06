-- Phase 4: saved-search alerts over browser push.
-- Saved searches and push subscriptions belong to a user. There is one user today (id 1); the column defaults let the
-- single-user app keep working, and multi-user only needs logins that set user_id.

CREATE TABLE users (
    id         BIGSERIAL PRIMARY KEY,
    name       TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO users (id, name) VALUES (1, 'default');
SELECT setval('users_id_seq', 1);

ALTER TABLE saved_searches
    ADD COLUMN user_id BIGINT NOT NULL DEFAULT 1 REFERENCES users (id) ON DELETE CASCADE;
CREATE INDEX saved_searches_user_idx ON saved_searches (user_id, created_at);
CREATE INDEX saved_searches_alerts_idx ON saved_searches (user_id) WHERE alerts_enabled;

ALTER TABLE push_subscriptions
    ADD COLUMN user_id         BIGINT      NOT NULL DEFAULT 1 REFERENCES users (id) ON DELETE CASCADE,
    ADD COLUMN user_agent      TEXT,
    ADD COLUMN last_success_at TIMESTAMPTZ,
    ADD COLUMN failures        INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN last_error      TEXT;
CREATE INDEX push_subscriptions_user_idx ON push_subscriptions (user_id);

-- One row per (saved search, job) that matched: a job alerts a search at most once, across restarts too.
CREATE TABLE alert_deliveries (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    saved_search_id BIGINT      NOT NULL REFERENCES saved_searches (id) ON DELETE CASCADE,
    job_id          BIGINT      NOT NULL REFERENCES jobs (id) ON DELETE CASCADE,
    -- IMMEDIATE (own notification), GROUPED (in a grouped one), DUPLICATE (the job already alerted via another search)
    delivery        TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (saved_search_id, job_id)
);
CREATE INDEX alert_deliveries_user_idx ON alert_deliveries (user_id, created_at DESC);
