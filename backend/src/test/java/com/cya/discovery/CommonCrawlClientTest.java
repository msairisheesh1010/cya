package com.cya.discovery;

import com.cya.adapters.HttpFetcher;
import com.cya.adapters.HttpFetcher.HttpResult;
import com.cya.config.DiscoveryProperties;
import com.cya.config.PollingProperties;
import com.cya.polling.HostRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Recorded-shape CDX responses; no network. Sleeps are recorded instead of slept. */
class CommonCrawlClientTest {

    /** Answers each request with the next queued response (an HttpResult or an IOException). */
    static final class ScriptedHttp implements HttpFetcher {
        final Deque<Object> script = new ArrayDeque<>();
        final List<URI> requests = new ArrayList<>();

        ScriptedHttp then(int status, String body) {
            script.add(new HttpResult(status, body, Map.of()));
            return this;
        }

        ScriptedHttp thenFail(IOException e) {
            script.add(e);
            return this;
        }

        @Override
        public HttpResult get(URI uri, Map<String, String> headers) throws IOException {
            requests.add(uri);
            Object next = script.removeFirst();
            if (next instanceof IOException e) throw e;
            return (HttpResult) next;
        }
    }

    private final List<Duration> sleeps = new ArrayList<>();
    private final DiscoveryProperties props = new DiscoveryProperties("https://index.test", 2, Duration.ofSeconds(90),
            3, 3, 6, List.of());

    private CommonCrawlClient client(ScriptedHttp http) {
        var limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4, Duration.ofMinutes(10),
                null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
                new PollingProperties.RateLimit(1000, 1000, Map.of(), Map.of())));
        return new CommonCrawlClient(http, limiter, props, new ObjectMapper(), sleeps::add);
    }

    @Test
    void listsNewestCrawls() throws Exception {
        var http = new ScriptedHttp().then(200, """
                [{"id":"CC-MAIN-2026-47","cdx-api":"https://index.test/CC-MAIN-2026-47-index"},
                 {"id":"CC-MAIN-2026-43","cdx-api":"https://index.test/CC-MAIN-2026-43-index"},
                 {"id":"CC-MAIN-2026-39","cdx-api":"https://index.test/CC-MAIN-2026-39-index"}]""");
        var crawls = client(http).latestCrawls(2);
        assertThat(crawls).extracting(CommonCrawlClient.Crawl::id).containsExactly("CC-MAIN-2026-47", "CC-MAIN-2026-43");
        assertThat(http.requests.getFirst().toString()).isEqualTo("https://index.test/collinfo.json");
    }

    @Test
    void pageCountAndUrls() throws Exception {
        var crawl = new CommonCrawlClient.Crawl("CC-MAIN-2026-47", "https://index.test/CC-MAIN-2026-47-index");
        var http = new ScriptedHttp()
                .then(200, "{\"pages\": 22, \"pageSize\": 1, \"blocks\": 22}")
                .then(200, """
                        {"url": "https://jobs.lever.co/palantir/abc"}
                        {"url": "https://jobs.lever.co/zoox"}
                        """);
        var c = client(http);
        assertThat(c.numPages(crawl, "jobs.lever.co")).isEqualTo(22);
        assertThat(c.pageUrls(crawl, "jobs.lever.co", 3))
                .containsExactly("https://jobs.lever.co/palantir/abc", "https://jobs.lever.co/zoox");
        assertThat(http.requests.get(1).toString())
                .isEqualTo("https://index.test/CC-MAIN-2026-47-index?url=jobs.lever.co%2F*&output=json&fl=url&page=3");
    }

    @Test
    void noCapturesIsEmpty() throws Exception {
        var crawl = new CommonCrawlClient.Crawl("c", "https://index.test/c-index");
        var http = new ScriptedHttp().then(404, "No Captures found").then(404, "No Captures found");
        assertThat(client(http).numPages(crawl, "jobs.lever.co")).isZero();
        assertThat(client(http).pageUrls(crawl, "jobs.lever.co", 0)).isEmpty();
    }

    @Test
    void retriesServerErrorsAndTimeoutsWithBackoff() throws Exception {
        var crawl = new CommonCrawlClient.Crawl("c", "https://index.test/c-index");
        var http = new ScriptedHttp()
                .then(502, "Bad Gateway")
                .thenFail(new java.net.http.HttpTimeoutException("request timed out"))
                .then(200, "{\"pages\": 3}");
        assertThat(client(http).numPages(crawl, "jobs.ashbyhq.com")).isEqualTo(3);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(10));
    }

    @Test
    void truncatedBodyIsRetried() throws Exception {
        // Seen live: a 200 whose body is cut off mid-line ("unexpected end-of-input").
        var crawl = new CommonCrawlClient.Crawl("c", "https://index.test/c-index");
        var http = new ScriptedHttp()
                .then(200, "{\"url\": \"https://jobs.lever.co/zoox\"}\n{\"url\": \"https://jobs.lev")
                .then(200, "{\"url\": \"https://jobs.lever.co/zoox\"}\n{\"url\": \"https://jobs.lever.co/ramp\"}\n");
        assertThat(client(http).pageUrls(crawl, "jobs.lever.co", 0))
                .containsExactly("https://jobs.lever.co/zoox", "https://jobs.lever.co/ramp");
        assertThat(sleeps).containsExactly(Duration.ofSeconds(5));
    }

    @Test
    void givesUpAfterMaxAttempts() {
        var crawl = new CommonCrawlClient.Crawl("c", "https://index.test/c-index");
        var http = new ScriptedHttp().then(503, "").then(503, "").then(503, "");
        assertThatThrownBy(() -> client(http).pageUrls(crawl, "jobs.lever.co", 0))
                .isInstanceOf(CommonCrawlClient.CdxException.class).hasMessageContaining("HTTP 503");
        assertThat(http.requests).hasSize(3);
    }

    @Test
    void doesNotRetryOtherClientErrors() {
        var crawl = new CommonCrawlClient.Crawl("c", "https://index.test/c-index");
        var http = new ScriptedHttp().then(400, "bad query");
        assertThatThrownBy(() -> client(http).pageUrls(crawl, "jobs.lever.co", 0))
                .isInstanceOf(CommonCrawlClient.CdxException.class);
        assertThat(http.requests).hasSize(1);
        assertThat(sleeps).isEmpty();
    }
}
