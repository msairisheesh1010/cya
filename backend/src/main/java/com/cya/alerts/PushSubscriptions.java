package com.cya.alerts;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Browser push subscriptions, per user. The endpoint (a push-service URL) identifies a browser profile. */
@Repository
public class PushSubscriptions {

    public record Subscription(long id, long userId, String endpoint, String p256dh, String auth) {}

    private final JdbcClient jdbc;

    public PushSubscriptions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Adds or refreshes (same endpoint: new keys, owner, user agent; failures reset). */
    public Subscription upsert(long userId, String endpoint, String p256dh, String auth, String userAgent) {
        return jdbc.sql("""
                        INSERT INTO push_subscriptions (user_id, endpoint, p256dh, auth, user_agent)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (endpoint) DO UPDATE SET user_id = EXCLUDED.user_id, p256dh = EXCLUDED.p256dh,
                            auth = EXCLUDED.auth, user_agent = EXCLUDED.user_agent, failures = 0, last_error = NULL
                        RETURNING id, user_id, endpoint, p256dh, auth
                        """)
                .params(userId, endpoint, p256dh, auth, userAgent)
                .query((rs, n) -> new Subscription(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5)))
                .single();
    }

    public boolean delete(long userId, String endpoint) {
        return jdbc.sql("DELETE FROM push_subscriptions WHERE user_id = ? AND endpoint = ?").params(userId, endpoint)
                .update() > 0;
    }

    /** The push service says this subscription is gone (404/410): the browser unsubscribed or the profile is gone. */
    public void expired(long id) {
        jdbc.sql("DELETE FROM push_subscriptions WHERE id = ?").param(id).update();
    }

    public List<Subscription> forUser(long userId) {
        return jdbc.sql("SELECT id, user_id, endpoint, p256dh, auth FROM push_subscriptions WHERE user_id = ? ORDER BY id")
                .param(userId)
                .query((rs, n) -> new Subscription(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5)))
                .list();
    }

    public int count(long userId) {
        return jdbc.sql("SELECT count(*) FROM push_subscriptions WHERE user_id = ?").param(userId)
                .query(Integer.class).single();
    }

    public void succeeded(long id) {
        jdbc.sql("UPDATE push_subscriptions SET last_success_at = now(), failures = 0, last_error = NULL WHERE id = ?")
                .param(id).update();
    }

    public void failed(long id, String error) {
        jdbc.sql("UPDATE push_subscriptions SET failures = failures + 1, last_error = ? WHERE id = ?")
                .params(error == null ? null : error.substring(0, Math.min(500, error.length())), id).update();
    }
}
