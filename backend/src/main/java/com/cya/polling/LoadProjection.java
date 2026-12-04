package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.registry.PollTier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Steady-state request rate per API host and per platform (all hosts under one suffix, e.g. every
 * *.myworkdayjobs.com tenant), compared with the configured rate limits. Used by the discover/resolve
 * reports, the admin stats endpoint and cost-aware tiering.
 *
 * <p>Need per source = steady requests per poll / tier interval + full-sync requests / full-sync interval
 * ({@link PollCost}): scoped HOT/WARM polls plus the amortized daily full sync. Baseline polls (with their detail
 * backlog) never count as steady state.
 */
@Component
public class LoadProjection {

    /** @param utilization need / limit (1.0 = exactly at the limit) */
    public record HostLoad(String host, int sources, double requestsPerPoll, double needPerSecond,
                           double limitPerSecond, double utilization) {}

    public record Projection(List<HostLoad> hosts, List<HostLoad> platforms) {}

    /** Below this many requests a measured average is just the burst, not a rate: not shown. */
    static final int MIN_SAMPLE = 10;

    private final HostRateLimiter rateLimiter;
    private final PollingProperties polling;
    private final PollCost cost;
    private final com.cya.config.DetailProperties details;

    public LoadProjection(HostRateLimiter rateLimiter, PollingProperties polling, PollCost cost,
                          com.cya.config.DetailProperties details) {
        this.rateLimiter = rateLimiter;
        this.polling = polling;
        this.cost = cost;
        this.details = details;
    }

    /** Per host only (kept for callers that predate platforms). */
    public List<HostLoad> project() {
        return projectAll().hosts();
    }

    public Projection projectAll() {
        return project(cost.all(), null);
    }

    /** Load of these sources, with tiers overridden by {@code tiers} where given (cost-aware tiering). */
    Projection project(List<PollCost.SourceCost> sources, Map<Long, PollTier> tiers) {
        Map<String, Acc> hosts = new TreeMap<>();
        Map<String, Acc> platforms = new TreeMap<>();
        for (var c : sources) {
            PollTier t = tiers == null ? c.tier() : tiers.getOrDefault(c.id(), c.tier());
            double need = c.need(t, polling, details);
            hosts.computeIfAbsent(c.host(), h -> new Acc()).add(c.steadyRequests(), need);
            if (c.platform() != null) platforms.computeIfAbsent(c.platform(), p -> new Acc()).add(c.steadyRequests(), need);
        }
        List<HostLoad> hostLoads = new ArrayList<>();
        hosts.forEach((host, acc) -> hostLoads.add(acc.toLoad(host, rateLimiter.limitFor(host).perSecond())));
        List<HostLoad> platformLoads = new ArrayList<>();
        platforms.forEach((p, acc) -> platformLoads.add(acc.toLoad("*" + p, rateLimiter.platformLimit(p).perSecond())));
        Comparator<HostLoad> busiest = Comparator.comparingDouble(HostLoad::utilization).reversed();
        hostLoads.sort(busiest);
        platformLoads.sort(busiest);
        return new Projection(hostLoads, platformLoads);
    }

    /** The load section of the discover and resolve reports: measured, then projected, per host and per platform. */
    public void print(java.io.PrintStream out) {
        out.println("Requests/sec per host and per platform");
        out.println("  measured in this run (rate-limiter grants):");
        var hosts = rateLimiter.stats();
        if (hosts.isEmpty()) out.println("    (no requests made)");
        hosts.forEach((h, s) -> out.printf("    %-40s requests=%-6d avg=%s  limit=%.2f/s%n", h, s.requests(),
                rate(s), s.limitPerSecond()));
        var platforms = rateLimiter.platformStats();
        if (!platforms.isEmpty()) out.println("  measured per platform (all tenants together):");
        platforms.forEach((p, s) -> out.printf("    %-40s requests=%-6d avg=%s  limit=%.2f/s%n", p, s.requests(),
                rate(s), s.limitPerSecond()));
        var projection = projectAll();
        out.println("  (avg shown from " + MIN_SAMPLE + " requests up: a couple of requests inside the burst are not a rate)");
        out.println("  projected steady state per host (steady requests/poll / tier interval + daily full sync):");
        projection.hosts().forEach(l -> printLoad(out, l));
        if (!projection.platforms().isEmpty()) out.println("  projected steady state per platform (all tenants together):");
        projection.platforms().forEach(l -> printLoad(out, l));
    }

    private static String rate(HostRateLimiter.HostStats s) {
        return s.requests() < MIN_SAMPLE ? "-     " : String.format("%.2f/s", s.perSecond());
    }

    private static void printLoad(java.io.PrintStream out, HostLoad l) {
        out.printf("    %-40s sources=%-4d req/poll=%-6.1f need=%.3f/s  limit=%.2f/s  utilization=%.0f%%%s%n",
                l.host(), l.sources(), l.requestsPerPoll(), l.needPerSecond(), l.limitPerSecond(), 100 * l.utilization(),
                l.utilization() > 1 ? "  <-- OVER LIMIT: polls will lag behind schedule"
                        : l.utilization() > 0.8 ? "  <-- above 80%: little headroom for retries and bursts" : "");
    }

    private static final class Acc {
        int sources;
        double requestsPerPoll;
        double need;

        void add(double requests, double perSecond) {
            sources++;
            requestsPerPoll += requests;
            need += perSecond;
        }

        void merge(Acc o) {
            sources += o.sources;
            requestsPerPoll += o.requestsPerPoll;
            need += o.need;
        }

        HostLoad toLoad(String name, double limit) {
            return new HostLoad(name, sources, sources == 0 ? 0 : requestsPerPoll / sources, need, limit, need / limit);
        }
    }
}
