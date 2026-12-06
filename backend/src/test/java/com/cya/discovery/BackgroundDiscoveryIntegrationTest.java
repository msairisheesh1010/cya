package com.cya.discovery;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.adapters.workday.WorkdayAdapter;
import com.cya.config.DiscoveryProperties;
import com.cya.config.PollingProperties;
import com.cya.pipeline.LocationParser;
import com.cya.pipeline.Normalizer;
import com.cya.polling.BaselineAdmission;
import com.cya.polling.FullSyncGate;
import com.cya.polling.HostRateLimiter;
import com.cya.polling.PollCost;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Discovery inside `./cya run`: crawl (index down here), validate only where the validation share fits next to
 * polling, register as QUEUED, release the reservations.
 */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BackgroundDiscoveryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    JdbcClient jdbc;
    @Autowired
    JdbcTemplate template;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WORKDAY = ".myworkdayjobs.com";
    private static final String SITE = "wd1.myworkdaysite.com";

    private final PollingProperties polling = new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofHours(2), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(1000, 1000, Map.of(WORKDAY, new PollingProperties.HostLimit(1000, 1000)),
                    Map.of(WORKDAY, new PollingProperties.HostLimit(5000, 5000))));
    private final HostRateLimiter limiter = new HostRateLimiter(polling);
    private final DiscoveryProperties props = new DiscoveryProperties(null, 1, null, 3, 3, 2, List.of());
    private final PollCost noCosts = new PollCost(null, null, null, null) {
        @Override
        public List<SourceCost> all() {
            return List.of();
        }
    };
    private final FullSyncGate gate = new FullSyncGate(limiter, noCosts, polling, props);

    @Test
    void validatesWhereTheShareFitsRegistersAndReleases() throws Exception {
        var repo = new DiscoveryRepository(jdbc, template);
        var http = new RoutedHttp()
                .on("/wday/cxs/bgacme/External/jobs", 200, "{\"total\":30,\"facets\":[{\"facetParameter\":\"Location_Country\","
                        + "\"values\":[{\"descriptor\":\"United States of America\",\"id\":\"us\",\"count\":30}]}],"
                        + "\"jobPostings\":[{\"title\":\"Engineer\",\"externalPath\":\"/job/Austin-TX/Engineer_R1\",\"locationsText\":\"Austin, TX\"}]}")
                .on("/wday/cxs/bgacme/External/job/Austin-TX/Engineer_R1", 200,
                        "{\"hiringOrganization\":{\"name\":\"Bgacme Corp\"}}");
        var adapters = new AdapterRegistry(List.of(new WorkdayAdapter(JSON)));
        var robots = new Robots();
        var probe = new SourceProbe(adapters, http, limiter, new Normalizer(new LocationParser()), JSON, robots);
        BrowserCapture noBrowser = url -> {
            throw new IllegalStateException("no browser in tests");
        };
        var cdxDown = new CommonCrawlClient(http, limiter, props, JSON, d -> { }) {
            @Override
            public List<Crawl> latestCrawls(int n) throws IOException {
                throw new IOException("HTTP 504 (test)");
            }
        };
        var discovery = new EnterpriseDiscovery(cdxDown, repo, probe,
                new PlatformFingerprinter(http, limiter, robots, noBrowser, false), http, limiter, robots, JSON, props,
                null, null, null);
        var admission = new BaselineAdmission(jdbc, gate, adapters, JSON, props, false);

        repo.addEnterpriseBoards(SourceType.WORKDAY, Map.of(
                "workday:bgacme/external", "{\"host\":\"bgacme.wd5.myworkdayjobs.com\",\"tenant\":\"bgacme\",\"site\":\"External\"}",
                "workday:bgsite/x", "{\"host\":\"" + SITE + "\",\"tenant\":\"bgsite\",\"site\":\"x\"}"), "CC-TEST");
        // regular polls already use 75% of the myworkdaysite host: no room for 10% more
        assertThat(gate.tryReserve(SITE, 0.75)).isTrue();

        var bg = new BackgroundDiscovery(discovery, repo, gate, admission, limiter, props, true, true, 0.1,
                java.time.DayOfWeek.SUNDAY);
        var done = bg.runOnce(new BackgroundDiscovery.Status(BackgroundDiscovery.State.RUNNING, "test", Instant.now(),
                null, null, null, null, List.of(), List.of(), null));

        assertThat(done.state()).isEqualTo(BackgroundDiscovery.State.DONE);
        assertThat(done.crawl().indexUnavailable()).isTrue(); // the crawl failing doesn't stop validation
        assertThat(done.validatedGroups()).containsExactly(WORKDAY);
        assertThat(done.deferredGroups()).containsExactly(SITE);
        assertThat(done.validate().byStatus()).containsExactly(Map.entry("VALID", 1));
        assertThat(done.register().queued()).isEqualTo(1);
        assertThat(bg.status()).isEqualTo(done);

        assertThat(jdbc.sql("SELECT status FROM company_sources WHERE source_key = 'workday:bgacme/external'")
                .query(String.class).single()).isEqualTo("QUEUED"); // run's admission starts its first sync
        assertThat(jdbc.sql("SELECT status FROM discovered_boards WHERE token = 'workday:bgsite/x'")
                .query(String.class).single()).isEqualTo("PENDING"); // next run
        assertThat(gate.reservedShare(WORKDAY)).isZero(); // released
        assertThat(gate.reservedShare(SITE)).isEqualTo(0.75); // the other holder's reservation is untouched
    }

    @Test
    void greenhouseBoardsAreValidatedWithinTheirShareAndQueued() throws Exception {
        var repo = new DiscoveryRepository(jdbc, template);
        var http = new RoutedHttp()
                .on("boards-api.greenhouse.io/v1/boards/bgghacme/jobs", 200, "{\"jobs\":[{\"id\":11,"
                        + "\"title\":\"Backend Engineer\",\"absolute_url\":\"https://boards.greenhouse.io/bgghacme/jobs/11\","
                        + "\"location\":{\"name\":\"Austin, TX\"},\"updated_at\":\"2026-12-01T10:00:00-05:00\"}]}")
                .on("boards-api.greenhouse.io/v1/boards/bgghfull/jobs", 200, "{\"jobs\":[{\"id\":12,"
                        + "\"title\":\"Engineer\",\"absolute_url\":\"https://x/12\",\"location\":{\"name\":\"Remote - US\"}}]}");
        var adapters = new AdapterRegistry(List.of(new WorkdayAdapter(JSON),
                new com.cya.adapters.greenhouse.GreenhouseAdapter(JSON)));
        var validator = new BoardValidator(adapters, http, limiter, new Normalizer(new LocationParser()), JSON);
        var cdxDown = new CommonCrawlClient(http, limiter, props, JSON, d -> { }) {
            @Override
            public List<Crawl> latestCrawls(int n) throws IOException {
                throw new IOException("HTTP 504 (test)");
            }
        };
        var robots = new Robots();
        BrowserCapture noBrowser = url -> {
            throw new IllegalStateException("no browser in tests");
        };
        var enterprise = new EnterpriseDiscovery(cdxDown, repo,
                new SourceProbe(adapters, http, limiter, new Normalizer(new LocationParser()), JSON, robots),
                new PlatformFingerprinter(http, limiter, robots, noBrowser, false), http, limiter, robots, JSON, props,
                null, null, null);
        var ats = new CommonCrawlDiscovery(cdxDown, repo, validator, null, null, props, polling);
        var admission = new BaselineAdmission(jdbc, gate, adapters, JSON, props, false);

        repo.addTokens(SourceType.GREENHOUSE, new java.util.LinkedHashSet<>(List.of("bgghacme")), "CC-TEST");
        var bg = new BackgroundDiscovery(enterprise, ats, validator, repo, gate, admission, limiter, props, true, true,
                0.1, java.time.DayOfWeek.SUNDAY);
        var done = bg.runOnce(new BackgroundDiscovery.Status(BackgroundDiscovery.State.RUNNING, "test", Instant.now(),
                null, null, null, null, List.of(), List.of(), null));

        assertThat(done.state()).isEqualTo(BackgroundDiscovery.State.DONE);
        assertThat(done.ats().crawlError()).contains("504"); // the index being down doesn't stop validation
        assertThat(done.validatedGroups()).contains("boards-api.greenhouse.io");
        assertThat(done.ats().validate().byStatus()).containsEntry(BoardValidator.Status.VALID, 1);
        assertThat(done.ats().register().created()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT status || '/' || us_jobs_estimate FROM company_sources WHERE source_key = 'greenhouse:bgghacme'")
                .query(String.class).single()).isEqualTo("QUEUED/1"); // admission paces its first sync
        assertThat(http.requests).anyMatch(r -> r.uri().toString().contains("bgghacme"));
        assertThat(gate.reservedShare("boards-api.greenhouse.io")).isZero();

        // Greenhouse already at 75%: no room for the 10% validation share, the board waits for the next run
        repo.addTokens(SourceType.GREENHOUSE, new java.util.LinkedHashSet<>(List.of("bgghfull")), "CC-TEST");
        assertThat(gate.tryReserve("boards-api.greenhouse.io", 0.75)).isTrue();
        var second = bg.runOnce(new BackgroundDiscovery.Status(BackgroundDiscovery.State.RUNNING, "test", Instant.now(),
                null, null, null, null, List.of(), List.of(), null));
        assertThat(second.deferredGroups()).contains("boards-api.greenhouse.io");
        assertThat(jdbc.sql("SELECT status FROM discovered_boards WHERE token = 'bgghfull'").query(String.class).single())
                .isEqualTo("PENDING");
        assertThat(http.requests).noneMatch(r -> r.uri().toString().contains("bgghfull"));
        gate.release("boards-api.greenhouse.io", 0.75);
    }

    @Test
    void dailyWhilePagesAreLeftThenWeekly() {
        var repo = new DiscoveryRepository(jdbc, template);
        var workday = new DiscoveryProperties.IndexQuery("myworkdayjobs.com", "domain", null, SourceType.WORKDAY,
                null, List.of("wd1.myworkdayjobs.com"));
        var withQueries = new DiscoveryProperties(null, 1, null, 3, 3, 2, List.of(), List.of(workday), null);
        var bg = new BackgroundDiscovery(null, repo, gate, null, limiter, withQueries, true, true, 0.1,
                java.time.DayOfWeek.SUNDAY);
        var monday = java.time.DayOfWeek.MONDAY;

        template.update("DELETE FROM discovery_pages");
        repo.addPages("CC-2026-40", "*.myworkdayjobs.com", 2);
        repo.addPages("CC-2026-40", "jobs.example-ats.io", 1); // a domain neither query list has: doesn't count
        assertThat(bg.runToday(monday)).isTrue();
        assertThat(bg.scheduleMode()).isEqualTo("daily");

        // one page read, the other failed with attempts left: still daily
        template.update("UPDATE discovery_pages SET status='DONE', attempts=1 WHERE domain='*.myworkdayjobs.com' AND page=0");
        template.update("UPDATE discovery_pages SET status='FAILED', attempts=2 WHERE domain='*.myworkdayjobs.com' AND page=1");
        assertThat(bg.runToday(monday)).isTrue();

        // out of attempts (3): nothing left of this schedule's queries -> weekly
        template.update("UPDATE discovery_pages SET attempts=3 WHERE domain='*.myworkdayjobs.com' AND page=1");
        assertThat(bg.runToday(monday)).isFalse();
        assertThat(bg.runToday(java.time.DayOfWeek.SUNDAY)).isTrue();
        assertThat(bg.scheduleMode()).isEqualTo("weekly");

        // a fallback query's pages count; a newer crawl's pages put it back on daily
        repo.addPages("CC-2026-40", "*.wd1.myworkdayjobs.com", 1);
        assertThat(bg.runToday(monday)).isTrue();
        template.update("UPDATE discovery_pages SET status='DONE' WHERE domain='*.wd1.myworkdayjobs.com'");
        assertThat(bg.runToday(monday)).isFalse();
        repo.addPages("CC-2026-44", "*.myworkdayjobs.com", 1);
        assertThat(bg.runToday(monday)).isTrue();
        assertThat(bg.scheduleMode()).isEqualTo("daily");

        // Phase 1b's Greenhouse pages count too: run reads them now
        template.update("UPDATE discovery_pages SET status='DONE' WHERE crawl='CC-2026-44' AND domain='*.myworkdayjobs.com'");
        assertThat(bg.runToday(monday)).isFalse();
        var withAts = new DiscoveryProperties(null, 1, null, 3, 3, 2,
                List.of(new DiscoveryProperties.AtsDomain("job-boards.greenhouse.io", SourceType.GREENHOUSE)),
                List.of(workday), null);
        var bgAts = new BackgroundDiscovery(null, repo, gate, null, limiter, withAts, true, true, 0.1,
                java.time.DayOfWeek.SUNDAY);
        repo.addPages("CC-2026-44", "job-boards.greenhouse.io", 1);
        assertThat(bgAts.runToday(monday)).isTrue();
        assertThat(bg.runToday(monday)).isFalse(); // without the domain configured it doesn't count
        template.update("UPDATE discovery_pages SET status='DONE' WHERE domain='job-boards.greenhouse.io'");

        // only the latest `crawls` (1 here) count: once 2026-44 is read, 2026-40's leftovers are outside the window
        template.update("UPDATE discovery_pages SET status='PENDING', attempts=0 WHERE crawl='CC-2026-40' AND page=1");
        template.update("UPDATE discovery_pages SET status='DONE' WHERE crawl='CC-2026-44'");
        assertThat(bg.runToday(monday)).isFalse();
    }

    @Test
    void onlyAPollingProcessMayStartIt() {
        var bg = new BackgroundDiscovery(null, null, gate, null, limiter, props, false, true, 0.1,
                java.time.DayOfWeek.SUNDAY);
        assertThatThrownBy(() -> bg.start("admin")).isInstanceOf(BackgroundDiscovery.Refused.class)
                .hasMessageContaining("./cya run");
        assertThat(bg.status().state()).isEqualTo(BackgroundDiscovery.State.IDLE);
    }
}
