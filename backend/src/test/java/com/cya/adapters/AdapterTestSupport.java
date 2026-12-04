package com.cya.adapters;

import com.cya.registry.CompanySource;
import com.cya.registry.PollTier;
import com.cya.registry.SourceStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Fixtures and fakes shared by adapter tests. No test ever touches the network. */
public final class AdapterTestSupport {

    public static final ObjectMapper JSON = new ObjectMapper();

    private AdapterTestSupport() {}

    public static String fixture(String path) {
        try (InputStream in = AdapterTestSupport.class.getResourceAsStream("/fixtures/" + path)) {
            if (in == null) throw new IllegalArgumentException("missing fixture " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static CompanySource source(SourceType type, String configJson, String etag) {
        try {
            return new CompanySource(1, 1, "Test Co", type.name().toLowerCase() + ":test", type,
                    JSON.readTree(configJson), PollTier.WARM, null, etag, null, null, null, null, 0,
                    SourceStatus.ACTIVE);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns a canned response and remembers every request. */
    public static final class FakeHttp implements HttpFetcher {
        public record Request(URI uri, Map<String, String> headers) {}

        public final List<Request> requests = new ArrayList<>();
        private final HttpResult response;
        private final IOException error;

        public FakeHttp(int status, String body, Map<String, String> headers) {
            this.response = new HttpResult(status, body, headers);
            this.error = null;
        }

        public FakeHttp(IOException error) {
            this.response = null;
            this.error = error;
        }

        @Override
        public HttpResult get(URI uri, Map<String, String> headers) throws IOException {
            requests.add(new Request(uri, Map.copyOf(headers)));
            if (error != null) throw error;
            return response;
        }
    }

    /** A source with a last successful poll, for adapters that stop paging early. */
    public static CompanySource syncedSource(SourceType type, String configJson, java.time.Instant lastSuccessAt) {
        try {
            return new CompanySource(1, 1, "Test Co", type.name().toLowerCase() + ":test", type,
                    JSON.readTree(configJson), PollTier.WARM, null, null, null, null, lastSuccessAt, 10, 0,
                    SourceStatus.ACTIVE);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Answers each request with the first route whose predicate matches (URL, and body for POST), and records
     * every request. Unmatched requests get 404, like a real server.
     */
    public static final class RoutedHttp implements HttpFetcher {
        public record Request(String method, URI uri, String body) {}

        private record Route(java.util.function.BiPredicate<URI, String> when, HttpResult response) {}

        public final List<Request> requests = new ArrayList<>();
        private final List<Route> routes = new ArrayList<>();

        public RoutedHttp on(String urlContains, int status, String body) {
            return on((u, b) -> u.toString().contains(urlContains), status, body, null);
        }

        public RoutedHttp on(java.util.function.BiPredicate<URI, String> when, int status, String body, URI finalUri) {
            routes.add(new Route(when, new HttpResult(status, body, Map.of(), finalUri)));
            return this;
        }

        public RoutedHttp robotsAllowAll() {
            return on("/robots.txt", 404, "");
        }

        private HttpResult answer(URI uri, String body) {
            for (Route r : routes) if (r.when().test(uri, body)) return r.response();
            return new HttpResult(404, "", Map.of(), uri);
        }

        @Override
        public HttpResult get(URI uri, Map<String, String> headers) {
            requests.add(new Request("GET", uri, null));
            return answer(uri, null);
        }

        @Override
        public HttpResult post(URI uri, Map<String, String> headers, String body) {
            requests.add(new Request("POST", uri, body));
            return answer(uri, body);
        }

        public long count(String method, String urlContains) {
            return requests.stream().filter(r -> r.method().equals(method) && r.uri().toString().contains(urlContains))
                    .count();
        }
    }

    /** Details stub: which ids are stored, and which ids the planner wants details for. */
    public static com.cya.adapters.Details details(java.util.Set<String> known, java.util.Set<String> want) {
        return new com.cya.adapters.Details() {
            public boolean known(String id) {
                return known.contains(id);
            }

            public boolean want(String id, String title, String signature) {
                return want.contains(id);
            }
        };
    }
}
