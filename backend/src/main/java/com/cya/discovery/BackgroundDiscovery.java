package com.cya.discovery;

import com.cya.discovery.DiscoveryRepository.EnterpriseBoard;
import com.cya.polling.BaselineAdmission;
import com.cya.polling.FullSyncGate;
import com.cya.polling.HostPacer;
import com.cya.polling.HostRateLimiter;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Enterprise discovery inside {@code ./cya run}: crawl the Common Crawl index, validate the new boards, register the
 * valid ones as QUEUED. The run's own admission then starts their first syncs, as it does for every queued source.
 *
 * <p>Why in-process: {@code run} holds the network lock, so a separate {@code discover-enterprise} cannot start
 * beside it, and if it could, its rate limiters would not see the run's polls. Here validation shares the run's
 * rate limiter and reserves its share in the {@link FullSyncGate}: while it validates boards of a group, that share
 * counts as steady load, so polling, full syncs, first syncs and validation stay under 80% together. A group without
 * room for the share is skipped; its boards stay PENDING for the next run. The crawl itself only queries
 * index.commoncrawl.org, which polling never uses.
 *
 * <p>Started by the weekly schedule ({@code cya.discovery.background.cron}) or the admin trigger
 * ({@code POST /api/admin/discovery/crawl}); one run at a time; only while polling (the process holds the lock).
 */
@Component
public class BackgroundDiscovery {

    private static final Logger log = LoggerFactory.getLogger(BackgroundDiscovery.class);

    public enum State { IDLE, RUNNING, DONE, FAILED }

    /**
     * @param deferredGroups rate-limit groups whose boards were not validated: no room for the validation share
     */
    public record Status(State state, String trigger, Instant startedAt, Instant finishedAt,
                         EnterpriseDiscovery.CrawlStats crawl, EnterpriseDiscovery.ValidateStats validate,
                         EnterpriseDiscovery.RegisterStats register, List<String> validatedGroups,
                         List<String> deferredGroups, String error) {

        static Status idle() {
            return new Status(State.IDLE, null, null, null, null, null, null, List.of(), List.of(), null);
        }
    }

    /** Why a start was refused. */
    public static class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    private final EnterpriseDiscovery discovery;
    private final DiscoveryRepository repo;
    private final FullSyncGate gate;
    private final BaselineAdmission admission;
    private final HostRateLimiter rateLimiter;
    private final boolean polling;
    private final boolean enabled;
    private final double share;
    private final int crawls;
    private final int maxTokenAttempts;
    private final AtomicReference<Status> status = new AtomicReference<>(Status.idle());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "background-discovery");
        t.setDaemon(true);
        return t;
    });

    public BackgroundDiscovery(EnterpriseDiscovery discovery, DiscoveryRepository repo, FullSyncGate gate,
                               BaselineAdmission admission, HostRateLimiter rateLimiter,
                               com.cya.config.DiscoveryProperties props,
                               @Value("${cya.polling.enabled:false}") boolean polling,
                               @Value("${cya.discovery.background.enabled:true}") boolean enabled,
                               @Value("${cya.discovery.background.share:0.1}") double share) {
        this.discovery = discovery;
        this.repo = repo;
        this.gate = gate;
        this.admission = admission;
        this.rateLimiter = rateLimiter;
        this.polling = polling;
        this.enabled = enabled;
        this.share = share;
        this.crawls = props.crawls();
        this.maxTokenAttempts = props.maxTokenAttempts();
    }

    public Status status() {
        return status.get();
    }

    /** Weekly: picks up index pages not read yet and pages of new crawls. */
    @Scheduled(cron = "${cya.discovery.background.cron:0 0 3 * * SUN}")
    void scheduled() {
        if (!polling || !enabled) return;
        try {
            start("schedule");
        } catch (Refused e) {
            log.info("background discovery not started by schedule: {}", e.getMessage());
        }
    }

    /**
     * Starts a run in the background.
     *
     * @throws Refused if one is running, or this process does not poll (it does not hold the network lock)
     */
    public synchronized Status start(String trigger) {
        if (!polling) {
            throw new Refused("background discovery runs only inside `./cya run` (polling on), which holds the network"
                    + " lock; without it use `./cya discover-enterprise`");
        }
        if (status.get().state() == State.RUNNING) throw new Refused("a discovery run is already running");
        Status running = new Status(State.RUNNING, trigger, Instant.now(), null, null, null, null, List.of(),
                List.of(), null);
        status.set(running);
        executor.submit(() -> {
            try {
                runOnce(running);
            } catch (Throwable e) {
                // RUNNING must not stick: the next trigger would be refused forever
                status.set(fail(status.get(), e));
            }
        });
        return running;
    }

    /** Crawl, validate (within the reserved share), register. Synchronous; package-visible for tests. */
    Status runOnce(Status s) throws InterruptedException {
        log.info("background discovery started trigger={}", s.trigger());
        var crawl = discovery.crawl(crawls, null, null);
        s = with(s, crawl, null, null, List.of(), List.of());
        status.set(s);
        log.info("background discovery crawl: pages read={} failed={} new boards={}{}", crawl.pagesRead(),
                crawl.pagesFailed(), crawl.newBoards(), crawl.indexUnavailable() ? " (index unavailable: " + crawl.error() + ")" : "");

        // reserve the validation share in every group with boards to validate, where it fits
        Map<String, Boolean> groups = new LinkedHashMap<>();
        for (EnterpriseBoard b : repo.enterpriseBoardsToValidate(Integer.MAX_VALUE, maxTokenAttempts, EnterpriseDiscovery.TYPES)) {
            groups.computeIfAbsent(group(b), g -> gate.tryReserve(g, share));
        }
        List<String> reserved = new ArrayList<>(), deferred = new ArrayList<>();
        groups.forEach((g, ok) -> (ok ? reserved : deferred).add(g));
        reserved.sort(null);
        deferred.sort(null);
        if (!deferred.isEmpty()) {
            log.info("background discovery: no room for validation in {} (their boards stay PENDING)", deferred);
        }
        s = with(s, crawl, null, null, reserved, deferred);
        status.set(s);
        EnterpriseDiscovery.ValidateStats validated;
        try {
            var allowed = new TreeSet<>(reserved);
            validated = discovery.validate(null, null, new HostPacer(rateLimiter, share),
                    b -> allowed.contains(group(b)));
        } finally {
            for (String g : reserved) gate.release(g, share);
        }
        var registered = discovery.register();
        log.info("background discovery done: validated={} {} queued={} linked={}", validated.validated(),
                validated.byStatus(), registered.queued(), registered.linked());
        Status done = new Status(State.DONE, s.trigger(), s.startedAt(), Instant.now(), crawl, validated, registered,
                reserved, deferred, null);
        status.set(done);
        return done;
    }

    private String group(EnterpriseBoard b) {
        return gate.group(admission.host(b.type(), b.configJson()));
    }

    private static Status with(Status s, EnterpriseDiscovery.CrawlStats crawl, EnterpriseDiscovery.ValidateStats v,
                               EnterpriseDiscovery.RegisterStats r, List<String> reserved, List<String> deferred) {
        return new Status(s.state(), s.trigger(), s.startedAt(), s.finishedAt(), crawl, v, r, reserved, deferred, s.error());
    }

    private static Status fail(Status s, Throwable e) {
        log.warn("background discovery failed: {}", e.toString());
        return new Status(State.FAILED, s.trigger(), s.startedAt(), Instant.now(), s.crawl(), s.validate(), s.register(),
                s.validatedGroups(), s.deferredGroups(), e.toString());
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow(); // interrupts validation; its reservations are released in runOnce's finally
    }
}
