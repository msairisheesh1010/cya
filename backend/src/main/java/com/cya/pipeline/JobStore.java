package com.cya.pipeline;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists one source's jobs with dedupe on (source_id, external_id) and closed-job detection.
 * Diffing in Java against a single SELECT of the source's existing rows keeps the logic readable and the
 * write volume minimal: new rows are inserted, changed rows updated, unchanged rows only touched.
 */
@Repository
public class JobStore {

    /** A job absent from this many consecutive complete polls is marked closed. */
    public static final int CLOSE_AFTER_MISSING_POLLS = 3;

    record Existing(String contentHash, boolean closed, String locationConfidence) {}

    /**
     * @param insertedIds         DB ids of rows inserted by this call
     * @param insertedExternalIds the same rows' external ids
     * @param reopened            jobs that were closed and are listed again
     */
    public record SaveResult(List<Long> insertedIds, List<String> insertedExternalIds, int updated, int unchanged,
                             int reopened, int closed) {}

    private record Inserted(List<Long> ids, List<String> externalIds) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate template;

    public JobStore(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.template = template;
    }

    /** external_id -> content hash, closed flag and location confidence, for every stored job of the source. */
    public Map<String, Existing> existing(long sourceId) {
        var map = new HashMap<String, Existing>();
        jdbc.sql("""
                        SELECT external_id, content_hash, closed_at IS NOT NULL AS closed, location_confidence
                        FROM jobs WHERE source_id = ?
                        """)
                .param(sourceId)
                .query(rs -> {
                    map.put(rs.getString(1), new Existing(rs.getString(2), rs.getBoolean(3), rs.getString(4)));
                });
        return map;
    }

    /**
     * @param jobs          the US jobs of this fetch (already normalized and filtered)
     * @param listedIds     external ids of <em>every</em> job the source listed, US or not — used for closing
     * @param complete      the fetch returned the full list, so absence means "not listed any more"
     * @param baseline      first sync of this source: inserted jobs are pre-existing, not new postings
     */
    @Transactional
    public SaveResult save(long companyId, long sourceId, List<NormalizedJob> jobs, Collection<String> listedIds,
                           boolean complete, boolean baseline) {
        Map<String, Existing> existing = existing(sourceId);
        var toInsert = new ArrayList<NormalizedJob>();
        var toUpdate = new ArrayList<NormalizedJob>();
        var toTouch = new ArrayList<String>();
        int reopened = 0;

        for (NormalizedJob j : jobs) {
            Existing e = existing.get(j.externalId());
            if (e == null) toInsert.add(j);
            else {
                if (e.closed()) reopened++;
                // A stored confidence that differs from a fresh parse (a backfilled guess, or a parser
                // improvement) counts as a change, so stored rows converge on the current logic.
                boolean sameConfidence = confidenceName(j).equals(e.locationConfidence());
                if (sameConfidence && e.contentHash().equals(j.contentHash())) toTouch.add(j.externalId());
                else toUpdate.add(j);
            }
        }

        Inserted inserted = insert(companyId, sourceId, toInsert, baseline);
        update(sourceId, toUpdate);
        if (!toTouch.isEmpty()) {
            jdbc.sql("""
                            UPDATE jobs SET last_seen_at = now(), missing_polls = 0, closed_at = NULL
                            WHERE source_id = ? AND external_id = ANY(?)
                            """)
                    .params(sourceId, array(toTouch)).update();
        }

        int closed = complete ? markMissing(sourceId, listedIds) : 0;
        return new SaveResult(inserted.ids(), inserted.externalIds(), toUpdate.size(), toTouch.size(), reopened,
                closed);
    }

    /** Increments missing_polls for open jobs not listed, then closes those that reached the threshold. */
    private int markMissing(long sourceId, Collection<String> listedIds) {
        jdbc.sql("""
                        UPDATE jobs SET missing_polls = missing_polls + 1
                        WHERE source_id = ? AND closed_at IS NULL AND NOT (external_id = ANY(?))
                        """)
                .params(sourceId, array(listedIds)).update();
        return jdbc.sql("""
                        UPDATE jobs SET closed_at = now()
                        WHERE source_id = ? AND closed_at IS NULL AND missing_polls >= ?
                        """)
                .params(sourceId, CLOSE_AFTER_MISSING_POLLS).update();
    }

    private Inserted insert(long companyId, long sourceId, List<NormalizedJob> jobs, boolean baseline) {
        var ids = new ArrayList<Long>();
        var externalIds = new ArrayList<String>();
        // ON CONFLICT DO NOTHING: a concurrent poll of the same source (lease expiry) must not fail the batch.
        String sql = """
                INSERT INTO jobs (company_id, source_id, external_id, url, url_hash, title, description_text,
                    location_raw, city, state, country, work_mode, salary_min, salary_max, salary_currency,
                    posted_at, baseline, content_hash, location_confidence)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (source_id, external_id) DO NOTHING
                RETURNING id
                """;
        for (NormalizedJob j : jobs) {
            List<Long> id = template.query(sql, (rs, n) -> rs.getLong(1),
                    companyId, sourceId, j.externalId(), j.url(), j.urlHash(), j.title(), j.descriptionText(),
                    j.locationRaw(), j.city(), j.state(), j.country(), j.workMode().name(), j.salaryMin(),
                    j.salaryMax(), j.salaryCurrency(), timestamp(j), baseline, j.contentHash(), confidenceName(j));
            if (!id.isEmpty()) {
                ids.add(id.getFirst());
                externalIds.add(j.externalId());
            }
        }
        return new Inserted(ids, externalIds);
    }

    private void update(long sourceId, List<NormalizedJob> jobs) {
        if (jobs.isEmpty()) return;
        template.batchUpdate("""
                        UPDATE jobs SET url = ?, url_hash = ?, title = ?, description_text = ?, location_raw = ?,
                            city = ?, state = ?, country = ?, work_mode = ?, salary_min = ?, salary_max = ?,
                            salary_currency = ?, posted_at = ?, content_hash = ?, location_confidence = ?,
                            last_seen_at = now(), missing_polls = 0, closed_at = NULL
                        WHERE source_id = ? AND external_id = ?
                        """,
                jobs, 200, (ps, j) -> {
                    ps.setString(1, j.url());
                    ps.setString(2, j.urlHash());
                    ps.setString(3, j.title());
                    ps.setString(4, j.descriptionText());
                    ps.setString(5, j.locationRaw());
                    ps.setString(6, j.city());
                    ps.setString(7, j.state());
                    ps.setString(8, j.country());
                    ps.setString(9, j.workMode().name());
                    ps.setBigDecimal(10, j.salaryMin());
                    ps.setBigDecimal(11, j.salaryMax());
                    ps.setString(12, j.salaryCurrency());
                    ps.setObject(13, timestamp(j), Types.TIMESTAMP);
                    ps.setString(14, j.contentHash());
                    ps.setString(15, confidenceName(j));
                    ps.setLong(16, sourceId);
                    ps.setString(17, j.externalId());
                });
    }

    /** Stored jobs are US jobs, which always have a confidence; fail loudly rather than write NULL. */
    private static String confidenceName(NormalizedJob j) {
        if (j.locationConfidence() == null) {
            throw new IllegalArgumentException("US job without location confidence: " + j.externalId());
        }
        return j.locationConfidence().name();
    }

    private static Timestamp timestamp(NormalizedJob j) {
        return j.postedAt() == null ? null : Timestamp.from(j.postedAt());
    }

    private static String[] array(Collection<String> ids) {
        return ids.toArray(String[]::new);
    }
}
