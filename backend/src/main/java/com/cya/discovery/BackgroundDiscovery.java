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

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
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
 * valid ones as QUEUED. Phase 1b's Greenhouse / Lever / Ashby pages are read the same way (same reservation, pacing
 * and QUEUED registration), since {@code ./cya discover} can't run beside {@code run}. The run's own admission then starts their first syncs, as it does for every queued source.
 *
 * <p>Why in-process: {@code run} holds the network lock, so a separate {@code discover-enterprise} cannot start
 * beside it, and if it could, its rate limiters would not see the run's polls. Here validation shares the run's
 * rate limiter and reserves its share in the {@link FullSyncGate}: while it validates boards of a group, that share
 * counts as steady load, so polling, full syncs, first syncs and validation stay under 80% together. A group without
 * room for the share is skipped; its boards stay PENDING for the next run. The crawl itself only queries
 * index.commoncrawl.org, which polling never uses.
 *
 * <p>Started by the schedule ({@code cya.discovery.background.cron}, daily 03:00) or the admin trigger
 * ({@code POST /api/admin/discovery/crawl}); one run at a time; only while polling (the process holds the lock).
 * The schedule runs daily while index pages are left to read (unread, or failed with attempts left: the index often
 * answers 504 and a run stops after a few pages), and only weekly ({@code weekly-day}) once none are: the weekly
 * run then picks up new crawls, and if those add pages it goes back to daily. Each switch is logged.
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
                         List<String> deferredGroups, String error, AtsStats ats) {

        public Status(State state, String trigger, Instant startedAt, Instant finishedAt,
                      EnterpriseDiscovery.CrawlStats crawl, EnterpriseDiscovery.ValidateStats validate,
                      EnterpriseDiscovery.RegisterStats register, List<String> validatedGroups,
                      List<String> deferredGroups, String error) {
            this(state, trigger, startedAt, finishedAt, crawl, validate, register, validatedGroups, deferredGroups,
                    error, null);
        }

        static Status idle() {
            return new Status(State.IDLE, null, null, null, null, null, null, List.of(), List.of(), null);
        }
    }

    /** The Greenhouse / Lever / Ashby (Phase 1b) part of a run; {@code crawlError} if their index read failed. */
    public record AtsStats(CommonCrawlDiscovery.CrawlStats crawl, String crawlError,
                           CommonCrawlDiscovery.ValidateStats validate, CommonCrawlDiscovery.RegisterStats register) {}

    /** Why a start was refused. */
    public static class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    private final EnterpriseDiscovery discovery;
    /** Phase 1b (Greenhouse, Lever, Ashby); null in tests that cover only enterprise boards. */
    private final CommonCrawlDiscovery atsDiscovery;
    private final BoardValidator atsValidator;
    private final DiscoveryRepository repo;
    private final FullSyncGate gate;
    private final BaselineAdmission admission;
    private final HostRateLimiter rateLimiter;
    private final boolean polling;
    private final boolean enabled;
    private final double share;
    private final int crawls;
    private final int maxTokenAttempts;
    private final int maxPageAttempts;
    private final DayOfWeek weeklyDay;
    /** The schedule's index query keys (with their narrower fallbacks): pages of other queries don't count. */
    private final List<String> queryKeys;
    /** Daily (true) or weekly (false), as last decided; null until the first decision. */
    private volatile Boolean daily;
    private final AtomicReference<Status> status = new AtomicReference<>(Status.idle());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "background-discovery");
        t.setDaemon(true);
        return t;
    });

    public BackgroundDiscovery(EnterpriseDiscovery discovery, DiscoveryRepository repo, FullSyncGate gate,
                               BaselineAdmission admission, HostRateLimiter rateLimiter,
                               com.cya.config.DiscoveryProperties props, boolean polling, boolean enabled, double share,
                               DayOfWeek weeklyDay) {
        this(discovery, null, null, repo, gate, admission, rateLimiter, props, polling, enabled, share, weeklyDay);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BackgroundDiscovery(EnterpriseDiscovery discovery, CommonCrawlDiscovery atsDiscovery,
                               BoardValidator atsValidator, DiscoveryRepository repo, FullSyncGate gate,
                               BaselineAdmission admission, HostRateLimiter rateLimiter,
                               com.cya.config.DiscoveryProperties props,
                               @Value("${cya.polling.enabled:false}") boolean polling,
                               @Value("${cya.discovery.background.enabled:true}") boolean enabled,
                               @Value("${cya.discovery.background.share:0.1}") double share,
                               @Value("${cya.discovery.background.weekly-day:SUNDAY}") DayOfWeek weeklyDay) {
        this.discovery = discovery;
        this.atsDiscovery = atsDiscovery;
        this.atsValidator = atsValidator;
        this.repo = repo;
        this.gate = gate;
        this.admission = admission;
        this.rateLimiter = rateLimiter;
        this.polling = polling;
        this.enabled = enabled;
        this.share = share;
        this.crawls = props.crawls();
        this.maxTokenAttempts = props.maxTokenAttempts();
        this.maxPageAttempts = props.maxPageAttempts();
        this.weeklyDay = weeklyDay;
        var keys = new java.util.LinkedHashSet<String>();
        for (var q : props.enterprise()) {
            keys.add(q.key());
            for (String f : q.fallback()) keys.add(q.narrowed(f).key());
        }
        // Phase 1b's domains (Greenhouse, Lever, Ashby) are read by this run too
        for (var d : props.domains()) keys.add(d.domain());
        this.queryKeys = List.copyOf(keys);
    }

    public Status status() {
        return status.get();
    }

    /** Daily at 03:00; runs only while pages are left, else only on the weekly day. */
    @Scheduled(cron = "${cya.discovery.background.cron:0 0 3 * * *}")
    void scheduled() {
        if (!polling || !enabled) return;
        if (!runToday(LocalDate.now().getDayOfWeek())) {
            log.info("background discovery: weekly mode, no run today (next on {})", weeklyDay);
            return;
        }
        try {
            start("schedule");
        } catch (Refused e) {
            log.info("background discovery not started by schedule: {}", e.getMessage());
        }
    }

    /** Logs the schedule mode once the process is up, so a restart shows it. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void logMode() {
        if (polling && enabled) runToday(LocalDate.now().getDayOfWeek());
    }

    /**
     * Whether the schedule runs today: every day while index pages are left, else only on the weekly day. Logs
     * when the mode changes (and the first decision).
     */
    boolean runToday(DayOfWeek today) {
        int left = repo.crawlPagesLeft(maxPageAttempts, queryKeys, crawls);
        boolean nowDaily = left > 0;
        Boolean before = daily;
        if (before == null || before != nowDaily) {
            if (nowDaily) {
                log.info("background discovery schedule: {} daily, {} index pages left to read",
                        before == null ? "starting" : "switching to", left);
            } else {
                log.info("background discovery schedule: {} weekly ({}), no index pages left to read",
                        before == null ? "starting" : "switching to", weeklyDay);
            }
        }
        daily = nowDaily;
        return nowDaily || today == weeklyDay;
    }

    /** "daily" or "weekly" as last decided, null before the first decision. */
    public String scheduleMode() {
        Boolean d = daily;
        return d == null ? null : d ? "daily" : "weekly";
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
        s = with(s, crawl, null, null, List.of(), List.of(), null);
        status.set(s);
        log.info("background discovery crawl: pages read={} failed={} new boards={}{}", crawl.pagesRead(),
                crawl.pagesFailed(), crawl.newBoards(), crawl.indexUnavailable() ? " (index unavailable: " + crawl.error() + ")" : "");

        // Phase 1b's index pages (Greenhouse, Lever, Ashby): `./cya discover` can't run beside `run`
        CommonCrawlDiscovery.CrawlStats atsCrawl = null;
        String atsCrawlError = null;
        if (atsDiscovery != null) {
            try {
                atsCrawl = atsDiscovery.crawl(crawls, null, true);
                log.info("background discovery Greenhouse/Lever/Ashby crawl: pages read={} failed={} new boards={}",
                        atsCrawl.pagesRead(), atsCrawl.pagesFailed(), atsCrawl.newTokens());
            } catch (java.io.IOException e) {
                atsCrawlError = e.getMessage();
                log.warn("background discovery Greenhouse/Lever/Ashby crawl: index unavailable ({})", atsCrawlError);
            }
        }
        AtsStats ats = atsDiscovery == null ? null : new AtsStats(atsCrawl, atsCrawlError, null, null);
        s = with(s, crawl, null, null, List.of(), List.of(), ats);
        status.set(s);

        // reserve the validation share in every group with boards to validate, where it fits
        Map<String, Boolean> groups = new LinkedHashMap<>();
        for (EnterpriseBoard b : repo.enterpriseBoardsToValidate(Integer.MAX_VALUE, maxTokenAttempts, EnterpriseDiscovery.TYPES)) {
            groups.computeIfAbsent(group(b), g -> gate.tryReserve(g, share));
        }
        if (atsDiscovery != null) {
            for (var b : repo.boardsToValidate(Integer.MAX_VALUE, maxTokenAttempts)) {
                groups.computeIfAbsent(group(b), g -> gate.tryReserve(g, share));
            }
        }
        List<String> reserved = new ArrayList<>(), deferred = new ArrayList<>();
        groups.forEach((g, ok) -> (ok ? reserved : deferred).add(g));
        reserved.sort(null);
        deferred.sort(null);
        if (!deferred.isEmpty()) {
            log.info("background discovery: no room for validation in {} (their boards stay PENDING)", deferred);
        }
        s = with(s, crawl, null, null, reserved, deferred, ats);
        status.set(s);
        EnterpriseDiscovery.ValidateStats validated;
        CommonCrawlDiscovery.ValidateStats atsValidated = null;
        try {
            var allowed = new TreeSet<>(reserved);
            // one pacer for both kinds of board: together they stay within the reserved share of each host
            var pacer = new HostPacer(rateLimiter, share);
            validated = discovery.validate(null, null, pacer, b -> allowed.contains(group(b)));
            if (atsDiscovery != null) {
                atsValidated = atsDiscovery.validate(null, pacer, b -> allowed.contains(group(b)));
            }
        } finally {
            for (String g : reserved) gate.release(g, share);
        }
        var registered = discovery.register();
        CommonCrawlDiscovery.RegisterStats atsRegistered = atsDiscovery == null ? null : atsDiscovery.register(true);
        if (ats != null) ats = new AtsStats(atsCrawl, atsCrawlError, atsValidated, atsRegistered);
        log.info("background discovery done: validated={} {} queued={} linked={}", validated.validated(),
                validated.byStatus(), registered.queued(), registered.linked());
        if (ats != null) {
            log.info("background discovery done (Greenhouse/Lever/Ashby): validated={} {} queued={} linked={}",
                    atsValidated.validated(), atsValidated.byStatus(), atsRegistered.created(), atsRegistered.linked());
        }
        Status done = new Status(State.DONE, s.trigger(), s.startedAt(), Instant.now(), crawl, validated, registered,
                reserved, deferred, null, ats);
        status.set(done);
        return done;
    }

    private String group(EnterpriseBoard b) {
        return gate.group(admission.host(b.type(), b.configJson()));
    }

    private String group(DiscoveryRepository.Board b) {
        return gate.group(atsValidator.host(b.ats()));
    }

    private static Status with(Status s, EnterpriseDiscovery.CrawlStats crawl, EnterpriseDiscovery.ValidateStats v,
                               EnterpriseDiscovery.RegisterStats r, List<String> reserved, List<String> deferred,
                               AtsStats ats) {
        return new Status(s.state(), s.trigger(), s.startedAt(), s.finishedAt(), crawl, v, r, reserved, deferred,
                s.error(), ats);
    }

    private static Status fail(Status s, Throwable e) {
        log.warn("background discovery failed: {}", e.toString());
        return new Status(State.FAILED, s.trigger(), s.startedAt(), Instant.now(), s.crawl(), s.validate(), s.register(),
                s.validatedGroups(), s.deferredGroups(), e.toString(), s.ats());
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow(); // interrupts validation; its reservations are released in runOnce's finally
    }
}
