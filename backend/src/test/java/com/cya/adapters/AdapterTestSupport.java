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
}
