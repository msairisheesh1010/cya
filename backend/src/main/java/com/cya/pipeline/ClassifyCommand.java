package com.cya.pipeline;

import com.cya.adapters.RawJob;
import com.cya.pipeline.classify.Classification;
import com.cya.pipeline.classify.JobClassifier;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.sql.Types;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * {@code classify [--all] [--report]}: classifies stored jobs from the database alone (title, description,
 * location and the ATS hints kept in source_hints), then prints a breakdown.
 * <ul>
 *   <li>default — only jobs never classified or classified by an older rules version (resumable)</li>
 *   <li>--all — every job again</li>
 *   <li>--report — print the report only</li>
 * </ul>
 * Rows that are or become IT are marked for the search indexer.
 */
@Component
public class ClassifyCommand {

    private static final Logger log = LoggerFactory.getLogger(ClassifyCommand.class);
    private static final int BATCH = 2000;
    private static final TypeReference<TreeMap<String, String>> HINTS = new TypeReference<>() {};

    private record Row(long id, String title, String description, String locationRaw, Map<String, String> hints) {}

    private record Classified(long id, Classification c) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate template;
    private final JobClassifier classifier;
    private final LocationParser locations;
    private final ObjectMapper json;
    private final PrintStream out = System.out;

    public ClassifyCommand(JdbcClient jdbc, JdbcTemplate template, JobClassifier classifier, LocationParser locations,
                           ObjectMapper json) {
        this.jdbc = jdbc;
        this.template = template;
        this.classifier = classifier;
        this.locations = locations;
        this.json = json;
    }

    public int run(String[] args) {
        boolean all = false, reportOnly = false;
        for (String a : args) {
            if (a.equals("--all")) all = true;
            else if (a.equals("--report")) reportOnly = true;
        }
        if (!reportOnly) classifyStored(all);
        report();
        return 0;
    }

    /** @return rows classified */
    public long classifyStored(boolean all) {
        int version = classifier.version();
        long total = jdbc.sql("SELECT count(*) FROM jobs WHERE ? OR classifier_version IS DISTINCT FROM ?")
                .params(all, version).query(Long.class).single();
        log.info("classify start rows={} version={} all={}", total, version, all);
        long t0 = System.nanoTime(), done = 0, lastId = 0, nextLog = 10_000;
        while (true) {
            List<Row> rows = jdbc.sql("""
                            SELECT id, title, description_text, location_raw, source_hints::text
                            FROM jobs
                            WHERE id > ? AND (? OR classifier_version IS DISTINCT FROM ?)
                            ORDER BY id LIMIT ?
                            """)
                    .params(lastId, all, version, BATCH)
                    .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            hints(rs.getString(5))))
                    .list();
            if (rows.isEmpty()) break;
            // CPU-bound regex work: spread the batch over the cores.
            List<Classified> results = rows.parallelStream().map(this::classify).toList();
            write(results, version);
            done += rows.size();
            lastId = rows.getLast().id();
            if (done >= nextLog || done == total) {
                double secs = Math.max(0.001, (System.nanoTime() - t0) / 1e9);
                log.info("classify progress {}/{} rate={}/s", done, total, Math.round(done / secs));
                nextLog += 10_000;
            }
        }
        out.printf("classified %d jobs in %s (classifier version %d)%n", done,
                elapsed(System.nanoTime() - t0), version);
        return done;
    }

    private Classified classify(Row r) {
        var h = r.hints();
        var loc = locations.parse(r.locationRaw(), new LocationParser.Hints(h.get(RawJob.Extra.COUNTRY),
                h.get(RawJob.Extra.REGION), h.get(RawJob.Extra.CITY), h.get(RawJob.Extra.LOCATION_FALLBACK)));
        return new Classified(r.id(), classifier.classify(new JobClassifier.Input(r.title(), r.description(),
                r.locationRaw(), loc.remote(), h)));
    }

    private void write(List<Classified> results, int version) {
        // index_dirty_at: a row that was IT (old is_it, as seen by SET) or is IT now must be (re)indexed.
        template.batchUpdate("""
                        UPDATE jobs SET
                            index_dirty_at = CASE WHEN coalesce(is_it, false) OR ? THEN now() ELSE index_dirty_at END,
                            is_it = ?, category = ?, subcategory = ?, level = ?, tech_tags = ?, work_mode = ?,
                            employment_type = ?, sponsorship = ?, salary_min = ?, salary_max = ?, salary_currency = ?,
                            salary_period = ?, salary_min_annual = ?, salary_max_annual = ?,
                            classifier_version = ?, classifier_rule = ?
                        WHERE id = ?
                        """,
                results, 500, (ps, r) -> {
                    Classification c = r.c();
                    var s = c.salary();
                    int i = 1;
                    ps.setBoolean(i++, c.it());
                    ps.setBoolean(i++, c.it());
                    ps.setString(i++, c.category());
                    ps.setString(i++, c.subcategory());
                    ps.setString(i++, c.level() == null ? null : c.level().name());
                    ps.setArray(i++, ps.getConnection().createArrayOf("text", c.techTags().toArray()));
                    ps.setString(i++, c.workMode().name());
                    ps.setString(i++, c.employmentType().name());
                    ps.setString(i++, c.sponsorship().name());
                    ps.setObject(i++, s == null ? null : s.min(), Types.NUMERIC);
                    ps.setObject(i++, s == null ? null : s.max(), Types.NUMERIC);
                    ps.setString(i++, s == null ? null : s.currency());
                    ps.setString(i++, s == null ? null : s.period().name());
                    ps.setObject(i++, s == null ? null : s.minAnnual(), Types.NUMERIC);
                    ps.setObject(i++, s == null ? null : s.maxAnnual(), Types.NUMERIC);
                    ps.setInt(i++, version);
                    ps.setString(i++, c.rule());
                    ps.setLong(i, r.id());
                });
    }

    // ------------------------------------------------------------------ report

    public void report() {
        out.println();
        out.println("==================== CLASSIFICATION REPORT (open jobs) ====================");
        long open = count("SELECT count(*) FROM jobs WHERE closed_at IS NULL");
        long it = count("SELECT count(*) FROM jobs WHERE closed_at IS NULL AND is_it");
        long nonIt = count("SELECT count(*) FROM jobs WHERE closed_at IS NULL AND is_it = false");
        long unclassified = open - it - nonIt;
        out.printf("%nTotal open jobs %,d   IT %,d (%s)   non-IT %,d (%s)   unclassified %,d%n",
                open, it, pct(it, open), nonIt, pct(nonIt, open), unclassified);

        out.println("\nIT jobs by category / subcategory");
        var cats = jdbc.sql("""
                        SELECT category, subcategory, count(*) FROM jobs
                        WHERE closed_at IS NULL AND is_it GROUP BY ROLLUP (category, subcategory)
                        ORDER BY category NULLS LAST, count(*) DESC
                        """)
                .query((rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getLong(3)}).list();
        // print categories by size, each with its subcategories
        var catTotals = cats.stream().filter(r -> r[0] != null && r[1] == null)
                .sorted((a, b) -> Long.compare((Long) b[2], (Long) a[2])).toList();
        for (Object[] c : catTotals) {
            out.printf("  %-46s %,8d  %6s%n", c[0], (Long) c[2], pct((Long) c[2], it));
            cats.stream().filter(r -> c[0].equals(r[0]) && r[1] != null)
                    .forEach(r -> out.printf("      %-42s %,8d%n", r[1], (Long) r[2]));
        }

        facet("Level (IT)", "coalesce(level, 'Not specified')", it);
        facet("Work mode (IT)", "work_mode", it);
        facet("Employment type (IT)", "employment_type", it);
        facet("Sponsorship (IT)", "sponsorship", it);
        facet("Location confidence (IT)", "location_confidence", it);
        facet("Salary (IT)", "coalesce(salary_period, 'none')", it);

        out.println("\nTop tech tags (IT)");
        jdbc.sql("""
                        SELECT tag, count(*) FROM jobs, unnest(tech_tags) tag
                        WHERE closed_at IS NULL AND is_it GROUP BY tag ORDER BY count(*) DESC LIMIT 25
                        """)
                .query((rs, n) -> String.format("%s %,d", rs.getString(1), rs.getLong(2))).list()
                .forEach(s -> out.println("  " + s));

        out.println("\nDeciding rules (top 15 IT, top 15 non-IT)");
        for (boolean isIt : new boolean[]{true, false}) {
            jdbc.sql("""
                            SELECT classifier_rule, count(*) FROM jobs WHERE closed_at IS NULL AND is_it = ?
                            GROUP BY classifier_rule ORDER BY count(*) DESC LIMIT 15
                            """)
                    .param(isIt)
                    .query((rs, n) -> String.format("  %-3s %-40s %,8d", isIt ? "IT" : "non", rs.getString(1),
                            rs.getLong(2)))
                    .list().forEach(out::println);
        }

        out.println("\nRandom IT titles per category (30 each) — check for false positives");
        for (Object[] c : catTotals) {
            out.printf("%n  [%s]%n", c[0]);
            jdbc.sql("""
                            SELECT title, coalesce(subcategory, '-'), coalesce(level, '-'), classifier_rule FROM jobs
                            WHERE closed_at IS NULL AND is_it AND category = ? ORDER BY random() LIMIT 30
                            """)
                    .param(c[0])
                    .query((rs, n) -> String.format("    %-70s | %s | %s | %s", truncate(rs.getString(1), 70),
                            rs.getString(2), rs.getString(3), rs.getString(4)))
                    .list().forEach(out::println);
        }

        out.println("\nRandom non-IT titles (30) — check for IT jobs wrongly excluded");
        jdbc.sql("""
                        SELECT title, classifier_rule FROM jobs WHERE closed_at IS NULL AND is_it = false
                        ORDER BY random() LIMIT 30
                        """)
                .query((rs, n) -> String.format("    %-70s | %s", truncate(rs.getString(1), 70), rs.getString(2)))
                .list().forEach(out::println);
        out.println("==========================================================================");
    }

    private void facet(String label, String expr, long total) {
        out.println("\n" + label);
        jdbc.sql("SELECT " + expr + ", count(*) FROM jobs WHERE closed_at IS NULL AND is_it GROUP BY 1 ORDER BY 2 DESC")
                .query((rs, n) -> String.format("  %-28s %,8d  %6s", rs.getString(1), rs.getLong(2),
                        pct(rs.getLong(2), total)))
                .list().forEach(out::println);
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private Map<String, String> hints(String text) {
        if (text == null) return Map.of();
        try {
            return json.readValue(text, HINTS);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String pct(long n, long total) {
        return total == 0 ? "-" : String.format("%.1f%%", 100.0 * n / total);
    }

    private static String truncate(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n - 1) + "…";
    }

    private static String elapsed(long nanos) {
        Duration d = Duration.ofNanos(nanos);
        return String.format("%dm%02ds", d.toMinutes(), d.toSecondsPart());
    }
}
