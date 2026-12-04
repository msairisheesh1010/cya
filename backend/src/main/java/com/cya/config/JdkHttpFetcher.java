package com.cya.config;

import com.cya.adapters.HttpFetcher;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * {@link HttpFetcher} over {@code java.net.http.HttpClient} (HTTP/2, connection pooling). Adds a descriptive
 * User-Agent with a contact address and asks for gzip (job boards are multi-MB JSON; gzip cuts that ~6x).
 * Blocking calls are fine: pollers run on virtual threads.
 */
@Component
public class JdkHttpFetcher implements HttpFetcher {

    private final HttpClient client;
    private final HttpProperties props;
    private final String userAgent;

    public JdkHttpFetcher(HttpProperties props, CyaProperties cya) {
        this.props = props;
        this.userAgent = "CyaJobTracker/0.1 (+mailto:" + cya.contactEmail() + ")";
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(props.connectTimeout())
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public HttpResult get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        return send(request(uri, headers).GET());
    }

    @Override
    public HttpResult post(URI uri, Map<String, String> headers, String jsonBody)
            throws IOException, InterruptedException {
        var req = request(uri, headers).POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (!headers.containsKey("Content-Type")) req.header("Content-Type", "application/json");
        return send(req);
    }

    private HttpRequest.Builder request(URI uri, Map<String, String> headers) {
        var req = HttpRequest.newBuilder(uri)
                .timeout(props.requestTimeout())
                .header("User-Agent", userAgent)
                .header("Accept-Encoding", "gzip");
        if (!headers.containsKey("Accept")) req.header("Accept", "application/json, text/html;q=0.9, */*;q=0.8");
        headers.forEach(req::header);
        return req;
    }

    private HttpResult send(HttpRequest.Builder req) throws IOException, InterruptedException {
        HttpResponse<InputStream> res = client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        byte[] bytes;
        try (InputStream in = res.body()) {
            bytes = in.readAllBytes();
        }
        boolean gzip = res.headers().firstValue("content-encoding")
                .map(v -> v.toLowerCase(Locale.ROOT).contains("gzip")).orElse(false);
        if (gzip && bytes.length > 0) {
            try (var in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                bytes = in.readAllBytes();
            }
        }

        var flat = new HashMap<String, String>();
        res.headers().map().forEach((k, v) -> {
            if (!v.isEmpty()) flat.put(k.toLowerCase(Locale.ROOT), v.getFirst());
        });
        return new HttpResult(res.statusCode(), new String(bytes, StandardCharsets.UTF_8), flat, res.uri());
    }
}
