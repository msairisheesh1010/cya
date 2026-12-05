package com.cya.polling;

import com.cya.config.DiscoveryProperties;
import com.cya.config.PollingProperties;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How many full syncs (daily FULL polls and first BASELINE syncs) may run at once per rate-limit group, so the
 * group stays under {@code cya.discovery.admission.max-utilization} (80%) of its limit.
 *
 * <p>A group is a platform with an aggregate limit (all {@code *.myworkdayjobs.com} tenants) or else one host (all
 * SmartRecruiters companies share {@code api.smartrecruiters.com}). Each full sync is paced at 80% of its own host's
 * limit ({@link RateLimitedHttp}), so the group can run {@code (80% x limit - regular polls' need) / pace} of them
 * at once; at least one, so closed jobs are still detected when the group is busy.
 */
@Component
public class FullSyncGate {

    /** One group's numbers (requests per second). */
    public record Capacity(String group, double limit, double steadyNeed, double fullNeed, double pace, int slots,
                           int runningFull, int runningBaseline) {
        public int running() {
            return runningFull + runningBaseline;
        }

        public int free() {
            return Math.max(0, slots - running());
        }
    }

    private final HostRateLimiter rateLimiter;
    private final PollCost cost;
    private final PollingProperties polling;
    private final double maxUtilization;
    private final Map<String, int[]> running = new ConcurrentHashMap<>(); // group -> {full, baseline}
    /** Share of a group's limit held by other work in this process (board validation): counted as steady load. */
    private final Map<String, Double> reserved = new ConcurrentHashMap<>();

    public FullSyncGate(HostRateLimiter rateLimiter, PollCost cost, PollingProperties polling,
                        DiscoveryProperties discovery) {
        this.rateLimiter = rateLimiter;
        this.cost = cost;
        this.polling = polling;
        this.maxUtilization = discovery.admission().maxUtilization();
    }

    /** The rate-limit group of a host: its platform suffix, else the host itself. */
    public String group(String host) {
        String platform = rateLimiter.platformFor(host);
        return platform != null ? platform : host;
    }

    public double groupLimit(String group) {
        var platform = rateLimiter.platformLimit(group);
        return platform != null ? platform.perSecond() : rateLimiter.limitFor(group).perSecond();
    }

    /** A full sync never runs slower than this share of its group's limit; less room than that = no first syncs. */
    public static final double MIN_PACE_SHARE = 0.1;

    /** Requests per second one full sync may use on this host: 80% of the host's limit. */
    public double hostPace(String host) {
        return maxUtilization * hostLimit(host);
    }

    private double hostLimit(String hostOrGroup) {
        return rateLimiter.limitFor(hostOrGroup.startsWith(".") ? "x" + hostOrGroup : hostOrGroup).perSecond();
    }

    /**
     * Share of its host's limit one full sync on this host may use: 80%, or less when the host is its own group
     * (SmartRecruiters, iCIMS) and regular polls already use part of the 80%; never under 10% of the limit.
     * Capped at 80%: a host with a lower limit than its platform's tenants would otherwise get a share above 1,
     * which turns pacing off.
     */
    public double share(String host) {
        return Math.min(maxUtilization, capacity(group(host)).pace() / hostLimit(host));
    }

    public double maxUtilization() {
        return maxUtilization;
    }

    public Capacity capacity(String group) {
        double steady = 0, full = 0;
        for (PollCost.SourceCost c : cost.all()) {
            if (!group.equals(c.platform() != null ? c.platform() : c.host())) continue;
            steady += c.steadyNeed(c.tier(), polling);
            full += c.need(c.tier(), polling, cost.details()) - c.steadyNeed(c.tier(), polling);
        }
        double limit = groupLimit(group);
        steady += reserved.getOrDefault(group, 0.0) * limit;
        double headroom = maxUtilization * limit - steady;
        // one-host groups: a full sync at 80% of the host would be the whole budget, so it takes what is left
        double pace = Math.min(hostPace(group), Math.max(headroom, MIN_PACE_SHARE * limit));
        int slots = Math.max(1, (int) Math.floor(headroom / pace + 1e-9));
        int[] r = running.getOrDefault(group, new int[2]);
        return new Capacity(group, limit, steady, full, pace, slots, r[0], r[1]);
    }

    /**
     * Reserves {@code share} of a group's limit for other work (validating discovered boards inside {@code run}) if it
     * fits next to regular polls and their full syncs within 80%. While held it counts as steady load, so first
     * syncs and full syncs get less room and the group as a whole stays under 80%.
     *
     * @return true if reserved; release it with {@link #release}
     */
    public synchronized boolean tryReserve(String group, double share) {
        var cap = capacity(group);
        // full and first syncs: their daily average, or what the running ones use right now if that is more
        double syncs = Math.max(cap.fullNeed(), cap.running() * cap.pace());
        if (cap.steadyNeed() + syncs + share * cap.limit() > maxUtilization * cap.limit() + 1e-9) return false;
        reserved.merge(group, share, Double::sum);
        return true;
    }

    /** Share of the group's limit reserved by other work right now (0 if none). */
    public double reservedShare(String group) {
        return reserved.getOrDefault(group, 0.0);
    }

    public synchronized void release(String group, double share) {
        reserved.computeIfPresent(group, (g, v) -> v - share > 1e-9 ? v - share : null);
    }

    /** Starts a daily full sync if the group has a free slot; false = do a regular poll now, full sync later. */
    public synchronized boolean tryStartFull(String host) {
        String g = group(host);
        if (capacity(g).free() <= 0) return false;
        running.computeIfAbsent(g, k -> new int[2])[0]++;
        return true;
    }

    /** A first sync always starts: BaselineAdmission already reserved its slot. */
    public synchronized void startBaseline(String host) {
        running.computeIfAbsent(group(host), k -> new int[2])[1]++;
    }

    public synchronized void finish(String host, boolean baseline) {
        int[] r = running.get(group(host));
        if (r != null) r[baseline ? 1 : 0] = Math.max(0, r[baseline ? 1 : 0] - 1);
    }
}
