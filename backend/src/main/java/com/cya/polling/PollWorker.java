package com.cya.polling;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.HttpFetcher;
import com.cya.config.PollingProperties;
import com.cya.events.NewJobPublisher;
import com.cya.pipeline.DetailPlanner;
import com.cya.pipeline.JobPipeline;
import com.cya.pipeline.JobStore;
import com.cya.pipeline.classify.JobClassifier;
import com.cya.config.DetailProperties;
import java.util.Map;
import com.cya.registry.CompanySource;
import com.cya.registry.SourceRepository;
import com.cya.registry.SourceStatus;
import com.cya.search.SearchSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Polls one source end to end: rate-limited fetch -> pipeline -> source bookkeeping -> poll_runs row ->
 * search index flush -> NewJobEvents for new IT jobs.
 * Never throws: every problem becomes a FAILURE outcome with a scheduled retry.
 */
@Component
public class PollWorker {

    private static final Logger log = LoggerFactory.getLogger(PollWorker.class);

    private final AdapterRegistry adapters;
    private final HttpFetcher http;
    private final HostRateLimiter rateLimiter;
    private final JobPipeline pipeline;
    private final SourceRepository sources;
    private final PollRunRepository runs;
    private final PollTiming timing;
    private final PollingProperties props;
    private final TierManager tiers;
    private final SearchSync searchSync;
    private final NewJobPublisher newJobs;
    private final boolean searchSyncEnabled;
    private final JobClassifier classifier;
    private final DetailProperties details;
    private final ItScopeLearner scopeLearner;

    /** BASELINE (first sync), FULL (daily full list), SCOPED (IT job families only), REGULAR (whole list). */
    enum Kind { BASELINE, FULL, SCOPED, REGULAR }

    public PollWorker(AdapterRegistry adapters, HttpFetcher http, HostRateLimiter rateLimiter, JobPipeline pipeline,
                      SourceRepository sources, PollRunRepository runs, PollTiming timing, PollingProperties props,
                      TierManager tiers, SearchSync searchSync, NewJobPublisher newJobs,
                      @Value("${cya.search.sync-enabled:true}") boolean searchSyncEnabled,
                      JobClassifier classifier, DetailProperties details, ItScopeLearner scopeLearner) {
        this.scopeLearner = scopeLearner;
        this.adapters = adapters;
        this.http = http;
        this.rateLimiter = rateLimiter;
        this.pipeline = pipeline;
        this.sources = sources;
        this.runs = runs;
        this.timing = timing;
        this.props = props;
        this.tiers = tiers;
        this.searchSync = searchSync;
        this.newJobs = newJobs;
        this.searchSyncEnabled = searchSyncEnabled;
        this.classifier = classifier;
        this.details = details;
    }

    private FullSyncGate gate;
    private volatile HostPacer pollPacer;

    /**
     * One pacer for every request of every poll in this process: each host and each platform gets at most 80% of
     * its limit (less what board validation has reserved), at every moment, not only on average. Token buckets
     * alone let a many-request poll (a Workday scoped poll, an iCIMS list plus details, a busy shared host) run at
     * 100% of the host while it lasts. Null without a gate (tests that build the worker by hand).
     */
    private HostPacer pollPacer() {
        if (gate == null) return null;
        HostPacer p = pollPacer;
        if (p == null) {
            synchronized (this) {
                if (pollPacer == null) pollPacer = new HostPacer(rateLimiter, gate.maxUtilization(), gate::reservedShare);
                p = pollPacer;
            }
        }
        return p;
    }

    /** Optional (tests build the worker without it): limits concurrent full syncs per rate-limit group. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGate(FullSyncGate gate) {
        this.gate = gate;
    }

    /**
     * Platforms whose full sync costs much more than a regular poll (paged lists, family reads). Elsewhere every poll
     * reads the whole list in a request or two, so there is nothing to gate.
     */
    private static final java.util.Set<com.cya.adapters.SourceType> GATED = java.util.EnumSet.of(
            com.cya.adapters.SourceType.WORKDAY, com.cya.adapters.SourceType.ORACLE,
            com.cya.adapters.SourceType.ICIMS, com.cya.adapters.SourceType.SMARTRECRUITERS);

    /**
     * @param dryRun fetch and run the pipeline read-only: no conditional request (always get the full list),
     *               no writes to jobs, company_sources or poll_runs
     */
    public PollOutcome poll(CompanySource source, boolean dryRun) {
        Instant started = Instant.now();
        long t0 = System.nanoTime();
        // Every request an adapter makes waits for the shared 80% pacer and its host's (and platform's) token
        // bucket, and is counted.
        var http = new RateLimitedHttp(this.http, rateLimiter, null, pollPacer());
        String gatedHost = null;
        FetchResult result;
        Map<String, JobStore.Existing> existing = Map.of();
        DetailPlanner planner = null;
        boolean fullSync = true;
        Kind kind = Kind.REGULAR;
        try {
            var adapter = adapters.find(source.type())
                    .orElseThrow(() -> new IllegalStateException("no adapter for " + source.type()));
            existing = pipeline.existing(source.id());
            planner = new DetailPlanner(existing, source.neverSynced(), classifier, details.backlogPerPoll());
            fullSync = dryRun || fullSyncDue(source);
            if (fullSync && !dryRun && gate != null && GATED.contains(source.type())) {
                String host = adapter.apiHost(source.config());
                if (host != null) {
                    host = host.toLowerCase(java.util.Locale.ROOT);
                    if (source.neverSynced()) {
                        gate.startBaseline(host); // admission reserved the slot
                        gatedHost = host;
                    } else if (gate.tryStartFull(host)) {
                        gatedHost = host;
                    } else {
                        fullSync = false; // group busy: a regular poll now, the full sync on a later poll
                    }
                    // a full sync also keeps to its group's share (at most 80% of its host), so concurrent full
                    // syncs of one group leave room for its regular polls
                    if (gatedHost != null) {
                        http = new RateLimitedHttp(this.http, rateLimiter,
                                new HostPacer(rateLimiter, gate.share(gatedHost)), pollPacer());
                    }
                }
            }
            // Regular polls are restricted to the IT families; full syncs read all of them, with the scope as a hint.
            FetchContext.Scope scope = null;
            var stored = sources.itScope(source.id());
            var ids = ItScopeLearner.itIds(stored);
            if (!ids.isEmpty()) scope = new FetchContext.Scope(stored.path("facet").asText(), ids);
            kind = source.neverSynced() ? Kind.BASELINE : fullSync ? Kind.FULL : scope != null ? Kind.SCOPED : Kind.REGULAR;
            try {
                result = adapter.fetch(source, new FetchContext(http, !dryRun, true, planner, fullSync, scope));
            } finally {
                if (gatedHost != null) gate.finish(gatedHost, source.neverSynced());
            }
        } catch (IllegalArgumentException e) {
            result = new FetchResult.Failure("bad source config: " + e.getMessage(), false, null, null);
        } catch (RuntimeException e) {
            result = new FetchResult.Failure(e.toString(), true, null, null);
        }
        var poll = new PollContext(started, t0, dryRun, http, existing, kind);
        PollOutcome outcome;
        try {
            outcome = switch (result) {
                case FetchResult.NotModified nm -> notModified(source, poll);
                case FetchResult.Success s -> success(source, s, poll);
                case FetchResult.Failure f -> failure(source, f, poll);
            };
        } catch (RuntimeException e) {
            // Pipeline/DB problem: treat as a transient failure of this poll.
            outcome = failure(source, new FetchResult.Failure("pipeline: " + e, true, null, null), poll);
        }
        if (planner != null) outcome = outcome.withDetails(planner.counts());
        log(outcome);
        return outcome;
    }

    /** One poll's bookkeeping, passed to the outcome handlers. */
    private record PollContext(Instant started, long t0, boolean dryRun, RateLimitedHttp http,
                               Map<String, JobStore.Existing> existing, Kind kind) {}

    /** First sync, or the last complete list is older than the full-sync interval. */
    private boolean fullSyncDue(CompanySource s) {
        if (s.neverSynced()) return true;
        Instant last = sources.lastFullSync(s.id());
        return last == null || last.isBefore(Instant.now().minus(details.fullSyncInterval(s.tier())));
    }

    private PollOutcome notModified(CompanySource s, PollContext c) {
        long ms = elapsedMs(c.t0());
        if (!c.dryRun()) {
            sources.markSuccess(s.id(), s.etag(), s.lastModified(), null, null,
                    timing.nextAfterSuccess(s.tier(), Instant.now()));
            runs.record(s.id(), c.started(), ms, PollOutcome.Kind.NOT_MODIFIED, 304, s.lastJobCount(), 0, 0, null,
                    c.http().requests(), c.kind().name());
        }
        return new PollOutcome(s, PollOutcome.Kind.NOT_MODIFIED, 304, ms, null, null);
    }

    private PollOutcome success(CompanySource s, FetchResult.Success r, PollContext c) {
        JobPipeline.Result p = pipeline.process(s, r.jobs(), r.complete(), c.dryRun(), c.existing());
        long ms = elapsedMs(c.t0());
        if (!c.dryRun()) {
            sources.markSuccess(s.id(), r.etag(), r.lastModified(), p.snapshotHash(), p.listed(),
                    timing.nextAfterSuccess(s.tier(), Instant.now()));
            // A full-sync attempt counts even if it came back incomplete (a capped slice, a failed deep page):
            // otherwise a tenant that never reads perfectly would do a full sync on every poll.
            boolean fullAttempt = c.kind() == Kind.BASELINE || c.kind() == Kind.FULL;
            if (r.complete() || fullAttempt) sources.markFullSync(s.id());
            runs.record(s.id(), c.started(), ms, PollOutcome.Kind.SUCCESS, r.httpStatus(), p.listed(), p.newJobs(),
                    p.closed(), null, c.http().requests(), c.kind().name());
            // A full sync read every job family: re-learn which ones hold IT jobs (and re-tier: the scope
            // decides how much a HOT/WARM poll costs).
            if (fullAttempt && scopeLearner != null) {
                scopeLearner.learn(s, r.jobs(), r.complete());
                if (!s.neverSynced()) tiers.retierSource(s.id());
            }
            // First sync done: we now know how many US jobs the board has, so tier it right away
            // (a discovered COLD board with many US jobs should not wait 6h for its next poll).
            if (s.neverSynced()) tiers.retierSource(s.id());
            if (searchSyncEnabled) {
                // Index first, so a client that reacts to the event finds the job in search.
                // If Meilisearch is down the rows stay dirty for the next flush; events still go out.
                searchSync.flushQuietly();
                newJobs.publish(p.newJobIds());
            }
        }
        return new PollOutcome(s, PollOutcome.Kind.SUCCESS, r.httpStatus(), ms, p, null);
    }

    private PollOutcome failure(CompanySource s, FetchResult.Failure f, PollContext c) {
        long ms = elapsedMs(c.t0());
        if (!c.dryRun()) {
            int errors = s.consecutiveErrors() + 1;
            SourceStatus status = statusAfterFailure(s.status(), errors, f.retryable());
            Instant next = timing.nextAfterFailure(errors, f.retryAfter(), Instant.now());
            sources.markFailure(s.id(), errors, status, f.reason(), next);
            runs.record(s.id(), c.started(), ms, PollOutcome.Kind.FAILURE, f.httpStatus(), null, 0, 0, f.reason(),
                    c.http().requests(), c.kind().name());
        }
        return new PollOutcome(s, PollOutcome.Kind.FAILURE, f.httpStatus(), ms, null, f.reason());
    }

    /** DEGRADED after a few errors in a row; BROKEN (no longer polled) after repeated permanent errors. */
    SourceStatus statusAfterFailure(SourceStatus current, int consecutiveErrors, boolean retryable) {
        if (current == SourceStatus.DISABLED) return current;
        if (!retryable && consecutiveErrors >= props.brokenAfterPermanentErrors()) return SourceStatus.BROKEN;
        if (consecutiveErrors >= props.degradedAfterErrors()) return SourceStatus.DEGRADED;
        return current == SourceStatus.BROKEN ? SourceStatus.DEGRADED : current;
    }

    private static void log(PollOutcome o) {
        var p = o.pipeline();
        if (o.kind() == PollOutcome.Kind.FAILURE) {
            log.warn("poll failed source={} company=\"{}\" httpStatus={} durationMs={} error=\"{}\"",
                    o.source().sourceKey(), o.source().companyName(), o.httpStatus(), o.durationMs(), o.error());
        } else if (p == null) {
            log.info("poll source={} company=\"{}\" outcome=NOT_MODIFIED durationMs={}",
                    o.source().sourceKey(), o.source().companyName(), o.durationMs());
        } else {
            log.info("poll source={} company=\"{}\" outcome=SUCCESS durationMs={} listed={} us={} newJobs={} "
                            + "baseline={} updated={} closed={}",
                    o.source().sourceKey(), o.source().companyName(), o.durationMs(), p.listed(), p.usJobs(),
                    p.newJobs(), p.baselineJobs(), p.updated(), p.closed());
            var d = o.details();
            if (d != null && d.fresh() + d.changed() + d.backlog() + d.deferred() > 0) {
                log.info("poll details source={} fresh={} changed={} backlog={} deferred={} skippedNotIt={}",
                        o.source().sourceKey(), d.fresh(), d.changed(), d.backlog(), d.deferred(), d.skippedNotIt());
            }
        }
    }

    private static long elapsedMs(long t0) {
        return Duration.ofNanos(System.nanoTime() - t0).toMillis();
    }
}
