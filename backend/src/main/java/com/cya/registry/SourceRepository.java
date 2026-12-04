package com.cya.registry;

import com.cya.adapters.SourceType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Repository
public class SourceRepository {

    private static final String SELECT = """
            SELECT s.*, c.name AS company_name
            FROM company_sources s JOIN companies c ON c.id = s.company_id
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RowMapper<CompanySource> mapper;

    public SourceRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.mapper = this::map;
    }

    public List<CompanySource> findAll() {
        return jdbc.sql(SELECT + " ORDER BY s.source_key").query(mapper).list();
    }

    public List<CompanySource> findByIds(List<Long> ids) {
        var out = new java.util.ArrayList<CompanySource>();
        // Chunked: an IN list expands to one bind parameter per id.
        for (int i = 0; i < ids.size(); i += 1000) {
            var chunk = ids.subList(i, Math.min(ids.size(), i + 1000));
            out.addAll(jdbc.sql(SELECT + " WHERE s.id IN (:ids) ORDER BY s.id").param("ids", chunk)
                    .query(mapper).list());
        }
        return out;
    }

    /**
     * Atomically claims up to {@code limit} due sources by pushing their next_poll_at forward by {@code lease}.
     * SKIP LOCKED + the lease mean two scheduler instances (or ticks) never poll the same source at once,
     * and a crashed worker's source becomes due again when the lease expires.
     */
    public List<CompanySource> claimDue(int limit, Duration lease) {
        if (limit <= 0) return List.of();
        List<Long> ids = jdbc.sql("""
                        UPDATE company_sources SET next_poll_at = now() + make_interval(secs => :lease)
                        WHERE id IN (
                            SELECT id FROM company_sources
                            WHERE status IN ('ACTIVE', 'DEGRADED') AND next_poll_at <= now()
                            ORDER BY next_poll_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                        RETURNING id
                        """)
                .param("lease", lease.toSeconds())
                .param("limit", limit)
                .query(Long.class).list();
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(SELECT + " WHERE s.id IN (:ids)").param("ids", ids).query(mapper).list();
    }

    /** Successful fetch (200 or 304): store validators, reset errors, schedule next poll. */
    public void markSuccess(long id, String etag, String lastModified, String lastHash, Integer jobCount,
                            Instant nextPollAt) {
        jdbc.sql("""
                        UPDATE company_sources SET etag = :etag, last_modified = :lastModified,
                            last_hash = COALESCE(:lastHash, last_hash),
                            last_job_count = COALESCE(:jobCount, last_job_count),
                            last_success_at = now(), consecutive_errors = 0, last_error = NULL,
                            status = CASE WHEN status = 'DISABLED' THEN status ELSE 'ACTIVE' END,
                            next_poll_at = :next
                        WHERE id = :id
                        """)
                .param("etag", etag).param("lastModified", lastModified).param("lastHash", lastHash)
                .param("jobCount", jobCount).param("next", Timestamp.from(nextPollAt)).param("id", id)
                .update();
    }

    /** Records that the last poll read the source's complete list (see DetailProperties.fullSyncInterval). */
    public void markFullSync(long id) {
        jdbc.sql("UPDATE company_sources SET last_full_sync_at = now() WHERE id = ?").param(id).update();
    }

    /** The source's learned IT scope (company_sources.it_scope), or null. */
    public com.fasterxml.jackson.databind.JsonNode itScope(long id) {
        var rows = jdbc.sql("SELECT it_scope::text FROM company_sources WHERE id = ?").param(id)
                .query((rs, n) -> rs.getString(1)).list();
        if (rows.isEmpty() || rows.getFirst() == null) return null;
        try {
            return json.readTree(rows.getFirst());
        } catch (java.io.IOException e) {
            return null;
        }
    }

    public void saveItScope(long id, String scopeJson) {
        jdbc.sql("UPDATE company_sources SET it_scope = CAST(? AS jsonb) WHERE id = ?").params(scopeJson, id).update();
    }

    /** When the source last read its complete list, or null. */
    public java.time.Instant lastFullSync(long id) {
        // list(), not optional(): the row mapper returns null for a NULL column
        var rows = jdbc.sql("SELECT last_full_sync_at FROM company_sources WHERE id = ?").param(id)
                .query((rs, n) -> { var t = rs.getTimestamp(1); return t == null ? null : t.toInstant(); }).list();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void markFailure(long id, int consecutiveErrors, SourceStatus status, String error, Instant nextPollAt) {
        jdbc.sql("""
                        UPDATE company_sources SET consecutive_errors = :errors, status = :status,
                            last_error = :error, next_poll_at = :next
                        WHERE id = :id AND status <> 'DISABLED'
                        """)
                .param("errors", consecutiveErrors).param("status", status.name())
                .param("error", truncate(error, 1000)).param("next", Timestamp.from(nextPollAt)).param("id", id)
                .update();
    }

    private CompanySource map(ResultSet rs, int row) throws SQLException {
        try {
            return new CompanySource(
                    rs.getLong("id"),
                    rs.getLong("company_id"),
                    rs.getString("company_name"),
                    rs.getString("source_key"),
                    SourceType.valueOf(rs.getString("source_type")),
                    json.readTree(rs.getString("config")),
                    PollTier.valueOf(rs.getString("poll_tier")),
                    instant(rs, "next_poll_at"),
                    rs.getString("etag"),
                    rs.getString("last_modified"),
                    rs.getString("last_hash"),
                    instant(rs, "last_success_at"),
                    (Integer) rs.getObject("last_job_count"),
                    rs.getInt("consecutive_errors"),
                    SourceStatus.valueOf(rs.getString("status")));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Bad config JSON for source " + rs.getLong("id"), e);
        }
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
