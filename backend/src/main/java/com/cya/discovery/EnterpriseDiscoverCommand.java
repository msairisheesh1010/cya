package com.cya.discovery;

import com.cya.adapters.SourceType;
import com.cya.config.DiscoveryProperties;
import com.cya.polling.BaselineAdmission;
import com.cya.polling.LoadProjection;
import com.cya.polling.TierManager;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code discover-enterprise [--limit=N] [--crawls=N] [--only=WORKDAY,ORACLE] [--no-sync] [--sync-minutes=N]
 * [--skip-crawl] [--report]}
 * <ul>
 *   <li>--limit=N        validate at most N boards (round-robin across platforms); the crawl stops once N wait</li>
 *   <li>--only=...       these platforms only</li>
 *   <li>--no-sync        queue valid boards but start no first syncs</li>
 *   <li>--sync-minutes=N stop admitting first syncs after N minutes (default 120); `./cya run` continues</li>
 *   <li>--skip-crawl     validate / register / sync what earlier runs found</li>
 *   <li>--report         print the report and exit</li>
 * </ul>
 * Safe to stop and re-run at any time: all progress is in the database. If the Common Crawl index keeps failing
 * (3 requests in a row, each after its own retries with backoff), the crawl stops and says so.
 */
@Component
public class EnterpriseDiscoverCommand {

    private final EnterpriseDiscovery discovery;
    private final BaselineAdmission admission;
    private final LoadProjection load;
    private final TierManager tiers;
    private final DiscoveryRepository repo;
    private final DiscoveryProperties props;
    private final JdbcClient jdbc;
    private final PrintStream out = System.out;

    public EnterpriseDiscoverCommand(EnterpriseDiscovery discovery, BaselineAdmission admission,
                                     LoadProjection load, TierManager tiers, DiscoveryRepository repo,
                                     DiscoveryProperties props, JdbcClient jdbc) {
        this.discovery = discovery;
        this.admission = admission;
        this.load = load;
        this.tiers = tiers;
        this.repo = repo;
        this.props = props;
        this.jdbc = jdbc;
    }

    public int run(String[] args) throws Exception {
        Integer limit = null;
        int crawls = props.crawls();
        int syncMinutes = 120;
        boolean sync = true, crawl = true;
        Set<SourceType> only = null;
        for (String a : args) {
            if (a.startsWith("--limit=")) limit = Integer.parseInt(a.substring(8));
            else if (a.startsWith("--crawls=")) crawls = Integer.parseInt(a.substring(9));
            else if (a.startsWith("--sync-minutes=")) syncMinutes = Integer.parseInt(a.substring(15));
            else if (a.startsWith("--only=")) only = Arrays.stream(a.substring(7).split(","))
                    .map(t -> SourceType.valueOf(t.trim().toUpperCase())).collect(Collectors.toCollection(
                            () -> EnumSet.noneOf(SourceType.class)));
            else if (a.equals("--no-sync")) sync = false;
            else if (a.equals("--skip-crawl")) crawl = false;
            else if (a.equals("--report")) {
                report();
                return 0;
            } else if (a.equals("--rename-workday")) {
                renameWorkday();
                return 0;
            } else if (a.equals("--rename") || a.equals("--rename-preview")) {
                rename(a.equals("--rename"));
                return 0;
            }
        }
        long t0 = System.nanoTime();
        if (crawl) {
            var c = discovery.crawl(crawls, limit, only);
            out.printf("crawl: pages read=%d failed=%d new boards=%d (%s)%n", c.pagesRead(), c.pagesFailed(),
                    c.newBoards(), elapsed(t0));
            if (c.indexUnavailable()) {
                int waiting = repo.countValidatable(props.maxTokenAttempts(), EnterpriseDiscovery.TYPES);
                out.printf("%nCOMMON CRAWL INDEX UNAVAILABLE: %d index requests in a row failed, each after %d attempts "
                                + "with backoff. Last error: %s%n", EnterpriseDiscovery.MAX_CONSECUTIVE_INDEX_FAILURES,
                        props.maxPageAttempts(), c.error());
                if (waiting == 0) {
                    out.println("Nothing found yet to validate: stopping. Re-run later; progress is kept.");
                    return 3;
                }
                out.printf("Continuing with the %d boards found so far.%n", waiting);
            }
        }
        long t1 = System.nanoTime();
        var v = discovery.validate(limit, only);
        out.printf("validate: %d boards %s (%s)%n", v.validated(), v.byStatus(), elapsed(t1));
        var r = discovery.register();
        out.printf("register: %d queued for a first sync, %d already registered%n", r.queued(), r.linked());
        if (sync) {
            long t2 = System.nanoTime();
            var s = discovery.sync(Duration.ofMinutes(syncMinutes));
            out.printf("first syncs: %d polled, %d ok, %d failed (%s)%s%n", s.polled(), s.succeeded(), s.failed(),
                    elapsed(t2), s.stoppedBecause() == null ? "" : "; stopped: " + s.stoppedBecause());
        }
        out.printf("retier: %d sources changed tier%n", tiers.retier(null));
        out.printf("total time %s%n", elapsed(t0));
        report();
        return 0;
    }

    public void report() {
        out.println();
        out.println("================ ENTERPRISE DISCOVERY REPORT ================");
        out.println("Index queries searched (Common Crawl):");
        jdbc.sql("""
                        SELECT domain, count(DISTINCT crawl), count(*), count(*) FILTER (WHERE status = 'DONE'),
                               count(*) FILTER (WHERE status = 'FAILED')
                        FROM discovery_pages
                        WHERE domain NOT IN ('boards.greenhouse.io', 'job-boards.greenhouse.io', 'jobs.lever.co', 'jobs.ashbyhq.com')
                        GROUP BY 1 ORDER BY 1
                        """)
                .query((rs, n) -> String.format("  %-62s crawls=%d pages=%d read=%d failed=%d", rs.getString(1),
                        rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5)))
                .list().forEach(out::println);

        out.println();
        out.println("Boards by platform (found -> validation outcome; US = US jobs of VALID boards, from probes)");
        out.printf("  %-16s %7s %7s %7s %6s %6s %8s %8s %6s %6s %9s%n", "platform", "found", "pending", "valid",
                "no-US", "empty", "notFound", "robots", "unsup", "error", "US jobs");
        jdbc.sql("""
                        SELECT ats, count(*),
                               count(*) FILTER (WHERE status = 'PENDING'), count(*) FILTER (WHERE status = 'VALID'),
                               count(*) FILTER (WHERE status = 'NO_US'), count(*) FILTER (WHERE status = 'EMPTY'),
                               count(*) FILTER (WHERE status = 'NOT_FOUND'), count(*) FILTER (WHERE status = 'BLOCKED_ROBOTS'),
                               count(*) FILTER (WHERE status = 'UNSUPPORTED'), count(*) FILTER (WHERE status = 'ERROR'),
                               coalesce(sum(us_job_count) FILTER (WHERE status = 'VALID'), 0)
                        FROM discovered_boards WHERE ats IN (:types) GROUP BY 1 ORDER BY 2 DESC
                        """).param("types", EnterpriseDiscovery.TYPES)
                .query((rs, n) -> String.format("  %-16s %7d %7d %7d %6d %6d %8d %8d %6d %6d %9d", rs.getString(1),
                        rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getInt(8),
                        rs.getInt(9), rs.getInt(10), rs.getLong(11)))
                .list().forEach(out::println);

        out.println();
        out.println("Failures by reason");
        jdbc.sql("""
                        SELECT ats, status, regexp_replace(left(coalesce(error, '-'), 90), '[0-9]{3,}', 'N', 'g') AS reason,
                               count(*)
                        FROM discovered_boards
                        WHERE ats IN (:types) AND status IN ('ERROR', 'NOT_FOUND', 'BLOCKED_ROBOTS', 'UNSUPPORTED')
                        GROUP BY 1, 2, 3 ORDER BY 4 DESC LIMIT 25
                        """).param("types", EnterpriseDiscovery.TYPES)
                .query((rs, n) -> String.format("  %5d  %-15s %-15s %s", rs.getInt(4), rs.getString(1), rs.getString(2),
                        rs.getString(3)))
                .list().forEach(out::println);

        out.println();
        out.println("Company names (20 examples: name <- source, platform id)");
        jdbc.sql("""
                        SELECT c.name, c.name_source, s.source_key FROM companies c JOIN company_sources s ON s.company_id = c.id
                        WHERE s.origin = 'DISCOVERY' AND s.source_type IN (:types) AND c.name_source IS NOT NULL
                        ORDER BY (c.name_source = 'tenant'), md5(s.source_key) LIMIT 20
                        """).param("types", EnterpriseDiscovery.TYPES)
                .query((rs, n) -> String.format("  %-40s <- %-11s %s", rs.getString(1), rs.getString(2), rs.getString(3)))
                .list().forEach(out::println);
        jdbc.sql("""
                        SELECT string_agg(src || '=' || n, ' ' ORDER BY n DESC) FROM (
                          SELECT coalesce(c.name_source, '?') AS src, count(*) AS n
                          FROM companies c JOIN company_sources s ON s.company_id = c.id
                          WHERE s.origin = 'DISCOVERY' AND s.source_type IN (:types) GROUP BY 1) x
                        """).param("types", EnterpriseDiscovery.TYPES).query(String.class).optional()
                .ifPresent(x -> out.println("  name sources: " + x));

        out.println();
        out.println("Discovered sources by platform and tier (open US / IT jobs)");
        out.printf("  %-16s %7s %6s %6s %6s %7s %7s %8s %8s%n", "platform", "queued", "HOT", "WARM", "COLD", "synced",
                "broken", "openUS", "openIT");
        jdbc.sql("""
                        SELECT s.source_type,
                               count(*) FILTER (WHERE s.status = 'QUEUED'),
                               count(*) FILTER (WHERE s.status <> 'QUEUED' AND s.poll_tier = 'HOT'),
                               count(*) FILTER (WHERE s.status <> 'QUEUED' AND s.poll_tier = 'WARM'),
                               count(*) FILTER (WHERE s.status <> 'QUEUED' AND s.poll_tier = 'COLD'),
                               count(*) FILTER (WHERE s.last_success_at IS NOT NULL),
                               count(*) FILTER (WHERE s.status IN ('BROKEN', 'DEGRADED')),
                               coalesce(sum(j.us), 0), coalesce(sum(j.it), 0)
                        FROM company_sources s
                        LEFT JOIN (SELECT source_id, count(*) AS us, count(*) FILTER (WHERE is_it) AS it FROM jobs
                                   WHERE closed_at IS NULL GROUP BY 1) j ON j.source_id = s.id
                        WHERE s.origin = 'DISCOVERY' AND s.source_type IN (:types) AND s.status <> 'DISABLED'
                        GROUP BY 1 ORDER BY 1
                        """).param("types", EnterpriseDiscovery.TYPES)
                .query((rs, n) -> String.format("  %-16s %7d %6d %6d %6d %7d %7d %8d %8d", rs.getString(1), rs.getInt(2),
                        rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getLong(8), rs.getLong(9)))
                .list().forEach(out::println);

        out.println();
        out.println("First-sync admission (per rate-limit group; requests/s; slots = full syncs at once within 80%)");
        var plans = admission.plan();
        if (plans.isEmpty()) out.println("  nothing queued");
        for (var p : plans) {
            var c = p.capacity();
            out.printf("  %-28s queued=%-5d running=%d/%d slots  regular=%.2f/s full=%.2f/s limit=%.1f/s  "
                            + "lastHour=%d admitted, %d of %.0f requests  next=%d%s%n", p.group(), p.queued(), c.running(),
                    c.slots(), c.steadyNeed(), c.fullNeed(), c.limit(), p.admittedLastHour(), p.reservedLastHour(),
                    p.budgetPerHour(), p.admit().size(), p.limitedBy() == null ? "" : "  (limited by " + p.limitedBy() + ")");
        }

        out.println();
        load.print(out);
        out.println("=============================================================");
    }

    private static String elapsed(long t0) {
        Duration d = Duration.ofNanos(System.nanoTime() - t0);
        return String.format("%dm%02ds", d.toMinutes(), d.toSecondsPart());
    }

    /**
     * Cleans every stored company name again with today's {@link CompanyNames} rules, by its name source (no
     * network). Renamed companies' jobs are marked for the search index; a running server applies them.
     */
    void rename(boolean apply) {
        record Change(long id, String source, String before, String after) {}
        List<Change> changes = jdbc.sql("SELECT id, name, name_source FROM companies ORDER BY id")
                .query((rs, n) -> {
                    String before = rs.getString(2), source = rs.getString(3);
                    String after = CompanyNames.recleaned(before, source);
                    return after.equals(before) ? null : new Change(rs.getLong(1), source, before, after);
                }).list().stream().filter(java.util.Objects::nonNull).toList();
        int total = jdbc.sql("SELECT count(*) FROM companies").query(Integer.class).single();
        out.printf("company names: %d of %d change (%s)%n", changes.size(), total, apply ? "applied" : "preview");
        Map<String, Long> bySource = changes.stream().collect(Collectors.groupingBy(
                c -> c.source() == null ? "(none: seed / Phase 1b)" : c.source(), java.util.TreeMap::new,
                Collectors.counting()));
        bySource.forEach((k, v) -> out.printf("  %-26s %d%n", k, v));
        // examples: a couple from each source first, so every rule shows
        List<Change> examples = new java.util.ArrayList<>();
        Map<String, Integer> taken = new java.util.HashMap<>();
        for (Change c : changes) {
            if (examples.size() < 10 && taken.merge(String.valueOf(c.source()), 1, Integer::sum) <= 2) examples.add(c);
        }
        for (Change c : changes) {
            if (examples.size() >= 10) break;
            if (!examples.contains(c)) examples.add(c);
        }
        out.println("examples (before -> after, source):");
        examples.forEach(c -> out.printf("  %-45s -> %-30s %s%n", c.before(), c.after(), c.source()));
        if (!apply) {
            out.println("all changes:");
            changes.forEach(c -> out.printf("  %d\t%s\t%s\t%s%n", c.id(), c.source(), c.before(), c.after()));
            return;
        }
        for (Change c : changes) {
            jdbc.sql("UPDATE companies SET name = ? WHERE id = ?").params(c.after(), c.id()).update();
            jdbc.sql("""
                            UPDATE discovered_boards SET company_name = ?
                            WHERE company_name = ? AND token IN (SELECT source_key FROM company_sources WHERE company_id = ?)
                            """).params(c.after(), c.before(), c.id()).update();
            jdbc.sql("UPDATE jobs SET index_dirty_at = now() WHERE company_id = ? AND is_it").params(c.id()).update();
        }
    }

    /** Re-names the VALID Workday boards with the shared-hiring-organization rule (network, paced at 80%). */
    void renameWorkday() {
        record Board(String token, String config, String before, String source) {}
        List<Board> boards = jdbc.sql("""
                        SELECT token, config::text, company_name, name_source FROM discovered_boards
                        WHERE ats = 'WORKDAY' AND status = 'VALID' ORDER BY token
                        """).query((rs, n) -> new Board(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4))).list();
        var pacer = discovery.pacer();
        out.printf("Workday boards: %d%n", boards.size());
        for (Board b : boards) {
            var named = discovery.workdayName(b.config(), pacer);
            if (named == null) {
                out.printf("  %-42s %-45s -> (no answer: unchanged)%n", b.token(), b.before());
                continue;
            }
            out.printf("  %-42s %-45s -> %-30s %s%n", b.token(), b.before() + " (" + b.source() + ")", named.name(),
                    named.source());
            if (named.name().equals(b.before()) && named.source().equals(b.source())) continue;
            jdbc.sql("UPDATE discovered_boards SET company_name = ?, name_source = ? WHERE token = ?")
                    .params(named.name(), named.source(), b.token()).update();
            // the company, unless it is a seed company (no name source) this board was linked to
            jdbc.sql("""
                            UPDATE companies SET name = ?, name_source = ?
                            WHERE name_source IS NOT NULL
                              AND id = (SELECT company_id FROM company_sources WHERE source_key = ?)
                            """).params(named.name(), named.source(), b.token()).update();
            jdbc.sql("""
                            UPDATE jobs SET index_dirty_at = now()
                            WHERE is_it AND company_id = (SELECT company_id FROM company_sources WHERE source_key = ?)
                            """).params(b.token()).update();
        }
    }
}
