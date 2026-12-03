package com.cya.discovery;

import com.cya.config.DiscoveryProperties;
import com.cya.polling.TierManager;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.time.Duration;

/**
 * {@code discover [--limit=N] [--crawls=N] [--no-sync] [--skip-crawl] [--retier] [--report]}
 * <ul>
 *   <li>--limit=N    validate at most N boards this run (round-robin across ATSs); crawling stops once N
 *                    tokens are queued. Without it everything pending is processed.</li>
 *   <li>--crawls=N   read the newest N Common Crawl crawls (default cya.discovery.crawls)</li>
 *   <li>--no-sync    register valid boards but skip their first (baseline) poll</li>
 *   <li>--skip-crawl only validate / register / sync what earlier runs found</li>
 *   <li>--retier     re-apply the tier rule to every synced source, print the report and exit (no network)</li>
 *   <li>--report     print the report and exit</li>
 * </ul>
 * Safe to stop at any time and re-run: all progress is in the database.
 */
@Component
public class DiscoverCommand {

    private final CommonCrawlDiscovery discovery;
    private final DiscoveryReport report;
    private final TierManager tiers;
    private final DiscoveryProperties props;
    private final PrintStream out = System.out;

    public DiscoverCommand(CommonCrawlDiscovery discovery, DiscoveryReport report, TierManager tiers,
                           DiscoveryProperties props) {
        this.discovery = discovery;
        this.report = report;
        this.tiers = tiers;
        this.props = props;
    }

    public int run(String[] args) throws Exception {
        Integer limit = null;
        int crawls = props.crawls();
        boolean sync = true, crawl = true, reportOnly = false, retierOnly = false;
        for (String a : args) {
            if (a.startsWith("--limit=")) limit = Integer.parseInt(a.substring(8));
            else if (a.startsWith("--crawls=")) crawls = Integer.parseInt(a.substring(9));
            else if (a.equals("--no-sync")) sync = false;
            else if (a.equals("--skip-crawl")) crawl = false;
            else if (a.equals("--report")) reportOnly = true;
            else if (a.equals("--retier")) retierOnly = true;
        }
        if (retierOnly) {
            out.printf("retier: %d sources changed tier%n", tiers.retier(null));
            report.print(out);
            return 0;
        }
        if (reportOnly) {
            report.print(out);
            return 0;
        }

        long t0 = System.nanoTime();
        if (crawl) {
            var c = discovery.crawl(crawls, limit);
            out.printf("crawl: pages read=%d failed=%d new tokens=%d (%s)%n", c.pagesRead(), c.pagesFailed(),
                    c.newTokens(), elapsed(t0));
        }
        long t1 = System.nanoTime();
        var v = discovery.validate(limit);
        out.printf("validate: %d boards %s (%s)%n", v.validated(), v.byStatus(), elapsed(t1));

        var r = discovery.register();
        out.printf("register: %d new sources, %d already registered%n", r.created(), r.linked());

        if (sync) {
            long t2 = System.nanoTime();
            var s = discovery.sync();
            out.printf("sync: %d polled, %d ok, %d failed, %d US jobs stored (%s)%n", s.polled(), s.succeeded(),
                    s.failed(), s.usJobs(), elapsed(t2));
        }
        // Apply the tier rule to every synced source (discovered ones were tiered as they synced).
        int changed = tiers.retier(null);
        out.printf("retier: %d sources changed tier%n", changed);
        out.printf("total time %s%n", elapsed(t0));

        report.print(out);
        return 0;
    }

    private static String elapsed(long t0) {
        Duration d = Duration.ofNanos(System.nanoTime() - t0);
        return String.format("%dm%02ds", d.toMinutes(), d.toSecondsPart());
    }
}
