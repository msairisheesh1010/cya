package com.cya.discovery;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.config.PollingProperties;
import com.cya.discovery.PlatformFingerprinter.Status;
import com.cya.discovery.PlatformSignals.Signal;
import com.cya.discovery.PlatformSignals.Where;
import com.cya.polling.HostRateLimiter;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.cya.adapters.AdapterTestSupport.fixture;
import static org.assertj.core.api.Assertions.assertThat;

class PlatformFingerprinterTest {

    private final HostRateLimiter limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofMinutes(10), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(1000, 1000, Map.of(), Map.of())));
    private final AtomicInteger browserLoads = new AtomicInteger();

    private PlatformFingerprinter fingerprinter(RoutedHttp http, BrowserCapture browser) {
        return new PlatformFingerprinter(http, limiter, new Robots(), browser, true);
    }

    private BrowserCapture noBrowser() {
        return url -> {
            browserLoads.incrementAndGet();
            throw new IllegalStateException("no browser in tests");
        };
    }

    @Test
    void aPastedPlatformUrlIsConclusiveWithoutAnyRequest() {
        var http = new RoutedHttp();
        var d = fingerprinter(http, noBrowser()).detect("capitalone.wd12.myworkdayjobs.com/Capital_One", true);
        assertThat(d.status()).isEqualTo(Status.RESOLVED);
        assertThat(d.sourceType()).isEqualTo(SourceType.WORKDAY);
        assertThat(d.config()).containsEntry("tenant", "capitalone").containsEntry("site", "Capital_One");
        assertThat(d.confidence()).isEqualTo(PlatformFingerprinter.Confidence.HIGH);
        assertThat(http.requests).isEmpty();
    }

    @Test
    void aCorporatePageThatLinksToWorkdayResolvesToWorkday() {
        var http = new RoutedHttp().robotsAllowAll().on("careers.acme.com", 200, """
                <html><body><h1>Careers at Acme</h1>
                <a href="https://acme.wd5.myworkdayjobs.com/en-US/External">Search jobs</a></body></html>""");
        var d = fingerprinter(http, noBrowser()).detect("https://careers.acme.com/", true);
        assertThat(d.status()).isEqualTo(Status.RESOLVED);
        assertThat(d.config()).isEqualTo(Map.of("host", "acme.wd5.myworkdayjobs.com", "tenant", "acme", "site", "External"));
        assertThat(d.confidence()).isEqualTo(PlatformFingerprinter.Confidence.MEDIUM);
        assertThat(browserLoads).hasValue(0);
    }

    @Test
    void redirectsAreFollowedAndTheLandingUrlCounts() {
        var http = new RoutedHttp().robotsAllowAll()
                .on((u, b) -> u.getHost().equals("www.acme.com"), 200, "<html></html>",
                        URI.create("https://jobs.jobvite.com/acme/jobs"));
        var d = fingerprinter(http, noBrowser()).detect("https://www.acme.com/careers", true);
        assertThat(d.finalUrl()).isEqualTo("https://jobs.jobvite.com/acme/jobs");
        assertThat(d.sourceType()).isEqualTo(SourceType.JOBVITE);
        assertThat(d.config()).isEqualTo(Map.of("company", "acme"));
    }

    @Test
    void followsASameSiteJobSearchLinkWhenTheFirstPageSaysNothing() {
        var http = new RoutedHttp().robotsAllowAll()
                .on((u, b) -> u.getPath().equals("/careers"), 200,
                        "<a href=\"https://jobs.acme.com/search\">Search all jobs</a>", null)
                .on((u, b) -> u.getHost().equals("jobs.acme.com"), 200,
                        "<iframe src=\"https://careers-acme.icims.com/jobs/search?in_iframe=1\"></iframe>", null);
        var d = fingerprinter(http, noBrowser()).detect("https://www.acme.com/careers", true);
        assertThat(d.sourceType()).isEqualTo(SourceType.ICIMS);
        assertThat(d.config()).isEqualTo(Map.of("host", "careers-acme.icims.com"));
        assertThat(d.notes()).anyMatch(n -> n.startsWith("followed job search link"));
    }

    @Test
    void aClientRenderedPageFallsBackToTheBrowsersNetworkRequests() {
        var http = new RoutedHttp().robotsAllowAll().on("careers.acme.com", 200, "<div id=root></div>");
        BrowserCapture browser = url -> {
            browserLoads.incrementAndGet();
            return new BrowserCapture.Capture(url, "<div id=root>Jobs</div>", List.of(
                    "https://careers.acme.com/static/app.js",
                    "https://jpmc.fa.oraclecloud.com/hcmRestApi/resources/latest/x",
                    "https://jpmc.fa.oraclecloud.com/hcmUI/CandidateExperience/en/sites/CX_1001/requisitions"));
        };
        var d = fingerprinter(http, browser).detect("https://careers.acme.com/", true);
        assertThat(d.usedBrowser()).isTrue();
        assertThat(d.sourceType()).isEqualTo(SourceType.ORACLE);
        assertThat(d.config()).isEqualTo(Map.of("host", "jpmc.fa.oraclecloud.com", "siteNumber", "CX_1001"));
    }

    @Test
    void aPlatformWithoutAnAdapterIsUnsupportedAndKeepsItsEvidence() {
        var http = new RoutedHttp().robotsAllowAll().on("careers.acme.com", 200,
                "<script src=\"https://cdn.phenompeople.com/CareerConnectResources/pcs/x.js\"></script>");
        var d = fingerprinter(http, noBrowser()).detect("https://careers.acme.com/", true);
        assertThat(d.status()).isEqualTo(Status.UNSUPPORTED);
        assertThat(d.platform()).isEqualTo(Platform.PHENOM);
        assertThat(d.sourceType()).isNull();
        assertThat(d.evidence()).anySatisfy(e -> assertThat(e.value()).contains("phenompeople"));
        assertThat(browserLoads).hasValue(1); // tried the browser for a pollable platform behind it
        assertThat(d.notes()).anyMatch(n -> n.startsWith("headless browser failed"));
    }

    @Test
    void robotsTxtIsHonoredForThePage() {
        var http = new RoutedHttp().on("/robots.txt", 200, "User-agent: *\nDisallow: /careers")
                .on("/careers", 200, "<a href=\"https://boards.greenhouse.io/acme\">jobs</a>");
        var d = fingerprinter(http, noBrowser()).detect("https://www.acme.com/careers", true);
        assertThat(d.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(http.count("GET", "/careers")).isZero();
        assertThat(browserLoads).hasValue(0);
    }

    @Test
    void nothingFound() {
        var http = new RoutedHttp().robotsAllowAll().on("acme.com", 200, "<p>We are hiring! Email jobs@acme.com</p>");
        var d = fingerprinter(http, noBrowser()).detect("https://acme.com/careers", false);
        assertThat(d.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(d.platform()).isNull();
        assertThat(browserLoads).hasValue(0); // browser not allowed for this call
    }

    @Test
    void scoringPrefersAPollablePlatformAtLinkStrengthOverAnUnsupportedHost() {
        var phenomHost = new Signal(Platform.PHENOM, Where.FINAL_URL, "https://acme.phenompeople.com", null);
        var workdayLink = new Signal(Platform.WORKDAY, Where.LINK, "x",
                Map.of("host", "acme.wd5.myworkdayjobs.com", "tenant", "acme", "site", "Ext"));
        assertThat(PlatformFingerprinter.choose(List.of(phenomHost, workdayLink)).platform()).isEqualTo(Platform.WORKDAY);

        // ... but a stray inline mention does not override what the page clearly is
        var inline = new Signal(Platform.WORKDAY, Where.INLINE, "x", workdayLink.config());
        assertThat(PlatformFingerprinter.choose(List.of(phenomHost, inline)).platform()).isEqualTo(Platform.PHENOM);

        // the config most signals agree on wins
        var other = new Signal(Platform.WORKDAY, Where.LINK, "y",
                Map.of("host", "acme.wd5.myworkdayjobs.com", "tenant", "acme", "site", "Students"));
        assertThat(PlatformFingerprinter.choose(List.of(other, workdayLink, workdayLink)).config())
                .containsEntry("site", "Ext");
    }
}
