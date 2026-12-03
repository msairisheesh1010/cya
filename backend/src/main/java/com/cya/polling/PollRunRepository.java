package com.cya.polling;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;

/** Every poll attempt is recorded in poll_runs (CLAUDE.md §7) for debugging and the admin page. */
@Repository
public class PollRunRepository {

    private final JdbcClient jdbc;

    public PollRunRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(long sourceId, Instant startedAt, long durationMs, PollOutcome.Kind outcome,
                       Integer httpStatus, Integer jobsSeen, int newJobs, int closedJobs, String error) {
        jdbc.sql("""
                        INSERT INTO poll_runs (source_id, started_at, duration_ms, outcome, http_status, jobs_seen,
                                               new_jobs, closed_jobs, error)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(sourceId, Timestamp.from(startedAt), (int) durationMs, outcome.name(), httpStatus, jobsSeen,
                        newJobs, closedJobs, error == null || error.length() <= 1000 ? error : error.substring(0, 1000))
                .update();
    }
}
