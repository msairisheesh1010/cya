package com.cya.alerts;

import com.cya.events.NewJobPublisher;
import com.cya.search.JobIndex;
import com.cya.search.MeiliHttp;
import com.cya.search.SearchSync;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Alerts end to end against real Postgres and Meilisearch: saved search with alerts on, a subscribed browser, a new
 * job found by polling (its NewJobEvent), matching in Meilisearch, an encrypted push the browser decrypts.
 */
@SpringBootTest(properties = {"cya.seed.enabled=false", "cya.polling.enabled=false", "cya.scheduling.enabled=false",
        "cya.dev.enabled=true", "cya.alerts.app-url=https://cya.example.com/",
        "cya.alerts.vapid.subject=mailto:alerts@example.com"})
@AutoConfigureMockMvc
@Testcontainers
class AlertsIntegrationTest {

    static final String MEILI_KEY = "test-master-key-0123456789";
    static final String[] VAPID;

    static {
        try {
            VAPID = Vapid.generateKeys();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Container
    static GenericContainer<?> meiliContainer = new GenericContainer<>("getmeili/meilisearch:v1.59")
            .withEnv("MEILI_MASTER_KEY", MEILI_KEY)
            .withEnv("MEILI_NO_ANALYTICS", "true")
            .withExposedPorts(7700)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200));

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("cya.meili.url", () -> "http://" + meiliContainer.getHost() + ":" + meiliContainer.getMappedPort(7700));
        r.add("cya.meili.master-key", () -> MEILI_KEY);
        r.add("cya.alerts.vapid.public-key", () -> VAPID[0]);
        r.add("cya.alerts.vapid.private-key", () -> VAPID[1]);
    }

    /** The push services: records what they receive; answers per endpoint (201 unless set). */
    static final class FakePushServices implements PushTransport {
        record Received(URI endpoint, Map<String, String> headers, byte[] body) {}

        final List<Received> received = new CopyOnWriteArrayList<>();
        final Map<String, Integer> status = new ConcurrentHashMap<>();

        @Override
        public Response post(URI endpoint, Map<String, String> headers, byte[] body) {
            received.add(new Received(endpoint, headers, body));
            return new Response(status.getOrDefault(endpoint.toString(), 201), "");
        }
    }

    @TestConfiguration
    static class Push {
        @Bean
        @Primary
        FakePushServices fakePushServices() {
            return new FakePushServices();
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    SearchSync sync;
    @Autowired
    MeiliHttp meili;
    @Autowired
    NewJobPublisher publisher;
    @Autowired
    AlertMatcher matcher;
    @Autowired
    AlertDispatcher dispatcher;
    @Autowired
    FakePushServices pushServices;
    final ObjectMapper json = new ObjectMapper();

    long company, source;
    TestBrowser chrome, firefox;

    @BeforeEach
    void data() throws Exception {
        jdbc.sql("TRUNCATE companies, company_sources, jobs, saved_searches, push_subscriptions, alert_deliveries CASCADE")
                .update();
        meili.deleteIndexIfExists(JobIndex.NAME);
        org.springframework.test.util.ReflectionTestUtils.setField(sync, "indexReady", false);
        org.springframework.test.util.ReflectionTestUtils.setField(dispatcher, "windows", new java.util.HashMap<>());
        pushServices.received.clear();
        pushServices.status.clear();
        company = jdbc.sql("INSERT INTO companies (name, domain) VALUES ('Acme', 'acme.test') RETURNING id")
                .query(Long.class).single();
        source = jdbc.sql("""
                        INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier, last_success_at)
                        VALUES (?, 'greenhouse:acme', 'GREENHOUSE', '{}', 'HOT', now()) RETURNING id
                        """).param(company).query(Long.class).single();
        chrome = new TestBrowser("https://fcm.googleapis.com/fcm/send/chrome-1");
        firefox = new TestBrowser("https://updates.push.services.mozilla.com/wpush/v2/firefox-1");
    }

    long job(String title, String category, String level, boolean baseline) {
        return jdbc.sql("""
                        INSERT INTO jobs (company_id, source_id, external_id, url, url_hash, title, description_text,
                            location_raw, city, state, country, work_mode, location_confidence, is_it, category,
                            level, tech_tags, salary_min, salary_max, salary_currency, salary_period,
                            salary_min_annual, salary_max_annual, baseline, first_seen_at, content_hash,
                            classifier_version, index_dirty_at)
                        VALUES (?, ?, ?, 'https://acme.test/' || ?, 'h', ?, 'About: ' || ?, 'Austin, TX', 'Austin', 'TX',
                            'US', 'HYBRID', 'US_EXPLICIT', true, ?, ?, '{}', 150000, 190000, 'USD', 'YEAR', 150000,
                            190000, ?, now(), 'x', 1, now())
                        RETURNING id
                        """)
                .params(company, source, title, title.replace(' ', '-'), title, title, category, level, baseline)
                .query(Long.class).single();
    }

    void subscribe(TestBrowser b) throws Exception {
        mvc.perform(post("/api/push/subscribe").contentType(MediaType.APPLICATION_JSON)
                        .header("User-Agent", "Test")
                        .content("{\"endpoint\":\"" + b.endpoint + "\",\"keys\":{\"p256dh\":\"" + b.p256dh()
                                + "\",\"auth\":\"" + b.authB64() + "\"}}"))
                .andExpect(status().isOk());
    }

    long saveSearch(String name, String query, String filters, boolean alerts) throws Exception {
        String body = mvc.perform(post("/api/saved-searches").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"query\":" + (query == null ? "null" : "\"" + query + "\"")
                                + ",\"filters\":" + filters + ",\"alertsEnabled\":" + alerts + "}"))
                .andDo(print())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("id").asLong();
    }

    /** Polling found these jobs: index them, publish their events, match. */
    int found(Long... ids) {
        sync.flush();
        publisher.publish(List.of(ids));
        return matcher.flush();
    }

    JsonNode received(TestBrowser b, int i) throws Exception {
        var msgs = pushServices.received.stream().filter(r -> r.endpoint().toString().equals(b.endpoint)).toList();
        return b.decrypt(msgs.get(i).body());
    }

    @Test
    void aNewMatchingJobReachesEveryBrowserOnce() throws Exception {
        long search = saveSearch("Backend", "backend",
                "{\"category\":[\"Software Engineering\"],\"since\":\"1h\",\"fresh\":\"true\",\"sort\":\"salary\"}", true);
        saveSearch("Data (alerts off)", null, "{\"category\":[\"Data\"]}", false);
        subscribe(chrome);
        subscribe(firefox);

        long backend = job("Senior Backend Engineer", "Software Engineering", "SENIOR", false);
        long frontend = job("Frontend Engineer", "Software Engineering", "MID", false);
        long data = job("Backend Data Engineer", "Data", "SENIOR", false);
        long baseline = job("Backend Engineer II", "Software Engineering", "MID", true);

        assertThat(found(backend, frontend, data, baseline)).isEqualTo(1);

        assertThat(pushServices.received).hasSize(2); // Chrome's push service and Firefox's
        for (TestBrowser b : List.of(chrome, firefox)) {
            JsonNode n = received(b, 0);
            assertThat(n.path("title").asText()).isEqualTo("Senior Backend Engineer");
            assertThat(n.path("body").asText()).isEqualTo("Acme · Austin, TX · Senior · $150k–$190k");
            assertThat(n.path("url").asText()).isEqualTo("https://cya.example.com/?job=" + backend);
            assertThat(n.path("search").asText()).isEqualTo("Backend");
        }
        assertThat(pushServices.received.getFirst().headers().get("Authorization")).startsWith("vapid t=")
                .endsWith("k=" + VAPID[0]);
        assertThat(jdbc.sql("SELECT delivery FROM alert_deliveries WHERE saved_search_id = ? AND job_id = ?")
                .params(search, backend).query(String.class).single()).isEqualTo("IMMEDIATE");
        assertThat(jdbc.sql("SELECT user_id FROM saved_searches WHERE id = ?").param(search).query(Long.class).single())
                .isEqualTo(CurrentUser.DEFAULT_USER);

        // the same job found again (a repost, a replay): no second alert
        assertThat(found(backend)).isZero();
        assertThat(pushServices.received).hasSize(2);
    }

    @Test
    void aJobMatchingTwoOfTheUsersSearchesAlertsOnce() throws Exception {
        saveSearch("Backend", "backend", "{}", true);
        saveSearch("Senior", null, "{\"level\":\"SENIOR\"}", true);
        subscribe(chrome);
        long backend = job("Senior Backend Engineer", "Software Engineering", "SENIOR", false);

        assertThat(found(backend)).isEqualTo(1);
        assertThat(pushServices.received).hasSize(1);
        assertThat(jdbc.sql("SELECT delivery FROM alert_deliveries ORDER BY saved_search_id").query(String.class).list())
                .containsExactly("IMMEDIATE", "DUPLICATE");
    }

    @Test
    void moreThanFiveInAMinuteComeAsOneGroupedNotification() throws Exception {
        long search = saveSearch("Engineers", "engineer", "{\"workMode\":\"HYBRID\"}", true);
        subscribe(chrome);
        Long[] ids = new Long[8];
        for (int i = 0; i < 8; i++) ids[i] = job("Platform Engineer " + (i + 1), "Software Engineering", "MID", false);

        assertThat(found(ids)).isEqualTo(8);
        assertThat(pushServices.received).hasSize(5); // the first five at once

        // the minute ends
        org.springframework.test.util.ReflectionTestUtils.setField(dispatcher, "clock",
                java.time.Clock.offset(java.time.Clock.systemUTC(), java.time.Duration.ofMinutes(2)));
        try {
            dispatcher.tick();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(dispatcher, "clock", java.time.Clock.systemUTC());
        }
        assertThat(pushServices.received).hasSize(6);
        JsonNode group = received(chrome, 5);
        assertThat(group.path("kind").asText()).isEqualTo("group");
        assertThat(group.path("title").asText()).isEqualTo("3 more new jobs: Engineers");
        assertThat(group.path("url").asText()).isEqualTo("https://cya.example.com/?q=engineer&workMode=HYBRID");
        assertThat(jdbc.sql("SELECT count(*) FROM alert_deliveries WHERE saved_search_id = ? AND delivery = 'GROUPED'")
                .param(search).query(Integer.class).single()).isEqualTo(3);
    }

    @Test
    void pushApi() throws Exception {
        mvc.perform(get("/api/push/vapid-public-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled", is(true)))
                .andExpect(jsonPath("$.publicKey", is(VAPID[0])))
                .andExpect(jsonPath("$.subscriptions", is(0)));

        mvc.perform(post("/api/push/test")).andExpect(status().isConflict());

        mvc.perform(post("/api/push/subscribe").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpoint\":\"http://fcm.googleapis.com/x\",\"keys\":{\"p256dh\":\"" + chrome.p256dh()
                                + "\",\"auth\":\"" + chrome.authB64() + "\"}}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/push/subscribe").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpoint\":\"" + chrome.endpoint + "\",\"keys\":{\"p256dh\":\"abc\",\"auth\":\"x\"}}"))
                .andExpect(status().isBadRequest());

        subscribe(chrome);
        subscribe(chrome); // same browser again: still one
        subscribe(firefox);
        mvc.perform(get("/api/push/vapid-public-key")).andExpect(jsonPath("$.subscriptions", is(2)));

        // Firefox's subscription expired at Mozilla: the test reaches Chrome and removes Firefox's
        pushServices.status.put(firefox.endpoint, 410);
        mvc.perform(post("/api/push/test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent", is(1)))
                .andExpect(jsonPath("$.removed", is(1)));
        assertThat(received(chrome, 0).path("kind").asText()).isEqualTo("test");
        mvc.perform(get("/api/push/vapid-public-key")).andExpect(jsonPath("$.subscriptions", is(1)));

        mvc.perform(post("/api/push/unsubscribe").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpoint\":\"" + chrome.endpoint + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subscriptions", is(0)));
    }

    @Test
    void savedSearchFiltersAreCheckedLikeASearch() throws Exception {
        mvc.perform(post("/api/saved-searches").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Bad\",\"filters\":{\"level\":\"WIZARD\"},\"alertsEnabled\":true}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void devReplayRunsTheWholeAlertPathForARealJob() throws Exception {
        saveSearch("Backend", "backend", "{}", true);
        subscribe(chrome);
        long backend = job("Senior Backend Engineer", "Software Engineering", "SENIOR", false);
        sync.flush();

        mvc.perform(post("/api/dev/replay-job/" + backend)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id", is((int) backend)));
        assertThat(matcher.flush()).isEqualTo(1);
        assertThat(received(chrome, 0).path("url").asText()).endsWith("/?job=" + backend);
        mvc.perform(post("/api/dev/replay-job/999999")).andExpect(status().isNotFound());
    }
}
