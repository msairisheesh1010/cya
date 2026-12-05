package com.cya.polling;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.SourceType;
import com.cya.config.DiscoveryProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Starts the first (baseline) syncs of discovered sources without overloading anyone: QUEUED sources become ACTIVE
 * (due now) only while their rate-limit group has a free full-sync slot ({@link FullSyncGate}), fewer than
 * {@code max-per-hour} were admitted in the last hour, and the requests reserved by the last hour's admissions fit
 * the group's hourly budget: (80% of its limit - its regular polls' need) x 3600. Most US jobs first. One slot is
 * always left for the daily full syncs of sources already polled.
 */
@Component
public class BaselineAdmission {

    private static final Logger log = LoggerFactory.getLogger(BaselineAdmission.class);

    /** One queued source, as admission sees it. */
    public record Queued(long id, String host, SourceType type, int usJobs, int estimate) {}

    /**
     * What admission decided for one group.
     *
     * @param limitedBy why fewer than all queued were admitted: "slots", "per-hour cap", "hourly budget",
     *                  "steady load" (regular polls alone use the group's 80%), or null if nothing is limited
     */
    public record GroupPlan(String group, int queued, FullSyncGate.Capacity capacity, int admittedLastHour,
                            long reservedLastHour, double budgetPerHour, List<Queued> admit, String limitedBy) {}

    private final JdbcClient jdbc;
    private final FullSyncGate gate;
    private final AdapterRegistry adapters;
    private final ObjectMapper json;
    private final DiscoveryProperties.Admission props;
    private final boolean scheduled;

    public BaselineAdmission(JdbcClient jdbc, FullSyncGate gate, AdapterRegistry adapters, ObjectMapper json,
                             DiscoveryProperties discovery,
                             @Value("${cya.polling.enabled:false}") boolean pollingEnabled) {
        this.jdbc = jdbc;
        this.gate = gate;
        this.adapters = adapters;
        this.json = json;
        this.props = discovery.admission();
        this.scheduled = pollingEnabled;
    }

    /** With continuous polling on, admission runs on its own; the scheduler then polls the admitted sources. */
    @Scheduled(fixedDelayString = "${cya.discovery.admission.interval:1m}", initialDelayString = "30s")
    public void tick() {
        if (scheduled) admit();
    }

    /**
     * Discovered sources whose first sync found no open US job are disabled, and their board marked NO_US. The
     * validation probe can't measure the US share everywhere (Oracle without a country facet, iCIMS), so for those
     * the first sync decides. Only sources with nothing but their baseline poll: a later dip to 0 doesn't count.
     * @return the source keys disabled
     */
    public List<String> retireNoUs() {
        List<String> keys = jdbc.sql("""
                        UPDATE company_sources s SET status = 'DISABLED', last_error = 'first sync: 0 US jobs'
                        WHERE s.origin = 'DISCOVERY' AND s.admitted_at IS NOT NULL AND s.last_success_at IS NOT NULL
                          AND s.status IN ('ACTIVE', 'DEGRADED')
                          AND NOT EXISTS (SELECT 1 FROM poll_runs r WHERE r.source_id = s.id
                                          AND r.poll_kind IS DISTINCT FROM 'BASELINE')
                          AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.source_id = s.id AND j.closed_at IS NULL
                                          AND j.country = 'US')
                        RETURNING s.source_key
                        """).query(String.class).list();
        if (!keys.isEmpty()) {
            jdbc.sql("""
                            UPDATE discovered_boards SET status = 'NO_US', us_job_count = 0, error = 'first sync: 0 US jobs'
                            WHERE token IN (:keys)
                            """).param("keys", keys).update();
            log.info("first sync found no US jobs: {} sources disabled {}", keys.size(),
                    keys.size() > 10 ? keys.subList(0, 10) + "..." : keys);
        }
        return keys;
    }

    /** A first sync is tried this many times; then the source is BROKEN and its board ERROR. */
    public static final int FIRST_SYNC_ATTEMPTS = 3;

    /**
     * Admitted sources whose first sync hasn't succeeded, isn't running and is due (failed and past its backoff, or
     * admitted by a run that stopped before polling it). They hold a slot, so they must be retried, or one failure
     * blocks a one-slot host for good.
     */
    public List<Long> firstSyncsToRetry() {
        return jdbc.sql("""
                        SELECT id FROM company_sources
                        WHERE origin = 'DISCOVERY' AND admitted_at IS NOT NULL AND last_success_at IS NULL
                          AND status IN ('ACTIVE', 'DEGRADED') AND consecutive_errors < ? AND next_poll_at <= now()
                        ORDER BY admitted_at
                        """).params(FIRST_SYNC_ATTEMPTS).query(Long.class).list();
    }

    /** Admitted sources whose first sync is still to succeed (running, waiting for a retry, or not started). */
    public int firstSyncsUnfinished() {
        return jdbc.sql("""
                        SELECT count(*) FROM company_sources
                        WHERE origin = 'DISCOVERY' AND admitted_at IS NOT NULL AND last_success_at IS NULL
                          AND status IN ('ACTIVE', 'DEGRADED')
                        """).query(Integer.class).single();
    }

    /** Sources whose first sync failed {@link #FIRST_SYNC_ATTEMPTS} times: BROKEN (frees the slot), board ERROR. */
    public List<String> giveUpFailedFirstSyncs() {
        var failed = jdbc.sql("""
                        UPDATE company_sources
                        SET status = 'BROKEN',
                            last_error = 'first sync failed ' || consecutive_errors || ' times: ' || coalesce(last_error, '?')
                        WHERE origin = 'DISCOVERY' AND admitted_at IS NOT NULL AND last_success_at IS NULL
                          AND status IN ('ACTIVE', 'DEGRADED') AND consecutive_errors >= ?
                        RETURNING source_key, last_error
                        """).params(FIRST_SYNC_ATTEMPTS)
                .query((rs, n) -> new String[]{rs.getString(1), rs.getString(2)}).list();
        for (String[] f : failed) {
            jdbc.sql("UPDATE discovered_boards SET status = 'ERROR', error = ? WHERE token = ?")
                    .params(f[1], f[0]).update();
            log.warn("first sync gave up source={} error=\"{}\"", f[0], f[1]);
        }
        return failed.stream().map(f -> f[0]).toList();
    }

    /** Admits what fits now. @return the admitted source ids */
    public synchronized List<Long> admit() {
        retireNoUs();
        giveUpFailedFirstSyncs();
        List<Long> ids = new ArrayList<>();
        for (GroupPlan p : plan()) {
            for (Queued q : p.admit()) {
                int n = jdbc.sql("""
                                UPDATE company_sources SET status = 'ACTIVE', admitted_at = now(), next_poll_at = now(),
                                    baseline_estimate = ?
                                WHERE id = ? AND status = 'QUEUED'
                                """).params(q.estimate(), q.id()).update();
                if (n == 1) ids.add(q.id());
            }
            if (!p.admit().isEmpty() || p.limitedBy() != null) {
                log.info("admission group={} admitted={} queued={} slots={}/{} lastHour={} reserved={}/{} limitedBy={}",
                        p.group(), p.admit().size(), p.queued(), p.capacity().running(), p.capacity().slots(),
                        p.admittedLastHour(), p.reservedLastHour(), Math.round(p.budgetPerHour()), p.limitedBy());
            }
        }
        return ids;
    }

    /** The current plan per group, without changing anything (for reports). */
    public List<GroupPlan> plan() {
        Map<String, List<Queued>> queued = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT id, source_type, config::text, coalesce(us_jobs_estimate, 0) FROM company_sources
                        WHERE status = 'QUEUED' ORDER BY us_jobs_estimate DESC NULLS LAST, id
                        """)
                .query((rs, n) -> {
                    SourceType type = SourceType.valueOf(rs.getString(2));
                    String host = host(type, rs.getString(3));
                    int us = rs.getInt(4);
                    queued.computeIfAbsent(gate.group(host), k -> new ArrayList<>())
                            .add(new Queued(rs.getLong(1), host, type, us, estimate(type, us)));
                    return null;
                }).list();

        // admitted in the last hour, and admitted sources whose first sync hasn't run yet (they hold a slot)
        Map<String, long[]> recent = new LinkedHashMap<>(); // group -> {count, reserved, waiting}
        jdbc.sql("""
                        SELECT source_type, config::text, coalesce(baseline_estimate, 0),
                               admitted_at > now() - interval '1 hour',
                               -- a first sync given up (BROKEN) or retired (DISABLED) no longer holds a slot
                               last_success_at IS NULL AND status IN ('ACTIVE', 'DEGRADED')
                        FROM company_sources
                        WHERE admitted_at > now() - interval '1 hour'
                           OR (admitted_at IS NOT NULL AND last_success_at IS NULL AND status IN ('ACTIVE', 'DEGRADED'))
                        """)
                .query((rs, n) -> {
                    String host = host(SourceType.valueOf(rs.getString(1)), rs.getString(2));
                    long[] r = recent.computeIfAbsent(gate.group(host), k -> new long[3]);
                    if (rs.getBoolean(4)) {
                        r[0]++;
                        r[1] += rs.getInt(3);
                    }
                    if (rs.getBoolean(5)) r[2]++;
                    return null;
                }).list();

        List<GroupPlan> plans = new ArrayList<>();
        queued.forEach((group, list) -> {
            var cap = gate.capacity(group);
            long[] r = recent.getOrDefault(group, new long[3]);
            // admitted-but-not-started first syncs hold slots too (the running ones are already in cap.running())
            int waiting = (int) Math.max(0, r[2] - cap.runningBaseline());
            plans.add(plan(group, list, cap, waiting, (int) r[0], r[1], props.maxPerHour(group), gate.maxUtilization()));
        });
        return plans;
    }

    /** The admission decision for one group. Pure. */
    static GroupPlan plan(String group, List<Queued> queued, FullSyncGate.Capacity cap, int admittedNotStarted,
                          int admittedLastHour, long reservedLastHour, int maxPerHour, double maxUtilization) {
        double budget = Math.max(0, (maxUtilization * cap.limit() - cap.steadyNeed()) * 3600);
        List<Queued> admit = new ArrayList<>();
        String limitedBy = null;
        if (cap.steadyNeed() + cap.fullNeed() + FullSyncGate.MIN_PACE_SHARE * cap.limit() > maxUtilization * cap.limit()) {
            // regular polls plus their daily full syncs leave no room for even a slow first sync
            limitedBy = "steady load";
        } else {
            int busy = cap.running() + admittedNotStarted;
            // leave one slot for daily full syncs (when there is more than one)
            int free = Math.max(0, (cap.slots() > 1 ? cap.slots() - 1 : cap.slots()) - busy);
            long reserved = reservedLastHour;
            int count = admittedLastHour;
            for (Queued q : queued) {
                if (free <= 0) { limitedBy = "slots"; break; }
                if (count >= maxPerHour) { limitedBy = "per-hour cap"; break; }
                if (reserved + q.estimate() > budget && !(admit.isEmpty() && reservedLastHour == 0)) {
                    limitedBy = "hourly budget"; // (the first one always fits: a big tenant must not wait forever)
                    break;
                }
                admit.add(q);
                free--;
                count++;
                reserved += q.estimate();
            }
        }
        return new GroupPlan(group, queued.size(), cap, admittedLastHour, reservedLastHour, budget, admit, limitedBy);
    }

    /**
     * Requests of a first sync, from its US job count: list pages, Workday family searches (tenants with 200+ US
     * jobs are read one family at a time), and job details (about half the jobs have titles that may be IT,
     * capped by the detail backlog of 200 per poll).
     */
    public static int estimate(SourceType type, int usJobs) {
        int details = Math.min(200, (usJobs + 1) / 2);
        int pages = switch (type) {
            case WORKDAY -> 2 + (int) Math.ceil(usJobs / 20.0) + (usJobs > 200 ? 25 : 0);
            case ORACLE -> 2 + (int) Math.ceil(usJobs / 200.0);
            case ICIMS -> 2 + (int) Math.ceil(usJobs / 50.0);
            case SMARTRECRUITERS -> 1 + (int) Math.ceil(usJobs / 100.0);
            default -> 2;
        };
        return pages + details;
    }

    /** The API host a source of this type and config polls (its rate-limit key), or the type name if unknown. */
    public String host(SourceType type, String configJson) {
        try {
            var config = json.readTree(configJson);
            String h = adapters.find(type).map(a -> a.apiHost(config)).orElse(null);
            return h == null ? type.name() : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return type.name();
        }
    }
}
