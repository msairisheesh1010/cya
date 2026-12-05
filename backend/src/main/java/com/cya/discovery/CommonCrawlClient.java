package com.cya.discovery;

import com.cya.adapters.HttpFetcher;
import com.cya.adapters.HttpFetcher.HttpResult;
import com.cya.config.CyaProperties;
import com.cya.config.DiscoveryProperties;
import com.cya.config.HttpProperties;
import com.cya.config.JdkHttpFetcher;
import com.cya.polling.HostRateLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the Common Crawl CDX index (pywb). The service is shared, slow (5-15s per page) and returns
 * occasional 502/503s, so every call goes through the per-host rate limiter (0.5 req/s by default),
 * uses a long timeout, and retries with exponential backoff.
 */
@Component
public class CommonCrawlClient {

    private static final Logger log = LoggerFactory.getLogger(CommonCrawlClient.class);

    public record Crawl(String id, String cdxApi) {}

    /** The index could not be read after all retries. */
    public static class CdxException extends IOException {
        CdxException(String message) {
            super(message);
        }
    }

    interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final HttpFetcher http;
    private final HostRateLimiter rateLimiter;
    private final DiscoveryProperties props;
    private final ObjectMapper json;
    private final Sleeper sleeper;

    @Autowired
    public CommonCrawlClient(CyaProperties cya, HostRateLimiter rateLimiter, DiscoveryProperties props,
                             ObjectMapper json) {
        this(new JdkHttpFetcher(new HttpProperties(Duration.ofSeconds(10), props.requestTimeout()), cya),
                rateLimiter, props, json, d -> Thread.sleep(d.toMillis()));
    }

    CommonCrawlClient(HttpFetcher http, HostRateLimiter rateLimiter, DiscoveryProperties props, ObjectMapper json,
                      Sleeper sleeper) {
        this.http = http;
        this.rateLimiter = rateLimiter;
        this.props = props;
        this.json = json;
        this.sleeper = sleeper;
    }

    /** Newest {@code n} crawls, newest first. */
    public List<Crawl> latestCrawls(int n) throws IOException, InterruptedException {
        JsonNode arr = get(URI.create(props.indexBase() + "/collinfo.json"), res -> json.readTree(res.body()));
        var out = new ArrayList<Crawl>();
        for (JsonNode c : arr) {
            if (out.size() >= n) break;
            out.add(new Crawl(c.path("id").asText(), c.path("cdx-api").asText()));
        }
        return out;
    }

    /** Number of index pages holding URLs under {@code domain/}. */
    public int numPages(Crawl crawl, String domain) throws IOException, InterruptedException {
        return get(URI.create(crawl.cdxApi() + "?url=" + enc(domain + "/*") + "&output=json&showNumPages=true"),
                res -> res.status() == 404 ? 0 : json.readTree(res.body()).path("pages").asInt(0));
    }

    /** Index pages of an enterprise query: a host prefix, or a whole registered domain, optionally filtered. */
    public int numPages(Crawl crawl, DiscoveryProperties.IndexQuery q) throws IOException, InterruptedException {
        // showNumPages counts index blocks; the filter only applies when a page is read
        return get(URI.create(crawl.cdxApi() + "?" + selector(q) + "&output=json&showNumPages=true"),
                res -> res.status() == 404 ? 0 : json.readTree(res.body()).path("pages").asInt(0));
    }

    public List<String> pageUrls(Crawl crawl, DiscoveryProperties.IndexQuery q, int page)
            throws IOException, InterruptedException {
        String filter = q.filter() == null ? "" : "&filter=" + enc(q.filter());
        return get(URI.create(crawl.cdxApi() + "?" + selector(q) + "&output=json&fl=url" + filter + "&page=" + page),
                this::parseUrls);
    }

    static String selector(DiscoveryProperties.IndexQuery q) {
        return "domain".equals(q.matchType())
                ? "url=" + enc(q.url()) + "&matchType=domain"
                : "url=" + enc(q.url() + "/*");
    }

    /** Captured URLs on one index page (duplicates included; the caller dedupes tokens). */
    public List<String> pageUrls(Crawl crawl, String domain, int page) throws IOException, InterruptedException {
        return get(URI.create(crawl.cdxApi() + "?url=" + enc(domain + "/*") + "&output=json&fl=url&page=" + page),
                this::parseUrls);
    }

    List<String> parseUrls(HttpResult res) throws IOException {
        if (res.status() == 404) return List.of(); // "No Captures found"
        var urls = new ArrayList<String>();
        for (String line : res.body().split("\n")) {
            if (line.isBlank()) continue;
            String url = json.readTree(line).path("url").asText(null);
            if (url != null) urls.add(url);
        }
        return urls;
    }

    /** Parses a 200 or 404 response. A parse error (e.g. a body cut off mid-line) is retried like a network error. */
    interface BodyParser<T> {
        T parse(HttpResult res) throws IOException;
    }

    /**
     * GET with rate limiting and retries on network errors, unparseable bodies, 429 and 5xx.
     * 200 and 404 go to {@code parser}; the CDX server sometimes drops the connection mid-body with a 200.
     */
    <T> T get(URI uri, BodyParser<T> parser) throws IOException, InterruptedException {
        String lastError = null;
        for (int attempt = 1; attempt <= props.maxPageAttempts(); attempt++) {
            rateLimiter.acquire(uri.getHost());
            Duration wait = Duration.ofSeconds(Math.min(60, 5L << (attempt - 1)));
            try {
                HttpResult res = http.get(uri, Map.of());
                if (res.status() == 200 || res.status() == 404) return parser.parse(res);
                lastError = "HTTP " + res.status();
                if (res.status() != 429 && res.status() < 500) break; // other 4xx: retrying won't help
                Duration retryAfter = res.retryAfter().orElse(Duration.ZERO);
                if (retryAfter.compareTo(wait) > 0) wait = retryAfter;
            } catch (IOException e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            if (attempt < props.maxPageAttempts()) {
                log.info("cdx retry attempt={} waitSec={} error=\"{}\" url={}", attempt, wait.toSeconds(), lastError, uri);
                sleeper.sleep(wait);
            }
        }
        throw new CdxException(lastError + " after " + props.maxPageAttempts() + " attempts: " + uri);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
