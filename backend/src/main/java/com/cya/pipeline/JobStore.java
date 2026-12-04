package com.cya.pipeline;

import com.cya.pipeline.classify.Classification;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Persists one source's jobs with dedupe on (source_id, external_id) and closed-job detection.
 * Diffing in Java against a single SELECT of the source's existing rows keeps the logic readable and the
 * write volume minimal: new rows are inserted, changed rows updated, unchanged rows only touched.
 * <p>
 * Every insert, update, reopen and close sets {@code index_dirty_at}, in the same transaction, so the search
 * indexer can never miss a change (it clears the flag once Meilisearch has the row).
 */
@Repository
public class JobStore {

    /** A job absent from this many consecutive complete polls is marked closed. */
    public static final int CLOSE_AFTER_MISSING_POLLS = 3;

    /**
     * @param listHash       hash of the list-level fields when last stored (null for rows from before Phase 5)
     * @param hasDescription a description is stored, so a list-only poll must not drop it
     */
    public record Existing(String contentHash, boolean closed, String locationConfidence, Integer classifierVersion,
                           Map<String, String> sourceHints, String listHash, boolean hasDescription) {}

    /** What a list-only poll reuses from the stored row: the description and the detail-only hints. */
    public record Stored(String descriptionText, Map<String, String> sourceHints) {}

    private static final TypeReference<TreeMap<String, String>> HINTS = new TypeReference<>() {};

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
    private final ObjectMapper json;

    public JobStore(JdbcClient jdbc, JdbcTemplate template, ObjectMapper json) {
        this.jdbc = jdbc;
        this.template = template;
        this.json = json;
    }

    /** external_id -> what change detection needs, for every stored job of the source. */
    public Map<String, Existing> existing(long sourceId) {
        var map = new HashMap<String, Existing>();
        jdbc.sql("""
                        SELECT external_id, content_hash, closed_at IS NOT NULL AS closed, location_confidence,
                               classifier_version, source_hints::text, list_hash, description_text IS NOT NULL
                        FROM jobs WHERE source_id = ?
                        """)
                .param(sourceId)
                .query(rs -> {
                    map.put(rs.getString(1), new Existing(rs.getString(2), rs.getBoolean(3), rs.getString(4),
                            (Integer) rs.getObject(5), readHints(rs.getString(6)), rs.getString(7), rs.getBoolean(8)));
                });
        return map;
    }

    /** Stored description and hints of some jobs of a source (only those that have a description). */
    public Map<String, Stored> stored(long sourceId, Collection<String> externalIds) {
        var map = new HashMap<String, Stored>();
        if (externalIds.isEmpty()) return map;
        jdbc.sql("""
                        SELECT external_id, description_text, source_hints::text FROM jobs
                        WHERE source_id = ? AND external_id = ANY(?) AND description_text IS NOT NULL
                        """)
                .params(sourceId, array(externalIds))
                .query(rs -> {
                    map.put(rs.getString(1), new Stored(rs.getString(2), readHints(rs.getString(3))));
                });
        return map;
    }

    /**
     * @param jobs          the US jobs of this fetch (already normalized and filtered)
     * @param listedIds     external ids of <em>every</em> job the source listed, US or not — used for closing
     * @param complete      the fetch returned the full list, so absence means "not listed any more"
     * @param baseline      first sync of this source: inserted jobs are pre-existing, not new postings
     * @param classifierVersion version of the classifier that classified {@code jobs}
     */
    @Transactional
    public SaveResult save(long companyId, long sourceId, List<NormalizedJob> jobs, Collection<String> listedIds,
                           boolean complete, boolean baseline, int classifierVersion) {
        return save(companyId, sourceId, jobs, listedIds, complete, baseline, classifierVersion, existing(sourceId),
                java.util.Set.of());
    }

    /**
     * @param existing  {@link #existing} read by the caller at the start of this poll
     * @param touchOnly stored jobs that came without their detail and whose list fields are unchanged: only
     *                  marked as seen (they are not classified, so they must not be written)
     */
    @Transactional
    public SaveResult save(long companyId, long sourceId, List<NormalizedJob> jobs, Collection<String> listedIds,
                           boolean complete, boolean baseline, int classifierVersion, Map<String, Existing> existing,
                           java.util.Set<String> touchOnly) {
        var toInsert = new ArrayList<NormalizedJob>();
        var toUpdate = new ArrayList<NormalizedJob>();
        var toTouch = new ArrayList<String>();
        int reopened = 0;

        for (NormalizedJob j : jobs) {
            Existing e = existing.get(j.externalId());
            if (e == null) toInsert.add(j);
            else if (touchOnly.contains(j.externalId())) {
                if (e.closed()) reopened++;
                toTouch.add(j.externalId());
            } else {
                if (e.closed()) reopened++;
                // Derived data that differs from a fresh run (a backfilled guess, a parser or rules change, hints
                // we did not store before) counts as a change, so stored rows converge on the current logic.
                boolean same = e.contentHash().equals(j.contentHash())
                        && confidenceName(j).equals(e.locationConfidence())
                        && Integer.valueOf(classifierVersion).equals(e.classifierVersion())
                        && j.sourceHints().equals(e.sourceHints());
                if (same) toTouch.add(j.externalId());
                else toUpdate.add(j);
            }
        }

        Inserted inserted = insert(companyId, sourceId, toInsert, baseline, classifierVersion);
        update(sourceId, toUpdate, classifierVersion);
        if (!toTouch.isEmpty()) {
            // A reopened job (listed again after being closed) must reach the index again.
            jdbc.sql("""
                            UPDATE jobs SET last_seen_at = now(), missing_polls = 0, closed_at = NULL,
                                index_dirty_at = CASE WHEN closed_at IS NOT NULL THEN now() ELSE index_dirty_at END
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
                        UPDATE jobs SET closed_at = now(), index_dirty_at = now()
                        WHERE source_id = ? AND closed_at IS NULL AND missing_polls >= ?
                        """)
                .params(sourceId, CLOSE_AFTER_MISSING_POLLS).update();
    }

    /** Columns written on insert and update, after the identity columns. Order matches {@link #bind}. */
    private static final String DATA_COLUMNS = """
            url, url_hash, title, description_text, location_raw, city, state, country, posted_at, content_hash,
            location_confidence, source_hints, is_it, category, subcategory, level, tech_tags, work_mode,
            employment_type, sponsorship, salary_min, salary_max, salary_currency, salary_period, salary_min_annual,
            salary_max_annual, classifier_version, classifier_rule, list_hash""";
    private static final String DATA_PLACEHOLDERS =
            "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?";
    private static final int DATA_COUNT = 29;
    /** "url = ?, url_hash = ?, ..., source_hints = ?::jsonb, ..." for UPDATE. */
    private static final String DATA_SET = java.util.Arrays.stream(DATA_COLUMNS.split(","))
            .map(String::strip)
            .map(c -> c.equals("source_hints") ? c + " = ?::jsonb" : c + " = ?")
            .collect(java.util.stream.Collectors.joining(", "));

    private Inserted insert(long companyId, long sourceId, List<NormalizedJob> jobs, boolean baseline, int version) {
        var ids = new ArrayList<Long>();
        var externalIds = new ArrayList<String>();
        // ON CONFLICT DO NOTHING: a concurrent poll of the same source (lease expiry) must not fail the batch.
        String sql = "INSERT INTO jobs (company_id, source_id, external_id, baseline, index_dirty_at, " + DATA_COLUMNS
                + ") VALUES (?, ?, ?, ?, now(), " + DATA_PLACEHOLDERS + ")"
                + " ON CONFLICT (source_id, external_id) DO NOTHING RETURNING id";
        for (NormalizedJob j : jobs) {
            List<Long> id = template.query(sql, ps -> {
                ps.setLong(1, companyId);
                ps.setLong(2, sourceId);
                ps.setString(3, j.externalId());
                ps.setBoolean(4, baseline);
                bind(ps, 5, j, version);
            }, (rs, n) -> rs.getLong(1));
            if (!id.isEmpty()) {
                ids.add(id.getFirst());
                externalIds.add(j.externalId());
            }
        }
        return new Inserted(ids, externalIds);
    }

    private void update(long sourceId, List<NormalizedJob> jobs, int version) {
        if (jobs.isEmpty()) return;
        template.batchUpdate("UPDATE jobs SET " + DATA_SET
                        + ", last_seen_at = now(), missing_polls = 0, closed_at = NULL, index_dirty_at = now()"
                        + " WHERE source_id = ? AND external_id = ?",
                jobs, 200, (ps, j) -> {
                    bind(ps, 1, j, version);
                    ps.setLong(1 + DATA_COUNT, sourceId);
                    ps.setString(2 + DATA_COUNT, j.externalId());
                });
    }

    /** Binds the {@link #DATA_COLUMNS} values starting at parameter {@code i}. */
    private void bind(PreparedStatement ps, int i, NormalizedJob j, int version) throws SQLException {
        Classification c = j.classification();
        if (c == null) throw new IllegalArgumentException("job not classified: " + j.externalId());
        var salary = c.salary();
        ps.setString(i++, j.url());
        ps.setString(i++, j.urlHash());
        ps.setString(i++, j.title());
        ps.setString(i++, j.descriptionText());
        ps.setString(i++, j.locationRaw());
        ps.setString(i++, j.city());
        ps.setString(i++, j.state());
        ps.setString(i++, j.country());
        ps.setObject(i++, timestamp(j), Types.TIMESTAMP);
        ps.setString(i++, j.contentHash());
        ps.setString(i++, confidenceName(j));
        ps.setString(i++, writeHints(j.sourceHints()));
        ps.setBoolean(i++, c.it());
        ps.setString(i++, c.category());
        ps.setString(i++, c.subcategory());
        ps.setString(i++, c.level() == null ? null : c.level().name());
        ps.setArray(i++, ps.getConnection().createArrayOf("text", c.techTags().toArray()));
        ps.setString(i++, c.workMode().name());
        ps.setString(i++, c.employmentType().name());
        ps.setString(i++, c.sponsorship().name());
        ps.setBigDecimal(i++, salary == null ? null : salary.min());
        ps.setBigDecimal(i++, salary == null ? null : salary.max());
        ps.setString(i++, salary == null ? null : salary.currency());
        ps.setString(i++, salary == null ? null : salary.period().name());
        ps.setBigDecimal(i++, salary == null ? null : salary.minAnnual());
        ps.setBigDecimal(i++, salary == null ? null : salary.maxAnnual());
        ps.setInt(i++, version);
        ps.setString(i++, c.rule());
        ps.setString(i, j.listHash());
    }

    private Map<String, String> readHints(String text) {
        if (text == null) return Map.of();
        try {
            return json.readValue(text, HINTS);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private String writeHints(Map<String, String> hints) {
        try {
            return json.writeValueAsString(new TreeMap<>(hints));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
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
