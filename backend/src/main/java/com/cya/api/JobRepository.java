package com.cya.api;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** Job detail and per-job user status, straight from Postgres (the source of truth). */
@Repository
public class JobRepository {

    /** Everything about one job, including how it was classified. */
    public record JobDetail(long id, String title, String company, long companyId, String companyDomain, String url,
                            String location, String city, String state, String country, String workMode,
                            String locationConfidence, boolean it, String category, String subcategory, String level,
                            String classifierRule, String employmentType, String sponsorship, List<String> techTags,
                            BigDecimal salaryMin, BigDecimal salaryMax, String salaryCurrency, String salaryPeriod,
                            BigDecimal salaryMinAnnual, BigDecimal salaryMaxAnnual, Instant postedAt,
                            Instant firstSeenAt, Instant lastSeenAt, Instant closedAt, boolean baseline,
                            String sourceKey, String sourceType, String userStatus, String description) {}

    public record StatusChange(long jobId, String status, Instant updatedAt) {}

    private final JdbcClient jdbc;

    public JobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<JobDetail> find(long id) {
        return jdbc.sql("""
                        SELECT j.*, c.name AS company, c.domain, s.source_key, s.source_type, u.status AS user_status
                        FROM jobs j
                        JOIN companies c ON c.id = j.company_id
                        JOIN company_sources s ON s.id = j.source_id
                        LEFT JOIN job_user_status u ON u.job_id = j.id
                        WHERE j.id = ?
                        """)
                .param(id)
                .query((rs, n) -> new JobDetail(rs.getLong("id"), rs.getString("title"), rs.getString("company"),
                        rs.getLong("company_id"), rs.getString("domain"), rs.getString("url"),
                        rs.getString("location_raw"), rs.getString("city"), rs.getString("state"),
                        rs.getString("country"), rs.getString("work_mode"), rs.getString("location_confidence"),
                        rs.getBoolean("is_it"), rs.getString("category"), rs.getString("subcategory"),
                        rs.getString("level"), rs.getString("classifier_rule"), rs.getString("employment_type"),
                        rs.getString("sponsorship"), tags(rs.getArray("tech_tags")), rs.getBigDecimal("salary_min"),
                        rs.getBigDecimal("salary_max"), rs.getString("salary_currency"),
                        rs.getString("salary_period"), rs.getBigDecimal("salary_min_annual"),
                        rs.getBigDecimal("salary_max_annual"), instant(rs.getTimestamp("posted_at")),
                        instant(rs.getTimestamp("first_seen_at")), instant(rs.getTimestamp("last_seen_at")),
                        instant(rs.getTimestamp("closed_at")), rs.getBoolean("baseline"), rs.getString("source_key"),
                        rs.getString("source_type"), rs.getString("user_status"), rs.getString("description_text")))
                .optional();
    }

    /**
     * Sets (or with null, clears) the user's status for a job and marks it for the search indexer.
     *
     * @return empty if the job does not exist
     */
    @Transactional
    public Optional<StatusChange> setStatus(long jobId, String status) {
        boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM jobs WHERE id = ?)").param(jobId)
                .query(Boolean.class).single();
        if (!exists) return Optional.empty();
        Instant now;
        if (status == null) {
            jdbc.sql("DELETE FROM job_user_status WHERE job_id = ?").param(jobId).update();
            now = Instant.now();
        } else {
            now = jdbc.sql("""
                            INSERT INTO job_user_status (job_id, status, updated_at) VALUES (?, ?, now())
                            ON CONFLICT (job_id) DO UPDATE SET status = EXCLUDED.status, updated_at = now()
                            RETURNING updated_at
                            """)
                    .params(jobId, status).query(Timestamp.class).single().toInstant();
        }
        jdbc.sql("UPDATE jobs SET index_dirty_at = now() WHERE id = ? AND is_it").param(jobId).update();
        return Optional.of(new StatusChange(jobId, status, now));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static List<String> tags(Array a) throws SQLException {
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }
}
