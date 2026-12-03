package com.cya.search;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/** Reads jobs from Postgres as search documents. */
@Component
public class JobDocuments {

    /** Rows that belong in the index: IT, and open or closed less than the retention period ago. */
    static final String INDEXABLE = "j.is_it AND (j.closed_at IS NULL OR j.closed_at > now() - interval '"
            + JobIndex.CLOSED_RETENTION_DAYS + " days')";

    private static final String SELECT = """
            SELECT j.id, j.title, c.name AS company, c.id AS company_id, c.domain, j.url, j.location_raw, j.city,
                   j.state, j.country, j.work_mode, j.location_confidence, j.category, j.subcategory, j.level,
                   j.employment_type, j.sponsorship, j.tech_tags, j.salary_min, j.salary_max, j.salary_currency,
                   j.salary_period, j.salary_min_annual, j.salary_max_annual, j.posted_at, j.first_seen_at,
                   j.baseline, j.closed_at, s.status AS user_status,
                   CASE WHEN j.baseline THEN coalesce(j.posted_at, j.first_seen_at) ELSE j.first_seen_at END
                       AS fresh_at,
                   left(j.description_text, %d) AS description
            FROM jobs j
            JOIN companies c ON c.id = j.company_id
            LEFT JOIN job_user_status s ON s.job_id = j.id
            """.formatted(JobIndex.DESCRIPTION_CHARS);

    private final JdbcClient jdbc;

    public JobDocuments(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Indexable documents among {@code ids}; ids missing from the result must be deleted from the index. */
    public List<JobDocument> byIds(Collection<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(SELECT + " WHERE j.id = ANY(?) AND " + INDEXABLE)
                .param(ids.toArray(Long[]::new))
                .query(JobDocuments::map).list();
    }

    /** Keyset page of all indexable documents, for a full reindex. */
    public List<JobDocument> page(long afterId, int limit) {
        return jdbc.sql(SELECT + " WHERE j.id > ? AND " + INDEXABLE + " ORDER BY j.id LIMIT ?")
                .params(afterId, limit)
                .query(JobDocuments::map).list();
    }

    static JobDocument map(ResultSet rs, int n) throws SQLException {
        Timestamp closed = rs.getTimestamp("closed_at");
        String level = rs.getString("level");
        return new JobDocument(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("company"),
                rs.getLong("company_id"),
                rs.getString("domain"),
                rs.getString("url"),
                rs.getString("location_raw"),
                rs.getString("city"),
                rs.getString("state"),
                rs.getString("country"),
                rs.getString("work_mode"),
                rs.getString("location_confidence"),
                rs.getString("category"),
                rs.getString("subcategory"),
                level == null ? JobIndex.LEVEL_NOT_SPECIFIED : level,
                rs.getString("employment_type"),
                rs.getString("sponsorship"),
                tags(rs.getArray("tech_tags")),
                rs.getBigDecimal("salary_min"),
                rs.getBigDecimal("salary_max"),
                rs.getString("salary_currency"),
                rs.getString("salary_period"),
                rs.getBigDecimal("salary_min_annual"),
                rs.getBigDecimal("salary_max_annual"),
                epoch(rs.getTimestamp("posted_at")),
                rs.getTimestamp("first_seen_at").toInstant().getEpochSecond(),
                rs.getTimestamp("fresh_at").toInstant().getEpochSecond(),
                rs.getBoolean("baseline"),
                closed != null,
                epoch(closed),
                rs.getString("user_status"),
                rs.getString("description"));
    }

    private static Long epoch(Timestamp t) {
        return t == null ? null : t.toInstant().getEpochSecond();
    }

    private static List<String> tags(Array a) throws SQLException {
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }
}
