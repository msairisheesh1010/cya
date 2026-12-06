package com.cya.discovery;

import com.cya.adapters.SourceType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Persistence for discovery: index pages to read, board tokens found, validation and registration. */
@Repository
public class DiscoveryRepository {

    public record PageRef(String crawl, String domain, int page) {}

    public record Board(long id, SourceType ats, String token) {}

    public record ValidBoard(long id, SourceType ats, String token, String companyName, Integer usJobs) {

        public ValidBoard(long id, SourceType ats, String token, String companyName) {
            this(id, ats, token, companyName, null);
        }
    }

    /** @param registered true when a new company source was created (false: an existing one was linked) */
    public record Registration(long sourceId, boolean registered) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate template;

    public DiscoveryRepository(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.template = template;
    }

    // ------------------------------------------------------------------ crawl pages

    public boolean pagesKnown(String crawl, String domain) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM discovery_pages WHERE crawl = ? AND domain = ?)")
                .params(crawl, domain).query(Boolean.class).single();
    }

    /** Records the pages of one (crawl, domain); a domain with no captures gets one DONE page 0 as a marker. */
    public void addPages(String crawl, String domain, int numPages) {
        if (numPages <= 0) {
            jdbc.sql("""
                            INSERT INTO discovery_pages (crawl, domain, page, status, tokens) VALUES (?, ?, 0, 'DONE', 0)
                            ON CONFLICT DO NOTHING
                            """).params(crawl, domain).update();
            return;
        }
        jdbc.sql("""
                        INSERT INTO discovery_pages (crawl, domain, page)
                        SELECT ?, ?, p FROM generate_series(0, ? - 1) p
                        ON CONFLICT DO NOTHING
                        """).params(crawl, domain, numPages).update();
    }

    /**
     * Pages still to read, interleaved so early pages of every domain come first: a --limit run then sees
     * tokens from all three ATSs instead of exhausting Greenhouse first.
     */
    public List<PageRef> pendingPages(int maxAttempts) {
        return jdbc.sql("""
                        SELECT crawl, domain, page FROM discovery_pages
                        WHERE status = 'PENDING' OR (status = 'FAILED' AND attempts < ?)
                        ORDER BY page, crawl DESC, domain
                        """)
                .param(maxAttempts)
                .query((rs, n) -> new PageRef(rs.getString(1), rs.getString(2), rs.getInt(3))).list();
    }

    /**
     * Index pages a crawl run would still read: unread, or failed with attempts left, for these query keys within the
     * latest {@code latestCrawls} crawls on record (the window a run reads).
     */
    public int crawlPagesLeft(int maxAttempts, java.util.Collection<String> domains, int latestCrawls) {
        if (domains.isEmpty()) return 0;
        return jdbc.sql("""
                        SELECT count(*) FROM discovery_pages
                        WHERE (status = 'PENDING' OR (status = 'FAILED' AND attempts < :max))
                          AND domain IN (:domains)
                          AND crawl IN (SELECT DISTINCT crawl FROM discovery_pages ORDER BY crawl DESC LIMIT :n)
                        """)
                .param("max", maxAttempts).param("domains", domains).param("n", latestCrawls)
                .query(Long.class).single().intValue();
    }

    public void pageDone(PageRef p, int tokens) {
        jdbc.sql("""
                        UPDATE discovery_pages SET status = 'DONE', tokens = ?, attempts = attempts + 1, error = NULL,
                            updated_at = now()
                        WHERE crawl = ? AND domain = ? AND page = ?
                        """).params(tokens, p.crawl(), p.domain(), p.page()).update();
    }

    public void pageFailed(PageRef p, String error) {
        jdbc.sql("""
                        UPDATE discovery_pages SET status = 'FAILED', attempts = attempts + 1, error = ?, updated_at = now()
                        WHERE crawl = ? AND domain = ? AND page = ?
                        """).params(truncate(error), p.crawl(), p.domain(), p.page()).update();
    }

    // ------------------------------------------------------------------ boards

    /** Inserts tokens not seen before; returns how many were new. Idempotent. */
    public int addTokens(SourceType ats, Collection<String> tokens, String crawl) {
        if (tokens.isEmpty()) return 0;
        int[][] counts = template.batchUpdate("""
                        INSERT INTO discovered_boards (ats, token, first_crawl) VALUES (?, ?, ?)
                        ON CONFLICT (ats, token) DO NOTHING
                        """, new ArrayList<>(tokens), 500,
                (ps, token) -> {
                    ps.setString(1, ats.name());
                    ps.setString(2, token);
                    ps.setString(3, crawl);
                });
        int inserted = 0;
        for (int[] batch : counts) for (int c : batch) inserted += Math.max(c, 0);
        return inserted;
    }

    /** Boards found by Phase 1b (Greenhouse, Lever, Ashby): the `discover` command handles only these. */
    static final List<String> PHASE_1B = List.of("GREENHOUSE", "LEVER", "ASHBY");

    public int countValidatable(int maxAttempts) {
        return countValidatable(maxAttempts, PHASE_1B);
    }

    public int countValidatable(int maxAttempts, Collection<String> types) {
        return jdbc.sql("""
                        SELECT count(*) FROM discovered_boards
                        WHERE (status = 'PENDING' OR (status = 'ERROR' AND attempts < :max)) AND ats IN (:types)
                        """).param("max", maxAttempts).param("types", types).query(Integer.class).single();
    }

    /** Boards to validate, round-robin across ATSs (so --limit samples all three), oldest first. */
    public List<Board> boardsToValidate(int limit, int maxAttempts) {
        return jdbc.sql("""
                        SELECT id, ats, token FROM (
                            SELECT id, ats, token, row_number() OVER (PARTITION BY ats ORDER BY id) AS rn
                            FROM discovered_boards
                            WHERE (status = 'PENDING' OR (status = 'ERROR' AND attempts < ?)) AND ats IN ('GREENHOUSE', 'LEVER', 'ASHBY')
                        ) b
                        ORDER BY rn, ats
                        LIMIT ?
                        """)
                .params(maxAttempts, limit)
                .query((rs, n) -> new Board(rs.getLong(1), SourceType.valueOf(rs.getString(2)), rs.getString(3)))
                .list();
    }

    public void validated(long boardId, BoardValidator.Result r) {
        jdbc.sql("""
                        UPDATE discovered_boards SET status = ?, job_count = ?, us_job_count = ?,
                            company_name = COALESCE(?, company_name), error = ?, attempts = attempts + 1,
                            validated_at = now()
                        WHERE id = ?
                        """)
                .params(r.status().name(), r.jobCount(), r.usJobCount(), r.companyName(), truncate(r.error()), boardId)
                .update();
    }

    public List<ValidBoard> validUnregistered() {
        return jdbc.sql("""
                        SELECT id, ats, token, company_name, us_job_count FROM discovered_boards
                        WHERE status = 'VALID' AND source_id IS NULL AND ats IN ('GREENHOUSE', 'LEVER', 'ASHBY') ORDER BY id
                        """)
                .query((rs, n) -> new ValidBoard(rs.getLong(1), SourceType.valueOf(rs.getString(2)), rs.getString(3),
                        rs.getString(4), (Integer) rs.getObject(5)))
                .list();
    }

    /**
     * Adds a valid board to the registry as a COLD source due now (its first poll is a baseline sync).
     * If the board is already registered (e.g. seeded), the existing source is linked instead.
     */
    @Transactional
    public Registration register(ValidBoard b) {
        return register(b, false);
    }

    /**
     * @param queued register as QUEUED (with the board's US job count as the estimate), so BaselineAdmission paces its
     *               first sync like an enterprise board's; else ACTIVE and due now (the {@code ./cya discover} way)
     */
    @Transactional
    public Registration register(ValidBoard b, boolean queued) {
        String key = BoardConfigs.sourceKey(b.ats(), b.token());
        Optional<Long> existing = jdbc.sql("SELECT id FROM company_sources WHERE source_key = ?").param(key)
                .query(Long.class).optional();
        boolean created = existing.isEmpty();
        long sourceId = existing.orElseGet(() -> {
            long companyId = jdbc.sql("""
                            INSERT INTO companies (name, domain, careers_url) VALUES (?, NULL, ?) RETURNING id
                            """)
                    .params(b.companyName() != null ? b.companyName() : BoardConfigs.humanize(b.token()),
                            BoardConfigs.boardUrl(b.ats(), b.token()))
                    .query(Long.class).single();
            return jdbc.sql("""
                            INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier,
                                                         next_poll_at, origin, status, us_jobs_estimate)
                            VALUES (?, ?, ?, CAST(? AS jsonb), 'COLD', now(), 'DISCOVERY', ?, ?)
                            RETURNING id
                            """)
                    .params(companyId, key, b.ats().name(), BoardConfigs.configJson(b.ats(), b.token()),
                            queued ? "QUEUED" : "ACTIVE", b.usJobs())
                    .query(Long.class).single();
        });
        jdbc.sql("UPDATE discovered_boards SET source_id = ? WHERE id = ?").params(sourceId, b.id()).update();
        return new Registration(sourceId, created);
    }

    /** Discovered sources that have never completed a sync (their first poll will be the baseline). */
    public List<Long> unsyncedDiscoveredSources() {
        return jdbc.sql("""
                        SELECT id FROM company_sources
                        WHERE origin = 'DISCOVERY' AND last_success_at IS NULL AND status IN ('ACTIVE', 'DEGRADED')
                          AND source_type IN ('GREENHOUSE', 'LEVER', 'ASHBY')
                        ORDER BY id
                        """).query(Long.class).list();
    }

    // ------------------------------------------------------------------ enterprise boards (Phase 5b)

    /** An enterprise board: {@code key} is its source key (or sfclassic:... for SuccessFactors classic sites). */
    public record EnterpriseBoard(long id, SourceType type, String key, String configJson) {}

    /** A validated board ready to register. */
    public record ValidEnterpriseBoard(long id, SourceType type, String key, String configJson, String companyName,
                                       String nameSource, Integer usJobs, String careersUrl) {}

    /** Inserts boards not seen before (by source key); returns how many were new. Idempotent. */
    public int addEnterpriseBoards(SourceType type, java.util.Map<String, String> configJsonByKey, String crawl) {
        if (configJsonByKey.isEmpty()) return 0;
        int[][] counts = template.batchUpdate("""
                        INSERT INTO discovered_boards (ats, token, first_crawl, config) VALUES (?, ?, ?, CAST(? AS jsonb))
                        ON CONFLICT (ats, token) DO NOTHING
                        """, new ArrayList<>(configJsonByKey.entrySet()), 500,
                (ps, e) -> {
                    ps.setString(1, type.name());
                    ps.setString(2, e.getKey());
                    ps.setString(3, crawl);
                    ps.setString(4, e.getValue());
                });
        int inserted = 0;
        for (int[] batch : counts) for (int c : batch) inserted += Math.max(c, 0);
        return inserted;
    }

    /** Enterprise boards to validate, round-robin across platforms (so --limit samples every platform). */
    public List<EnterpriseBoard> enterpriseBoardsToValidate(int limit, int maxAttempts, Collection<String> types) {
        return jdbc.sql("""
                        SELECT id, ats, token, config::text FROM (
                            SELECT id, ats, token, config, row_number() OVER (PARTITION BY ats ORDER BY id) AS rn
                            FROM discovered_boards
                            WHERE (status = 'PENDING' OR (status = 'ERROR' AND attempts < :max)) AND ats IN (:types)
                        ) b
                        ORDER BY rn, ats
                        LIMIT :limit
                        """)
                .param("max", maxAttempts).param("types", types).param("limit", limit)
                .query((rs, n) -> new EnterpriseBoard(rs.getLong(1), SourceType.valueOf(rs.getString(2)),
                        rs.getString(3), rs.getString(4)))
                .list();
    }

    public void validatedEnterprise(long id, String status, Integer jobCount, Integer usJobs, String name,
                                    String nameSource, String error, String configJson, long requests) {
        jdbc.sql("""
                        UPDATE discovered_boards SET status = :status, job_count = :jobs, us_job_count = :us,
                            company_name = COALESCE(:name, company_name), name_source = COALESCE(:nameSource, name_source),
                            error = :error, config = COALESCE(CAST(:config AS jsonb), config),
                            requests = coalesce(requests, 0) + :requests, attempts = attempts + 1, validated_at = now()
                        WHERE id = :id
                        """)
                .param("status", status).param("jobs", jobCount).param("us", usJobs).param("name", name)
                .param("nameSource", nameSource).param("error", truncate(error)).param("config", configJson)
                .param("requests", (int) requests).param("id", id)
                .update();
    }

    public List<ValidEnterpriseBoard> validEnterpriseUnregistered(Collection<String> types) {
        return jdbc.sql("""
                        SELECT id, ats, token, config::text, company_name, name_source, us_job_count
                        FROM discovered_boards
                        WHERE status = 'VALID' AND source_id IS NULL AND ats IN (:types) ORDER BY id
                        """)
                .param("types", types)
                .query((rs, n) -> new ValidEnterpriseBoard(rs.getLong(1), SourceType.valueOf(rs.getString(2)),
                        rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                        (Integer) rs.getObject(7), null))
                .list();
    }

    /**
     * Adds a valid enterprise board as a QUEUED COLD source: its first sync waits for BaselineAdmission. A board
     * whose source key is already registered (seeded or added by URL) is linked instead.
     */
    @Transactional
    public Registration registerQueued(ValidEnterpriseBoard b, String sourceKey, String careersUrl) {
        Optional<Long> existing = jdbc.sql("SELECT id FROM company_sources WHERE source_key = ?").param(sourceKey)
                .query(Long.class).optional();
        boolean created = existing.isEmpty();
        long sourceId = existing.orElseGet(() -> {
            long companyId = jdbc.sql("""
                            INSERT INTO companies (name, domain, careers_url, detected_platform, name_source)
                            VALUES (?, NULL, ?, ?, ?) RETURNING id
                            """)
                    .params(b.companyName(), careersUrl, b.type().name(), b.nameSource())
                    .query(Long.class).single();
            return jdbc.sql("""
                            INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier,
                                                         next_poll_at, origin, status, us_jobs_estimate)
                            VALUES (?, ?, ?, CAST(? AS jsonb), 'COLD', now(), 'DISCOVERY', 'QUEUED', ?)
                            RETURNING id
                            """)
                    .params(companyId, sourceKey, b.type().name(), b.configJson(), b.usJobs())
                    .query(Long.class).single();
        });
        jdbc.sql("UPDATE discovered_boards SET source_id = ? WHERE id = ?").params(sourceId, b.id()).update();
        return new Registration(sourceId, created);
    }

    /** Index query keys already searched for an enterprise query (for the report: Oracle suffixes). */
    public List<String> searchedQueries(String like) {
        return jdbc.sql("SELECT DISTINCT domain FROM discovery_pages WHERE domain LIKE ? ORDER BY 1").param(like)
                .query(String.class).list();
    }

    static String truncate(String s) {
        return s == null || s.length() <= 500 ? s : s.substring(0, 500);
    }
}
