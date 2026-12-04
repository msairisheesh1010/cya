package com.cya.adapters;

import com.cya.adapters.HttpFetcher.HttpResult;

import java.io.IOException;

/**
 * Plumbing for adapters that make several requests per fetch (paged lists, per-job details): one place that
 * turns exceptions and non-2xx list responses into a {@link FetchResult}.
 */
public final class AdapterIo {

    private AdapterIo() {}

    /** The body of a fetch; may throw {@link Stop} to end it with a given result. */
    @FunctionalInterface
    public interface Body {
        FetchResult run() throws IOException, InterruptedException;
    }

    /** Ends a fetch early with this result (a list page answered 404, 429, 5xx...). */
    public static final class Stop extends RuntimeException {
        private final FetchResult result;

        public Stop(FetchResult result) {
            super(null, null, false, false);
            this.result = result;
        }
    }

    public static FetchResult guard(Body body) {
        try {
            return body.run();
        } catch (Stop s) {
            return s.result;
        } catch (IOException e) {
            return FetchResult.Failure.of(e.getClass().getSimpleName() + ": " + e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FetchResult.Failure.of("interrupted", true);
        }
    }

    /** A list response that must be 2xx; anything else ends the fetch with the matching failure. */
    public static HttpResult ok(HttpResult res) {
        var early = HttpResponses.nonSuccess(res);
        if (early.isPresent()) throw new Stop(early.get());
        return res;
    }

    /**
     * Per-job detail requests of one fetch. A detail that fails (job just closed, odd page) only leaves that job
     * without its detail; a 429 or 5xx means the host wants us to slow down, so no further detail is requested in
     * this fetch (the list itself still counts as a successful poll).
     */
    public static final class DetailGate {
        private boolean open = true;
        private int failures;

        /** The detail body, or null if it failed or details are paused. */
        public String fetch(Request request) throws InterruptedException {
            if (!open) return null;
            try {
                HttpResult res = request.send();
                if (res.status() / 100 == 2) return res.body();
                failures++;
                if (res.status() == 429 || res.status() >= 500) open = false;
                return null;
            } catch (IOException e) {
                failures++;
                if (failures >= 3) open = false;
                return null;
            }
        }

        public boolean open() {
            return open;
        }

        public int failures() {
            return failures;
        }
    }

    @FunctionalInterface
    public interface Request {
        HttpResult send() throws IOException, InterruptedException;
    }
}
