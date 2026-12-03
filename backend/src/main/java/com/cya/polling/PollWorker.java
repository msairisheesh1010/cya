package com.cya.polling;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.HttpFetcher;
import com.cya.config.PollingProperties;
import com.cya.events.NewJobPublisher;
import com.cya.pipeline.JobPipeline;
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

    public PollWorker(AdapterRegistry adapters, HttpFetcher http, HostRateLimiter rateLimiter, JobPipeline pipeline,
                      SourceRepository sources, PollRunRepository runs, PollTiming timing, PollingProperties props,
                      TierManager tiers, SearchSync searchSync, NewJobPublisher newJobs,
                      @Value("${cya.search.sync-enabled:true}") boolean searchSyncEnabled) {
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
    }

    /**
     * @param dryRun fetch and run the pipeline read-only: no conditional request (always get the full list),
     *               no writes to jobs, company_sources or poll_runs
     */
    public PollOutcome poll(CompanySource source, boolean dryRun) {
        Instant started = Instant.now();
        long t0 = System.nanoTime();
        FetchResult result;
        try {
            var adapter = adapters.find(source.type())
                    .orElseThrow(() -> new IllegalStateException("no adapter for " + source.type()));
            // Every request an adapter makes waits for its host's token bucket.
            HttpFetcher limited = (uri, headers) -> {
                rateLimiter.acquire(uri.getHost());
                return http.get(uri, headers);
            };
            result = adapter.fetch(source, new FetchContext(limited, !dryRun));
        } catch (IllegalArgumentException e) {
            result = new FetchResult.Failure("bad source config: " + e.getMessage(), false, null, null);
        } catch (RuntimeException e) {
            result = new FetchResult.Failure(e.toString(), true, null, null);
        }

        PollOutcome outcome;
        try {
            outcome = switch (result) {
                case FetchResult.NotModified nm -> notModified(source, started, t0, dryRun);
                case FetchResult.Success s -> success(source, s, started, t0, dryRun);
                case FetchResult.Failure f -> failure(source, f, started, t0, dryRun);
            };
        } catch (RuntimeException e) {
            // Pipeline/DB problem: treat as a transient failure of this poll.
            outcome = failure(source, new FetchResult.Failure("pipeline: " + e, true, null, null), started, t0, dryRun);
        }
        log(outcome);
        return outcome;
    }

    private PollOutcome notModified(CompanySource s, Instant started, long t0, boolean dryRun) {
        long ms = elapsedMs(t0);
        if (!dryRun) {
            sources.markSuccess(s.id(), s.etag(), s.lastModified(), null, null,
                    timing.nextAfterSuccess(s.tier(), Instant.now()));
            runs.record(s.id(), started, ms, PollOutcome.Kind.NOT_MODIFIED, 304, s.lastJobCount(), 0, 0, null);
        }
        return new PollOutcome(s, PollOutcome.Kind.NOT_MODIFIED, 304, ms, null, null);
    }

    private PollOutcome success(CompanySource s, FetchResult.Success r, Instant started, long t0, boolean dryRun) {
        JobPipeline.Result p = pipeline.process(s, r.jobs(), r.complete(), dryRun);
        long ms = elapsedMs(t0);
        if (!dryRun) {
            sources.markSuccess(s.id(), r.etag(), r.lastModified(), p.snapshotHash(), p.listed(),
                    timing.nextAfterSuccess(s.tier(), Instant.now()));
            runs.record(s.id(), started, ms, PollOutcome.Kind.SUCCESS, r.httpStatus(), p.listed(), p.newJobs(),
                    p.closed(), null);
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

    private PollOutcome failure(CompanySource s, FetchResult.Failure f, Instant started, long t0, boolean dryRun) {
        long ms = elapsedMs(t0);
        if (!dryRun) {
            int errors = s.consecutiveErrors() + 1;
            SourceStatus status = statusAfterFailure(s.status(), errors, f.retryable());
            Instant next = timing.nextAfterFailure(errors, f.retryAfter(), Instant.now());
            sources.markFailure(s.id(), errors, status, f.reason(), next);
            runs.record(s.id(), started, ms, PollOutcome.Kind.FAILURE, f.httpStatus(), null, 0, 0, f.reason());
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
        }
    }

    private static long elapsedMs(long t0) {
        return Duration.ofNanos(System.nanoTime() - t0).toMillis();
    }
}
