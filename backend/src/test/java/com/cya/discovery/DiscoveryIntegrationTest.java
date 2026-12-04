package com.cya.discovery;

import com.cya.adapters.SourceType;
import com.cya.config.PollingProperties;
import com.cya.config.TieringProperties;
import com.cya.config.DetailProperties;
import com.cya.polling.HostRateLimiter;
import com.cya.polling.PollCost;
import com.cya.polling.TierManager;
import org.springframework.context.annotation.Bean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Discovery bookkeeping and tiering against a real Postgres 16 with all migrations applied. */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import({DiscoveryRepository.class, TierManager.class, DiscoveryIntegrationTest.Config.class})
class DiscoveryIntegrationTest {

    @TestConfiguration
    @EnableConfigurationProperties({PollingProperties.class, TieringProperties.class, DetailProperties.class})
    static class Config {
        @Bean
        HostRateLimiter hostRateLimiter(PollingProperties polling) {
            return new HostRateLimiter(polling);
        }

        /** No costs: these tests cover activity tiering; cost-aware capping has CostAwareTieringTest. */
        @Bean
        PollCost pollCost() {
            return new PollCost(null, null, null, null) {
                @Override
                public List<SourceCost> all() {
                    return List.of();
                }
            };
        }
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    DiscoveryRepository repo;
    @Autowired
    TierManager tiers;
    @Autowired
    JdbcClient jdbc;

    @Test
    void pagesAreResumable() {
        repo.addPages("CC-1", "jobs.lever.co", 2);
        repo.addPages("CC-1", "jobs.lever.co", 2); // idempotent
        repo.addPages("CC-1", "jobs.ashbyhq.com", 0); // no captures -> done marker
        assertThat(repo.pagesKnown("CC-1", "jobs.lever.co")).isTrue();
        assertThat(repo.pendingPages(3)).hasSize(2);

        var first = repo.pendingPages(3).getFirst();
        repo.pageDone(first, 10);
        var second = repo.pendingPages(3).getFirst();
        repo.pageFailed(second, "HTTP 502");
        assertThat(repo.pendingPages(3)).containsExactly(second);   // failed pages are retried...
        repo.pageFailed(second, "HTTP 502");
        repo.pageFailed(second, "HTTP 502");
        assertThat(repo.pendingPages(3)).isEmpty();                 // ...until max attempts
    }

    @Test
    void tokensAreIdempotentAndValidatedRoundRobin() {
        assertThat(repo.addTokens(SourceType.GREENHOUSE, List.of("a", "b", "c"), "CC-1")).isEqualTo(3);
        assertThat(repo.addTokens(SourceType.GREENHOUSE, List.of("a", "b", "d"), "CC-2")).isEqualTo(1);
        repo.addTokens(SourceType.LEVER, List.of("x"), "CC-1");
        repo.addTokens(SourceType.ASHBY, List.of("y"), "CC-1");

        // --limit=3 samples each ATS once instead of three Greenhouse boards.
        assertThat(repo.boardsToValidate(3, 3)).extracting(DiscoveryRepository.Board::ats)
                .containsExactlyInAnyOrder(SourceType.GREENHOUSE, SourceType.LEVER, SourceType.ASHBY);

        var x = repo.boardsToValidate(10, 3).stream().filter(b -> b.token().equals("x")).findFirst().orElseThrow();
        repo.validated(x.id(), new BoardValidator.Result(BoardValidator.Status.ERROR, null, null, null, "HTTP 503"));
        assertThat(repo.countValidatable(3)).isEqualTo(6);       // ERROR is retried
        repo.validated(x.id(), new BoardValidator.Result(BoardValidator.Status.NOT_FOUND, null, null, null, "HTTP 404"));
        assertThat(repo.countValidatable(3)).isEqualTo(5);       // final statuses are not
    }

    @Test
    void registersValidBoardsAsColdAndLinksExistingSources() {
        long seededCompany = jdbc.sql("INSERT INTO companies (name, domain) VALUES ('Stripe', 'stripe.com') RETURNING id")
                .query(Long.class).single();
        long seeded = jdbc.sql("""
                        INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier)
                        VALUES (?, 'greenhouse:stripe', 'GREENHOUSE', '{"boardToken":"stripe"}', 'HOT') RETURNING id
                        """).param(seededCompany).query(Long.class).single();

        repo.addTokens(SourceType.GREENHOUSE, List.of("stripe", "acme"), "CC-1");
        for (var b : repo.boardsToValidate(10, 3)) {
            repo.validated(b.id(), new BoardValidator.Result(BoardValidator.Status.VALID, 5, 3,
                    b.token().equals("acme") ? "Acme Inc" : "Stripe", null));
        }

        var regs = repo.validUnregistered().stream().map(repo::register).toList();
        assertThat(regs).extracting(DiscoveryRepository.Registration::registered).containsExactlyInAnyOrder(true, false);
        assertThat(regs).extracting(DiscoveryRepository.Registration::sourceId).contains(seeded);
        assertThat(repo.validUnregistered()).isEmpty();          // a re-run registers nothing twice

        var acme = jdbc.sql("""
                        SELECT c.name, c.domain, s.poll_tier, s.origin, s.config::text, s.next_poll_at <= now()
                        FROM company_sources s JOIN companies c ON c.id = s.company_id
                        WHERE s.source_key = 'greenhouse:acme'
                        """)
                .query((rs, n) -> List.of(rs.getString(1), String.valueOf(rs.getString(2)), rs.getString(3),
                        rs.getString(4), rs.getString(5), String.valueOf(rs.getBoolean(6))))
                .single();
        assertThat(acme).containsExactly("Acme Inc", "null", "COLD", "DISCOVERY", "{\"boardToken\": \"acme\"}", "true");
        assertThat(repo.unsyncedDiscoveredSources()).hasSize(1);
    }

    @Test
    void tierRulePromotesBySizeAndFrequencyAndPullsNextPollIn() {
        // Thresholds from application.yml: HOT >= 30 open IT jobs, WARM >= 3; frequency HOT >= 5 new IT jobs/week.
        // Only IT jobs count.
        long company = jdbc.sql("INSERT INTO companies (name) VALUES ('X') RETURNING id").query(Long.class).single();
        long big = source(company, "big", "COLD", true);
        long mid = source(company, "mid", "COLD", true);
        long tiny = source(company, "tiny", "WARM", true);
        long none = source(company, "none", "WARM", true);
        long busyOld = source(company, "busy", "COLD", true);
        long busyEmpty = source(company, "busyempty", "HOT", true);
        long unsynced = source(company, "unsynced", "COLD", false);
        long nonIt = source(company, "nonit", "WARM", true);
        jdbc.sql("UPDATE company_sources SET created_at = now() - interval '30 days' WHERE id IN (?, ?)")
                .params(busyOld, busyEmpty).update();
        jdbc.sql("UPDATE company_sources SET next_poll_at = now() + interval '6 hours'").update();

        jobs(company, big, 35, true, false, true);       // 35 open IT jobs, all baseline -> HOT by size
        jobs(company, mid, 4, true, false, true);        // 4 open IT jobs                -> WARM
        jobs(company, tiny, 2, true, false, true);       // 2 open IT jobs: below WARM    -> COLD
        jobs(company, tiny, 100, true, false, false);    // ...whatever its non-IT jobs
        jobs(company, busyOld, 6, false, false, true);   // 6 new IT this week, old source -> HOT by frequency
        jobs(company, busyEmpty, 8, false, true, true);  // 8 new this week, all closed   -> COLD (0 open)
        jobs(company, unsynced, 999, true, false, true); // never synced                  -> untouched
        jobs(company, nonIt, 500, false, false, false);  // 500 open non-IT jobs, new     -> COLD

        assertThat(tiers.retier(null)).isEqualTo(7);
        assertThat(tier(big)).isEqualTo("HOT");
        assertThat(tier(mid)).isEqualTo("WARM");
        assertThat(tier(tiny)).isEqualTo("COLD");
        assertThat(tier(none)).isEqualTo("COLD");
        assertThat(tier(busyOld)).isEqualTo("HOT");
        assertThat(tier(busyEmpty)).isEqualTo("COLD");
        assertThat(tier(unsynced)).isEqualTo("COLD");
        assertThat(tier(nonIt)).isEqualTo("COLD");

        // Promotion takes effect now: next poll within the new HOT interval (5 min), not the old 6 h.
        assertThat(jdbc.sql("SELECT next_poll_at <= now() + interval '5 minutes' FROM company_sources WHERE id = ?")
                .param(big).query(Boolean.class).single()).isTrue();

        assertThat(tiers.retier(null)).isZero();             // idempotent
        assertThat(tiers.retierSource(unsynced)).isZero();   // never synced: no tier yet
    }

    @Test
    void newJobsOnAYoungSourceDoNotCountYet() {
        long company = jdbc.sql("INSERT INTO companies (name) VALUES ('Y') RETURNING id").query(Long.class).single();
        long young = source(company, "young", "COLD", true);
        jobs(company, young, 10, false, false, true); // 10 new IT jobs would be HOT by frequency...
        tiers.retierSource(young);
        assertThat(tier(young)).isEqualTo("WARM");   // ...but a young source is tiered by size only
    }

    private long source(long company, String token, String tier, boolean synced) {
        return jdbc.sql("""
                        INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier, last_success_at)
                        VALUES (?, ?, 'GREENHOUSE', '{}', ?, CASE WHEN ? THEN now() END) RETURNING id
                        """).params(company, "greenhouse:" + token, tier, synced).query(Long.class).single();
    }

    private void jobs(long company, long source, int n, boolean baseline, boolean closed, boolean it) {
        jdbc.sql("""
                        INSERT INTO jobs (company_id, source_id, external_id, url, url_hash, title, content_hash,
                                          location_confidence, baseline, closed_at, is_it)
                        SELECT ?, ?, ? || g, 'https://x/' || g, 'h', 'Engineer', 'c', 'US_EXPLICIT', ?,
                               CASE WHEN ? THEN now() END, ?
                        FROM generate_series(1, ?) g
                        """).params(company, source, it ? "it" : "other", baseline, closed, it, n).update();
    }

    private String tier(long id) {
        return jdbc.sql("SELECT poll_tier FROM company_sources WHERE id = ?").param(id).query(String.class).single();
    }
}
