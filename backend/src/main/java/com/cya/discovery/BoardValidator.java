package com.cya.discovery;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.HttpFetcher;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.cya.pipeline.Normalizer;
import com.cya.polling.HostRateLimiter;
import com.cya.registry.CompanySource;
import com.cya.registry.PollTier;
import com.cya.registry.SourceStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * Checks that a discovered token is a live board with jobs, using the real adapter in light mode
 * (no descriptions) through the per-host rate limiter. Also counts US jobs with the real pipeline
 * parser so tiering and the report can tell US hirers apart.
 */
@Component
public class BoardValidator {

    public enum Status { VALID, EMPTY, NOT_FOUND, ERROR }

    public record Result(Status status, Integer jobCount, Integer usJobCount, String companyName, String error) {
        static Result of(Status s, String error) {
            return new Result(s, null, null, null, error);
        }
    }

    private final AdapterRegistry adapters;
    private final HttpFetcher http;
    private final HostRateLimiter rateLimiter;
    private final Normalizer normalizer;
    private final ObjectMapper json;

    /** The API host a board of this ATS calls (its rate-limit group). */
    public String host(SourceType ats) {
        return adapters.find(ats).map(a -> a.apiHost()).orElse(null);
    }

    public BoardValidator(AdapterRegistry adapters, HttpFetcher http, HostRateLimiter rateLimiter,
                          Normalizer normalizer, ObjectMapper json) {
        this.adapters = adapters;
        this.http = http;
        this.rateLimiter = rateLimiter;
        this.normalizer = normalizer;
        this.json = json;
    }

    public Result validate(SourceType ats, String token) {
        return validate(ats, token, null);
    }

    /** @param pacer shared by concurrent validations to keep them within a share of each host; null = none */
    public Result validate(SourceType ats, String token, com.cya.polling.HostPacer pacer) {
        var adapter = adapters.find(ats).orElseThrow(() -> new IllegalArgumentException("no adapter for " + ats));
        HttpFetcher limited = new com.cya.polling.RateLimitedHttp(http, rateLimiter, pacer);
        FetchResult result;
        try {
            var source = new CompanySource(0, 0, token, BoardConfigs.sourceKey(ats, token), ats,
                    json.readTree(BoardConfigs.configJson(ats, token)), PollTier.COLD, null, null, null, null, null,
                    null, 0, SourceStatus.ACTIVE);
            result = adapter.fetch(source, new FetchContext(limited, false, false));
        } catch (Exception e) {
            return Result.of(Status.ERROR, e.toString());
        }

        return switch (result) {
            case FetchResult.Success s when s.jobs().isEmpty() -> Result.of(Status.EMPTY, null);
            case FetchResult.Success s -> valid(s, token);
            // 404/410 = no such board; 401/403 = blocked/private. Neither improves on retry.
            case FetchResult.Failure f when !f.retryable() -> Result.of(Status.NOT_FOUND, f.reason());
            case FetchResult.Failure f -> Result.of(Status.ERROR, f.reason());
            case FetchResult.NotModified nm -> Result.of(Status.ERROR, "unexpected 304 on unconditional request");
        };
    }

    private Result valid(FetchResult.Success s, String token) {
        int us = 0;
        String name = null;
        for (RawJob raw : s.jobs()) {
            if (name == null) name = raw.extra(RawJob.Extra.COMPANY_NAME);
            try {
                if (normalizer.normalize(raw).us()) us++;
            } catch (RuntimeException ignored) {
                // a malformed posting doesn't invalidate the board
            }
        }
        return new Result(Status.VALID, s.jobs().size(), us, name != null ? name : BoardConfigs.humanize(token), null);
    }
}
