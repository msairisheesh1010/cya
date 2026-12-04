package com.cya.discovery;

import com.cya.discovery.CompanyResolver.Resolution;
import com.cya.polling.LoadProjection;
import com.cya.polling.PollOutcome;
import com.cya.polling.PollWorker;
import com.cya.polling.TierManager;
import com.cya.registry.CompanySource;
import com.cya.registry.PollTier;
import com.cya.registry.SourceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * {@code resolve [--candidates=path] [--write=path] [--no-browser] [--no-sync] [--repoll] [--full] [--report] [--only=name]}
 * <ul>
 *   <li>Fingerprints and probes every careers URL of the candidates file (default
 *       classpath:seed/enterprise-candidates.yml), one company at a time, and registers it (origin SEED).</li>
 *   <li>--write=path   writes the outcome as a seed file (resolved type/config, or the detected platform)</li>
 *   <li>then runs the baseline poll of every new enterprise source (unless --no-sync)</li>
 *   <li>--repoll       skip resolving; poll the resolved enterprise sources again (finds the new jobs
 *                      posted since the baseline)</li>
 *   <li>--full         skip resolving; run a full sync of every resolved enterprise source now (reads every job
 *                      family, learns the IT scopes, closes jobs), then re-tier</li>
 *   <li>--report       print the report only</li>
 * </ul>
 */
@Component
public class ResolveCommand {

    record Candidate(String name, String domain, String careersUrl, String hqState, String industry) {}

    record CandidateFile(List<Candidate> companies) {}

    private final CompanyResolver resolver;
    private final SourceRepository sources;
    private final PollWorker worker;
    private final LoadProjection load;
    private final TierManager tiers;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final PrintStream out = System.out;

    public ResolveCommand(CompanyResolver resolver, SourceRepository sources, PollWorker worker, LoadProjection load,
                          TierManager tiers, JdbcClient jdbc, ObjectMapper json) {
        this.tiers = tiers;
        this.resolver = resolver;
        this.sources = sources;
        this.worker = worker;
        this.load = load;
        this.jdbc = jdbc;
        this.json = json;
    }

    public int run(String[] args) throws Exception {
        String candidates = "classpath:seed/enterprise-candidates.yml";
        String write = null, only = null;
        boolean browser = true, sync = true, repoll = false, full = false, reportOnly = false;
        for (String a : args) {
            if (a.startsWith("--candidates=")) candidates = a.substring(13);
            else if (a.startsWith("--write=")) write = a.substring(8);
            else if (a.startsWith("--only=")) only = a.substring(7).toLowerCase();
            else if (a.equals("--no-browser")) browser = false;
            else if (a.equals("--no-sync")) sync = false;
            else if (a.equals("--repoll")) repoll = true;
            else if (a.equals("--full")) full = true;
            else if (a.equals("--report")) reportOnly = true;
        }
        if (reportOnly) {
            report();
            return 0;
        }
        if (full || repoll) {
            List<Long> ids = enterpriseSourceIds(false);
            // A full sync is due when last_full_sync_at is older than the interval: clearing it forces one.
            if (full) jdbc.sql("UPDATE company_sources SET last_full_sync_at = NULL WHERE id IN (:ids)").param("ids", ids).update();
            poll(ids, full ? "full sync" : "repoll");
            out.printf("re-tiered %d sources (activity, then cost: every host and platform <= 80%%)%n", tiers.retier(null));
            report();
            return 0;
        }

        List<Candidate> list;
        try (InputStream in = new DefaultResourceLoader().getResource(candidates).getInputStream()) {
            list = new ObjectMapper(new YAMLFactory()).readValue(in, CandidateFile.class).companies();
        }
        List<Resolution> results = new ArrayList<>();
        String filter = only;
        long n = list.stream().filter(c -> filter == null || c.name().toLowerCase().contains(filter)).count();
        out.printf("resolving %d careers URLs (browser fallback %s)%n", n, browser ? "on" : "off");
        for (Candidate c : list) {
            if (only != null && !c.name().toLowerCase().contains(only)) continue;
            long t0 = System.nanoTime();
            Resolution r;
            try {
                r = resolver.add(new CompanyResolver.Request(c.careersUrl(), c.name(), c.domain(), PollTier.WARM, "SEED"),
                        browser);
            } catch (RuntimeException e) {
                out.printf("  %-24s ERROR %s%n", c.name(), e);
                continue;
            }
            results.add(r);
            out.printf("  %-24s %-11s %-16s %-44s %s (%.0fs)%n", c.name(), r.outcome(),
                    r.detection().platform() == null ? "-" : r.detection().platform().name(),
                    r.sourceKey() == null ? "" : r.sourceKey(), r.detail() == null ? "" : r.detail(),
                    (System.nanoTime() - t0) / 1e9);
        }
        if (write != null) writeSeed(Path.of(write), list);
        if (sync) {
            poll(enterpriseSourceIds(true), "baseline");
            tiers.retier(null);
        }
        report();
        return 0;
    }

    /** Enterprise sources (resolved from a careers URL); with {@code unsynced}, only those never polled. */
    private List<Long> enterpriseSourceIds(boolean unsynced) {
        return jdbc.sql("""
                        SELECT s.id FROM company_sources s JOIN companies c ON c.id = s.company_id
                        WHERE c.resolve_status = 'RESOLVED' AND s.status IN ('ACTIVE', 'DEGRADED')
                          AND (NOT :unsynced OR s.last_success_at IS NULL)
                        ORDER BY s.id
                        """).param("unsynced", unsynced).query(Long.class).list();
    }

    /** Polls sources concurrently; per-host and per-platform rate limits keep it polite. */
    private void poll(List<Long> ids, String label) throws InterruptedException {
        List<CompanySource> todo = sources.findByIds(ids);
        out.printf("%s: polling %d sources%n", label, todo.size());
        var slots = new Semaphore(16);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (CompanySource s : todo) {
                slots.acquire();
                executor.submit(() -> {
                    try {
                        PollOutcome o = worker.poll(s, false);
                        var p = o.pipeline();
                        synchronized (out) {
                            out.printf("  %-24s %-10s %-8s listed=%-6s us=%-6s new=%-5s %s%s (%.0fs)%n", s.companyName(),
                                    s.type(), o.kind(), p == null ? "-" : p.listed(), p == null ? "-" : p.usJobs(),
                                    p == null ? "-" : p.newJobs(),
                                    o.details() == null ? "" : "details=" + o.details() + " ",
                                    o.error() == null ? "" : "error=" + o.error(), o.durationMs() / 1e3);
                        }
                    } finally {
                        slots.release();
                    }
                });
            }
        }
    }

    /**
     * Writes every candidate with its stored resolve result (not just this run's), so `--only=x --write=...`
     * refreshes one company without dropping the others.
     */
    private void writeSeed(Path path, List<Candidate> candidates) throws Exception {
        ObjectNode root = json.createObjectNode();
        ArrayNode companies = root.putArray("companies");
        for (Candidate c : candidates) {
            var row = jdbc.sql("""
                            SELECT c.detected_platform, c.resolve_status, c.resolve_detail, s.source_type, s.config::text
                            FROM companies c
                            LEFT JOIN LATERAL (SELECT * FROM company_sources cs WHERE cs.company_id = c.id
                                               ORDER BY cs.id LIMIT 1) s ON true
                            WHERE c.domain = ?
                            """).param(c.domain().toLowerCase()).query().listOfRows();
            if (row.isEmpty() || row.getFirst().get("resolve_status") == null) continue;
            Map<String, Object> r = row.getFirst();
            ObjectNode n = companies.addObject();
            n.put("name", c.name()).put("domain", c.domain()).put("careersUrl", c.careersUrl())
                    .put("hqState", c.hqState()).put("industry", c.industry()).put("tier", "WARM")
                    .put("platform", (String) r.get("detected_platform"))
                    .put("resolveStatus", (String) r.get("resolve_status"))
                    .put("resolveDetail", (String) r.get("resolve_detail"));
            ArrayNode src = n.putArray("sources");
            if ("RESOLVED".equals(r.get("resolve_status")) && r.get("source_type") != null) {
                src.addObject().put("type", (String) r.get("source_type"))
                        .set("config", json.readTree(String.valueOf(r.get("config"))));
            }
        }
        var yaml = new ObjectMapper(new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES));
        String header = """
                # Enterprise employers, written by `./cya resolve --write=...` on %s from seed/enterprise-candidates.yml.
                # resolveStatus RESOLVED: polled through the detected platform (sources). UNSUPPORTED: platform detected,
                # no adapter yet. UNRESOLVED / ERROR: nothing pollable found. The last three are Phase 6 candidates.
                # Loaded at startup by SeedLoader (no network); re-run the command to refresh.
                """.formatted(LocalDate.now());
        Files.writeString(path, header + yaml.writeValueAsString(root));
        out.printf("wrote %s (%d companies)%n", path, companies.size());
    }

    // ------------------------------------------------------------------ report

    public void report() {
        out.println();
        out.println("==================== ENTERPRISE RESOLVE REPORT ====================");
        out.println("Companies by outcome and platform");
        jdbc.sql("""
                        SELECT resolve_status, coalesce(detected_platform, '-'), count(*),
                               string_agg(name, ', ' ORDER BY name)
                        FROM companies WHERE resolve_status IS NOT NULL GROUP BY 1, 2 ORDER BY 1, 3 DESC
                        """)
                .query((rs, n) -> String.format("  %-11s %-16s %3d  %s", rs.getString(1), rs.getString(2), rs.getInt(3),
                        rs.getString(4)))
                .list().forEach(out::println);

        out.println();
        out.println("Resolved companies: jobs (open; US only; IT = classified IT; new = posted after the baseline)");
        out.println("  (steady = median requests of a HOT/WARM/COLD poll, SCOPED to IT families where learned; full = daily full sync)");
        out.printf("  %-24s %-15s %-40s %7s %7s %7s %6s %-5s %7s %7s%n", "company", "type", "source", "listed", "openUS",
                "openIT", "newIT", "tier", "steady", "full");
        jdbc.sql("""
                        SELECT c.name, s.source_type, s.source_key, s.last_job_count,
                               count(j.id) FILTER (WHERE j.closed_at IS NULL),
                               count(j.id) FILTER (WHERE j.closed_at IS NULL AND j.is_it),
                               count(j.id) FILTER (WHERE j.is_it AND NOT j.baseline),
                               (SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY requests) FROM poll_runs r
                                WHERE r.source_id = s.id AND r.requests IS NOT NULL AND r.poll_kind IN ('SCOPED', 'REGULAR')),
                               s.status, s.last_error, s.poll_tier,
                               (SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY requests) FROM poll_runs r
                                WHERE r.source_id = s.id AND r.requests IS NOT NULL AND r.poll_kind IN ('FULL', 'BASELINE')),
                               s.it_scope IS NOT NULL
                        FROM companies c JOIN company_sources s ON s.company_id = c.id
                        LEFT JOIN jobs j ON j.source_id = s.id
                        WHERE c.resolve_status = 'RESOLVED'
                        GROUP BY c.name, s.id ORDER BY s.source_type, c.name
                        """)
                .query((rs, n) -> String.format("  %-24s %-15s %-40s %7s %7d %7d %6d %-5s %7s %7s%s", rs.getString(1),
                        rs.getString(2), rs.getString(3), rs.getObject(4) == null ? "-" : rs.getInt(4), rs.getLong(5),
                        rs.getLong(6), rs.getLong(7), rs.getString(11),
                        (rs.getObject(8) == null ? "-" : String.format("%.0f", rs.getDouble(8))) + (rs.getBoolean(13) ? "s" : ""),
                        rs.getObject(12) == null ? "-" : String.format("%.0f", rs.getDouble(12)),
                        "ACTIVE".equals(rs.getString(9)) ? "" : "  [" + rs.getString(9) + ": " + rs.getString(10) + "]"))
                .list().forEach(out::println);
        jdbc.sql("""
                        SELECT count(DISTINCT c.id), count(j.id) FILTER (WHERE j.closed_at IS NULL),
                               count(j.id) FILTER (WHERE j.closed_at IS NULL AND j.is_it),
                               count(j.id) FILTER (WHERE j.is_it AND NOT j.baseline)
                        FROM companies c JOIN company_sources s ON s.company_id = c.id
                        LEFT JOIN jobs j ON j.source_id = s.id WHERE c.resolve_status = 'RESOLVED'
                        """)
                .query((rs, n) -> String.format("  TOTAL: %d companies, %d open US jobs, %d open US IT jobs, %d new IT jobs "
                        + "since the baseline", rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
                .list().forEach(out::println);

        out.println("  (s = scoped to the learned IT families)");

        out.println();
        out.println("IT scopes (learned on full syncs; HOT/WARM polls query only these families)");
        jdbc.sql("""
                        SELECT c.name, s.it_scope FROM companies c JOIN company_sources s ON s.company_id = c.id
                        WHERE c.resolve_status = 'RESOLVED' AND s.it_scope IS NOT NULL ORDER BY c.name
                        """)
                .query((rs, n) -> {
                    JsonNode sc;
                    try {
                        sc = json.readTree(rs.getString(2));
                    } catch (Exception e) {
                        return "  " + rs.getString(1) + ": unreadable scope";
                    }
                    List<String> it = new ArrayList<>(), unmapped = new ArrayList<>();
                    sc.path("families").forEach(f -> {
                        if ("IT".equals(f.path("verdict").asText())) it.add(f.path("name").asText());
                        if ("UNMAPPED".equals(f.path("nameVerdict").asText())) unmapped.add(f.path("name").asText());
                    });
                    return String.format("  %-24s %s %d/%d families, recall %.1f%% (%d of %d IT jobs), lists %d of %d jobs%n"
                                    + "      IT: %s%s", rs.getString(1), sc.path("facet").asText(), it.size(),
                            sc.path("families").size(), 100 * sc.path("recall").asDouble(), sc.path("itJobsInScope").asInt(),
                            sc.path("itJobs").asInt(), sc.path("scopedListed").asInt(), sc.path("listed").asInt(),
                            String.join(", ", it), unmapped.isEmpty() ? "" : "\n      unmapped names: " + String.join(", ", unmapped));
                }).list().forEach(out::println);
        jdbc.sql("""
                        SELECT string_agg(c.name, ', ' ORDER BY c.name) FROM companies c JOIN company_sources s ON s.company_id = c.id
                        WHERE c.resolve_status = 'RESOLVED' AND s.it_scope IS NULL
                        """).query(String.class).optional()
                .ifPresent(names -> out.println("  no scope (no usable family facet, or not Workday): " + names
                        + " -> cost-aware tiering"));

        out.println();
        out.println("Not pollable yet (Phase 6 candidates)");
        jdbc.sql("""
                        SELECT name, resolve_status, coalesce(detected_platform, '-'), careers_url, resolve_detail
                        FROM companies WHERE resolve_status IN ('UNSUPPORTED', 'UNRESOLVED', 'ERROR')
                        ORDER BY resolve_status, detected_platform NULLS LAST, name
                        """)
                .query((rs, n) -> String.format("  %-24s %-11s %-15s %-50s %s", rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5)))
                .list().forEach(out::println);

        out.println();
        load.print(out);
        out.println("===================================================================");
    }
}
