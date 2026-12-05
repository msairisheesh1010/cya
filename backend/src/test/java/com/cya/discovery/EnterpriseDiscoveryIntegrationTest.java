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
import com.cya.registry.SourceRepository;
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

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Found in the index -> validated (US share, name) -> QUEUED -> admitted -> due for its first sync. */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EnterpriseDiscoveryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    JdbcClient jdbc;
    @Autowired
    JdbcTemplate template;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PollingProperties polling = new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofHours(2), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(1000, 1000, Map.of(".myworkdayjobs.com", new PollingProperties.HostLimit(1000, 1000)),
                    Map.of(".myworkdayjobs.com", new PollingProperties.HostLimit(5000, 5000))));
    private final HostRateLimiter limiter = new HostRateLimiter(polling);
    private final DiscoveryProperties props = new DiscoveryProperties(null, 1, null, 3, 3, 2, List.of());

    private EnterpriseDiscovery discovery(RoutedHttp http, DiscoveryRepository repo) {
        var robots = new Robots();
        var adapters = new AdapterRegistry(List.of(new WorkdayAdapter(JSON)));
        var probe = new SourceProbe(adapters, http, limiter, new Normalizer(new LocationParser()), JSON, robots);
        BrowserCapture noBrowser = url -> {
            throw new IllegalStateException("no browser in tests");
        };
        var fp = new PlatformFingerprinter(http, limiter, robots, noBrowser, false);
        return new EnterpriseDiscovery(null, repo, probe, fp, http, limiter, robots, JSON, props, null, null, null);
    }

    private static String page(int total, String facets, String postings) {
        return "{\"total\":" + total + ",\"facets\":[" + facets + "],\"jobPostings\":[" + postings + "]}";
    }

    @Test
    void workdayBoardsAreValidatedNamedAndQueuedThenAdmitted() {
        var repo = new DiscoveryRepository(jdbc, template);
        String us = "{\"facetParameter\":\"Location_Country\",\"values\":[{\"descriptor\":\"United States of America\",\"id\":\"us\",\"count\":40},"
                + "{\"descriptor\":\"India\",\"id\":\"in\",\"count\":10}]}";
        String inOnly = "{\"facetParameter\":\"locationCountry\",\"values\":[{\"descriptor\":\"India\",\"id\":\"in\",\"count\":7}]}";
        var http = new RoutedHttp()
                .on("/wday/cxs/acme/External/jobs", 200, page(50, us,
                        "{\"title\":\"Engineer\",\"externalPath\":\"/job/Austin-TX/Engineer_R1\",\"locationsText\":\"Austin, TX\"}"))
                .on("/wday/cxs/acme/External/job/Austin-TX/Engineer_R1", 200,
                        "{\"hiringOrganization\":{\"name\":\"0100 Acme Widgets, Inc.\"}}")
                .on("/wday/cxs/globex/Careers/jobs", 200, page(7, inOnly, ""));
        var d = discovery(http, repo);

        repo.addEnterpriseBoards(SourceType.WORKDAY, Map.of(
                "workday:acme/external", "{\"host\":\"acme.wd5.myworkdayjobs.com\",\"tenant\":\"acme\",\"site\":\"External\"}",
                "workday:globex/careers", "{\"host\":\"globex.wd1.myworkdayjobs.com\",\"tenant\":\"globex\",\"site\":\"Careers\"}"),
                "CC-TEST");
        // found again in another crawl: still one board each
        assertThat(repo.addEnterpriseBoards(SourceType.WORKDAY, Map.of("workday:acme/external", "{}"), "CC-OTHER")).isZero();

        var stats = assertNoInterrupt(() -> d.validate(null, null));
        assertThat(stats.byStatus()).containsEntry("VALID", 1).containsEntry("NO_US", 1);

        var reg = d.register();
        assertThat(reg.queued()).isEqualTo(1);
        var row = jdbc.sql("""
                        SELECT c.name, c.name_source, s.status, s.us_jobs_estimate, s.origin
                        FROM company_sources s JOIN companies c ON c.id = s.company_id WHERE s.source_key = 'workday:acme/external'
                        """).query((rs, n) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5))).single();
        assertThat(row).containsExactly("Acme Widgets", "hiring-org", "QUEUED", "40", "DISCOVERY");

        // QUEUED is never polled
        var sources = new SourceRepository(jdbc, JSON);
        assertThat(sources.claimDue(100, Duration.ofMinutes(1))).noneMatch(s -> s.sourceKey().equals("workday:acme/external"));

        // admission: an empty platform has room, so it is admitted and due now
        PollCost noCosts = new PollCost(null, null, null, null) {
            @Override
            public List<SourceCost> all() {
                return List.of();
            }
        };
        var gate = new FullSyncGate(limiter, noCosts, polling, props);
        var admission = new BaselineAdmission(jdbc, gate, new AdapterRegistry(List.of(new WorkdayAdapter(JSON))), JSON,
                props, false);
        assertThat(admission.admit()).hasSize(1);
        assertThat(sources.claimDue(100, Duration.ofMinutes(1))).anyMatch(s -> s.sourceKey().equals("workday:acme/external"));
        assertThat(jdbc.sql("SELECT baseline_estimate FROM company_sources WHERE source_key = 'workday:acme/external'")
                .query(Integer.class).single()).isEqualTo(BaselineAdmission.estimate(SourceType.WORKDAY, 40));

        // its first sync found no US job (the probe's US count can be wrong or missing): disabled, board NO_US
        long id = jdbc.sql("SELECT id FROM company_sources WHERE source_key = 'workday:acme/external'").query(Long.class).single();
        jdbc.sql("UPDATE company_sources SET last_success_at = now() WHERE id = ?").params(id).update();
        jdbc.sql("INSERT INTO poll_runs (source_id, started_at, duration_ms, outcome, poll_kind) VALUES (?, now(), 1, 'SUCCESS', 'BASELINE')")
                .params(id).update();
        assertThat(admission.retireNoUs()).containsExactly("workday:acme/external");
        assertThat(jdbc.sql("SELECT status FROM company_sources WHERE id = ?").params(id).query(String.class).single())
                .isEqualTo("DISABLED");
        assertThat(jdbc.sql("SELECT status FROM discovered_boards WHERE token = 'workday:acme/external'")
                .query(String.class).single()).isEqualTo("NO_US");
        assertThat(admission.retireNoUs()).isEmpty(); // idempotent
    }

    /** A first sync that fails is retried in its slot, then given up, so it never blocks its host's queue. */
    @Test
    void aFailedFirstSyncIsRetriedThenGivenUpAndStopsHoldingTheSlot() {
        var repo = new DiscoveryRepository(jdbc, template);
        repo.addEnterpriseBoards(SourceType.WORKDAY, Map.of(
                "workday:slow/site", "{\"host\":\"wd1.myworkdaysite.com\",\"tenant\":\"slow\",\"site\":\"site\"}",
                "workday:next/site", "{\"host\":\"wd1.myworkdaysite.com\",\"tenant\":\"next\",\"site\":\"site\"}"),
                "CC-TEST");
        jdbc.sql("UPDATE discovered_boards SET status = 'VALID', job_count = 10, us_job_count = 10 WHERE token IN ('workday:slow/site', 'workday:next/site')")
                .update();
        discovery(new RoutedHttp(), repo).register();

        PollCost noCosts = new PollCost(null, null, null, null) {
            @Override
            public List<SourceCost> all() {
                return List.of();
            }
        };
        // one slot for the whole host: a 1 req/s limit
        var oneSlot = new PollingProperties(false, Duration.ofSeconds(5), 4, Duration.ofHours(2), null, 0.2,
                Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
                new PollingProperties.RateLimit(1, 1, Map.of(), Map.of()));
        var gate = new FullSyncGate(new HostRateLimiter(oneSlot), noCosts, oneSlot, props);
        var admission = new BaselineAdmission(jdbc, gate, new AdapterRegistry(List.of(new WorkdayAdapter(JSON))), JSON,
                props, false);

        List<Long> first = admission.admit();
        assertThat(first).hasSize(1);
        long id = first.get(0);
        assertThat(admission.admit()).isEmpty(); // the slot is held

        // it fails (timeout) and backs off: not yet due, still unfinished, still holding the slot
        jdbc.sql("UPDATE company_sources SET consecutive_errors = 1, last_error = 'HttpTimeoutException: request timed out', next_poll_at = now() + interval '1 minute' WHERE id = ?")
                .params(id).update();
        assertThat(admission.firstSyncsToRetry()).isEmpty();
        assertThat(admission.firstSyncsUnfinished()).isEqualTo(1);
        assertThat(admission.admit()).isEmpty();

        // backoff over: retried
        jdbc.sql("UPDATE company_sources SET next_poll_at = now() - interval '1 second' WHERE id = ?").params(id).update();
        assertThat(admission.firstSyncsToRetry()).containsExactly(id);

        // third failure: given up, BROKEN, board ERROR with the reason; the next board gets the slot
        jdbc.sql("UPDATE company_sources SET consecutive_errors = ?, status = 'DEGRADED' WHERE id = ?")
                .params(BaselineAdmission.FIRST_SYNC_ATTEMPTS, id).update();
        assertThat(admission.firstSyncsToRetry()).isEmpty();
        List<Long> next = admission.admit();
        assertThat(next).hasSize(1).doesNotContain(id);
        String key = jdbc.sql("SELECT source_key FROM company_sources WHERE id = ?").params(id).query(String.class).single();
        assertThat(jdbc.sql("SELECT status FROM company_sources WHERE id = ?").params(id).query(String.class).single())
                .isEqualTo("BROKEN");
        assertThat(jdbc.sql("SELECT status || ': ' || error FROM discovered_boards WHERE token = ?").params(key)
                .query(String.class).single())
                .isEqualTo("ERROR: first sync failed 3 times: HttpTimeoutException: request timed out");
        assertThat(admission.firstSyncsUnfinished()).isEqualTo(1); // only the newly admitted one
    }

    interface Step<T> {
        T run() throws InterruptedException;
    }

    private static <T> T assertNoInterrupt(Step<T> s) {
        try {
            return s.run();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
