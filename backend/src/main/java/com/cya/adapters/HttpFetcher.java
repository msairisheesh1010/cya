package com.cya.adapters;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;

/** Minimal HTTP abstraction so adapters can be tested with recorded fixtures and the poller can rate-limit. */
public interface HttpFetcher {

    HttpResult get(URI uri, Map<String, String> headers) throws IOException, InterruptedException;

    /** POST with a JSON body (Workday, Workable). Implementations that only serve GET fixtures may not support it. */
    default HttpResult post(URI uri, Map<String, String> headers, String jsonBody)
            throws IOException, InterruptedException {
        throw new UnsupportedOperationException("POST not supported by " + getClass().getSimpleName());
    }

    /**
     * A fully-read response. Header names are lower-cased.
     *
     * @param uri the URI that answered, after redirects (null when unknown, e.g. in fixtures)
     */
    record HttpResult(int status, String body, Map<String, String> headers, URI uri) {

        public HttpResult(int status, String body, Map<String, String> headers) {
            this(status, body, headers, null);
        }

        public HttpResult {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
        }

        public String header(String name) {
            return headers.get(name.toLowerCase());
        }

        /** Retry-After as seconds or an HTTP date; empty if absent or unparseable. */
        public Optional<Duration> retryAfter() {
            String v = header("retry-after");
            if (v == null || v.isBlank()) return Optional.empty();
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(v.trim())));
            } catch (NumberFormatException ignored) {
                try {
                    var at = ZonedDateTime.parse(v.trim(), DateTimeFormatter.RFC_1123_DATE_TIME);
                    var d = Duration.between(ZonedDateTime.now(at.getZone()), at);
                    return Optional.of(d.isNegative() ? Duration.ZERO : d);
                } catch (Exception e) {
                    return Optional.empty();
                }
            }
        }
    }
}
