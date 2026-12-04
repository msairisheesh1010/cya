package com.cya.discovery;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Robots;
import com.cya.adapters.jobvite.JobviteAdapter;
import com.cya.adapters.workday.WorkdayAdapter;
import com.cya.config.PollingProperties;
import com.cya.discovery.CompanyResolver.Outcome;
import com.cya.pipeline.LocationParser;
import com.cya.pipeline.Normalizer;
import com.cya.polling.HostRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.cya.adapters.AdapterTestSupport.fixture;
import static org.assertj.core.api.Assertions.assertThat;

/** Paste a careers URL → detect → probe → company + source due now (its first poll is the baseline). */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CompanyResolverIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    JdbcClient jdbc;
    @Autowired
    PlatformTransactionManager txm;

    private static final ObjectMapper JSON = new ObjectMapper();

    private CompanyResolver resolver(RoutedHttp http) {
        var limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4, Duration.ofMinutes(10),
                null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
                new PollingProperties.RateLimit(1000, 1000, Map.of(), Map.of())));
        var robots = new Robots();
        var adapters = new AdapterRegistry(List.of(new WorkdayAdapter(JSON), new JobviteAdapter(robots)));
        BrowserCapture noBrowser = url -> {
            throw new IllegalStateException("no browser in tests");
        };
        var fp = new PlatformFingerprinter(http, limiter, robots, noBrowser, true);
        var probe = new SourceProbe(adapters, http, limiter, new Normalizer(new LocationParser()), JSON, robots);
        return new CompanyResolver(fp, probe, jdbc, JSON, new TransactionTemplate(txm));
    }

    @Test
    void aWorkdayUrlRegistersACompanyAndASourceDueNow() {
        var http = new RoutedHttp().on("/wday/cxs/acme/External/jobs", 200,
                "{\"total\":120,\"jobPostings\":[],\"facets\":[{\"facetParameter\":\"locationCountry\",\"values\":["
                        + "{\"descriptor\":\"United States of America\",\"id\":\"us\",\"count\":90}]}]}");
        var req = new CompanyResolver.Request("https://acme.wd5.myworkdayjobs.com/en-US/External", "Acme Corp",
                null, null, "MANUAL");

        var r = resolver(http).add(req, true);

        assertThat(r.outcome()).isEqualTo(Outcome.RESOLVED);
        assertThat(r.created()).isTrue();
        assertThat(r.sourceKey()).isEqualTo("workday:acme/external");
        assertThat(r.detail()).isEqualTo("Workday: 120 jobs, 90 in the US");
        assertThat(r.domain()).isEqualTo("acme.wd5.myworkdayjobs.com");
        var src = jdbc.sql("SELECT source_type, config->>'site' AS site, origin, poll_tier, next_poll_at, last_success_at "
                + "FROM company_sources WHERE id = ?").param(r.sourceId()).query().singleRow();
        assertThat(src.get("source_type")).isEqualTo("WORKDAY");
        assertThat(src.get("site")).isEqualTo("External");
        assertThat(src.get("origin")).isEqualTo("MANUAL");
        assertThat(((java.sql.Timestamp) src.get("next_poll_at")).toInstant()).isBefore(Instant.now().plusSeconds(1));
        assertThat(src.get("last_success_at")).isNull(); // never synced: the first poll is the baseline
        var company = jdbc.sql("SELECT name, detected_platform, resolve_status FROM companies WHERE id = ?")
                .param(r.companyId()).query().singleRow();
        assertThat(company).containsEntry("name", "Acme Corp").containsEntry("detected_platform", "WORKDAY")
                .containsEntry("resolve_status", "RESOLVED");

        // adding it again links to the same source
        var again = resolver(http).add(req, true);
        assertThat(again.created()).isFalse();
        assertThat(again.sourceId()).isEqualTo(r.sourceId());
    }

    @Test
    void aCorporatePageOnAJobviteBoardIsFoundThroughItsLink() {
        var http = new RoutedHttp().robotsAllowAll()
                .on("careers.nutanix-test.com", 200, "<a href=\"https://jobs.jobvite.com/nutanix/jobs\">Open roles</a>")
                .on("jobs.jobvite.com/nutanix/jobs", 200, fixture("jobvite/nutanix_jobs.html"));

        var r = resolver(http).add(new CompanyResolver.Request("https://careers.nutanix-test.com/", null, null, null,
                "MANUAL"), true);

        assertThat(r.outcome()).isEqualTo(Outcome.RESOLVED);
        assertThat(r.sourceKey()).isEqualTo("jobvite:nutanix");
        assertThat(r.domain()).isEqualTo("nutanix-test.com");
        assertThat(r.companyName()).isEqualTo("Nutanix Test");
        assertThat(r.probe().jobCount()).isPositive();
    }

    @Test
    void anUnsupportedPlatformIsRecordedWithoutASource() {
        var http = new RoutedHttp().robotsAllowAll().on("careers.bigbank.com", 200,
                "<script src=\"https://cdn.phenompeople.com/CareerConnectResources/pcs/x.js\"></script>");

        var r = resolver(http).add(new CompanyResolver.Request("https://careers.bigbank.com/us/en", "Big Bank", null,
                null, "MANUAL"), true);

        assertThat(r.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(r.sourceId()).isNull();
        var row = jdbc.sql("SELECT detected_platform, resolve_status, resolve_evidence::text AS ev FROM companies "
                + "WHERE domain = 'bigbank.com'").query().singleRow();
        assertThat(row.get("detected_platform")).isEqualTo("PHENOM");
        assertThat(row.get("resolve_status")).isEqualTo("UNSUPPORTED");
        assertThat((String) row.get("ev")).contains("phenompeople");
        assertThat(jdbc.sql("SELECT count(*) FROM company_sources s JOIN companies c ON c.id = s.company_id "
                + "WHERE c.domain = 'bigbank.com'").query(Long.class).single()).isZero();
    }

    @Test
    void aDeadSourceIsAnErrorWithoutASource() {
        var http = new RoutedHttp().on("/wday/cxs/", 404, "");
        var r = resolver(http).add(new CompanyResolver.Request("https://gone.wd1.myworkdayjobs.com/Old", null, null,
                null, "MANUAL"), true);
        assertThat(r.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(r.sourceId()).isNull();
    }

    @Test
    void domains() {
        assertThat(CompanyResolver.domainFor("https://careers.walmart.com/results")).isEqualTo("walmart.com");
        assertThat(CompanyResolver.domainFor("www.kroger.com/careers")).isEqualTo("kroger.com");
        assertThat(CompanyResolver.domainFor("https://jobs.lever.co/palantir")).isEqualTo("jobs.lever.co/palantir");
        assertThat(CompanyResolver.domainFor("https://acme.icims.com/jobs")).isEqualTo("acme.icims.com");
        assertThat(CompanyResolver.domainFor("https://jpmc.fa.oraclecloud.com/hcmUI/CandidateExperience/en/sites/CX_1001"))
                .isEqualTo("jpmc.fa.oraclecloud.com");
    }
}
