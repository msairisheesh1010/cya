package com.cya.api;

import com.cya.events.NewJobPublisher;
import com.cya.search.JobIndex;
import com.cya.search.MeiliHttp;
import com.cya.search.ReindexCommand;
import com.cya.search.SearchSync;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The REST API end to end against real Postgres 16 and Meilisearch v1.59 containers: indexing via the dirty
 * flag, search with filters and disjunctive facets, job status, saved searches, admin and the SSE stream.
 */
@SpringBootTest(properties = {"cya.seed.enabled=false", "cya.polling.enabled=false", "cya.scheduling.enabled=false",
        "cya.dev.enabled=true"})
@AutoConfigureMockMvc
@Testcontainers
@RecordApplicationEvents
class ApiIntegrationTest {

    static final String MEILI_KEY = "test-master-key-0123456789";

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
    static void meiliProps(DynamicPropertyRegistry r) {
        r.add("cya.meili.url", () -> "http://" + meiliContainer.getHost() + ":" + meiliContainer.getMappedPort(7700));
        r.add("cya.meili.master-key", () -> MEILI_KEY);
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
    ReindexCommand reindex;
    @Autowired
    NewJobPublisher publisher;
    @Autowired
    ApplicationEvents events;

    long company;
    long source;
    long backendSenior, frontendMid, dataNoLevel, hourlyContract, oldBaseline, closedJob, nonIt;

    @BeforeEach
    void data() {
        jdbc.sql("TRUNCATE companies, company_sources, jobs, job_user_status, saved_searches CASCADE").update();
        meili.deleteIndexIfExists(JobIndex.NAME);
        // a new index each test: let the sync re-create it
        org.springframework.test.util.ReflectionTestUtils.setField(sync, "indexReady", false);

        company = jdbc.sql("INSERT INTO companies (name, domain) VALUES ('Acme', 'acme.test') RETURNING id")
                .query(Long.class).single();
        source = jdbc.sql("""
                        INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier,
                                                     last_success_at)
                        VALUES (?, 'greenhouse:acme', 'GREENHOUSE', '{}', 'HOT', now()) RETURNING id
                        """).param(company).query(Long.class).single();

        backendSenior = job("Senior Backend Engineer", true, "Software Engineering", "Backend", "SENIOR", "REMOTE",
                "FULL_TIME", "NO_SPONSORSHIP", "US_EXPLICIT", "{Java,Kubernetes,AWS}", 180_000, "YEAR", false,
                "20 minutes", null);
        frontendMid = job("Frontend Engineer", true, "Software Engineering", "Frontend", "MID", "HYBRID",
                "FULL_TIME", "SPONSORSHIP_AVAILABLE", "US_EXPLICIT", "{React,TypeScript}", 140_000, "YEAR", false,
                "2 hours", null);
        dataNoLevel = job("Data Engineer", true, "Data", "Data Engineering", null, "ONSITE", "UNKNOWN",
                "NOT_MENTIONED", "REMOTE_UNSPECIFIED", "{Python,Spark}", null, null, false, "3 hours", null);
        hourlyContract = job("DevOps Engineer (Contract)", true, "Cloud/DevOps/SRE", "DevOps", "SENIOR", "REMOTE",
                "CONTRACT", "NOT_MENTIONED", "US_EXPLICIT", "{Kubernetes,Terraform}", 60, "HOUR", false,
                "4 hours", null);
        oldBaseline = job("Staff Software Engineer", true, "Software Engineering", "General", "STAFF_PLUS", "UNKNOWN",
                "UNKNOWN", "NOT_MENTIONED", "US_EXPLICIT", "{Go}", 250_000, "YEAR", true, "20 days", null, "3 days");
        closedJob = job("Closed SRE", true, "Cloud/DevOps/SRE", "SRE", "SENIOR", "REMOTE", "FULL_TIME",
                "NOT_MENTIONED", "US_EXPLICIT", "{}", null, null, false, "5 hours", "1 hour");
        nonIt = job("Registered Nurse", false, null, null, null, "ONSITE", "FULL_TIME", "NOT_MENTIONED",
                "US_EXPLICIT", "{}", null, null, false, "1 hour", null);
        assertThat(sync.flush()).isEqualTo(7);
    }

    long job(String title, boolean it, String category, String sub, String level, String workMode, String employment,
             String sponsorship, String confidence, String tags, Integer salary, String period, boolean baseline,
             String age, String closedAgo) {
        return job(title, it, category, sub, level, workMode, employment, sponsorship, confidence, tags, salary, period,
                baseline, age, closedAgo, null);
    }

    long job(String title, boolean it, String category, String sub, String level, String workMode, String employment,
             String sponsorship, String confidence, String tags, Integer salary, String period, boolean baseline,
             String age, String closedAgo, String postedAgo) {
        return jdbc.sql("""
                        INSERT INTO jobs (company_id, source_id, external_id, url, url_hash, title, description_text,
                            location_raw, city, state, country, work_mode, location_confidence, is_it, category,
                            subcategory, level, employment_type, sponsorship, tech_tags, salary_min, salary_max,
                            salary_currency, salary_period, salary_min_annual, salary_max_annual, baseline,
                            first_seen_at, closed_at, posted_at, content_hash, classifier_version, index_dirty_at)
                        VALUES (:c, :s, :ext, 'https://acme.test/' || :ext, 'h', :title, 'About the role: ' || :title,
                            'Austin, TX', 'Austin', 'TX', 'US', :wm, :conf, :it, :cat, :sub, :level, :emp, :sp,
                            CAST(:tags AS TEXT[]), CAST(:sal AS NUMERIC), CAST(:sal AS NUMERIC),
                            CASE WHEN CAST(:sal AS NUMERIC) IS NULL THEN NULL ELSE 'USD' END,
                            :period, CAST(:annual AS NUMERIC), CAST(:annual AS NUMERIC), :baseline, now() - CAST(:age AS INTERVAL),
                            now() - CAST(:closed AS INTERVAL), now() - CAST(:posted AS INTERVAL), 'x', 1, now())
                        RETURNING id
                        """)
                .param("c", company).param("s", source).param("ext", title.replace(' ', '-'))
                .param("title", title).param("wm", workMode).param("conf", confidence).param("it", it)
                .param("cat", category).param("sub", sub).param("level", level).param("emp", employment)
                .param("sp", sponsorship).param("tags", tags).param("sal", salary).param("period", period)
                .param("annual", salary == null ? null : "HOUR".equals(period) ? salary * 2080 : salary)
                .param("baseline", baseline).param("age", age).param("closed", closedAgo).param("posted", postedAgo)
                .query(Long.class).single();
    }

    // ------------------------------------------------------------------ search

    @Test
    void defaultSearchShowsOpenItJobsNewestFirst() throws Exception {
        mvc.perform(get("/api/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalHits", is(5)))
                .andExpect(jsonPath("$.hits[0].title", is("Senior Backend Engineer")))
                .andExpect(jsonPath("$.hits[4].title", is("Staff Software Engineer")))
                .andExpect(jsonPath("$.hits[0].company", is("Acme")))
                .andExpect(jsonPath("$.hits[0].salary.period", is("YEAR")))
                .andExpect(jsonPath("$.hits[0].description").doesNotExist())
                .andExpect(jsonPath("$.facets.category['Software Engineering']", is(3)))
                .andExpect(jsonPath("$.facets.level.NOT_SPECIFIED", is(1)));
    }

    @Test
    void facetCountsAreDisjunctive() throws Exception {
        mvc.perform(get("/api/jobs").param("level", "SENIOR"))
                .andExpect(jsonPath("$.totalHits", is(2)))
                // counts for the other levels are what adding them would give
                .andExpect(jsonPath("$.facets.level.SENIOR", is(2)))
                .andExpect(jsonPath("$.facets.level.MID", is(1)))
                .andExpect(jsonPath("$.facets.level.STAFF_PLUS", is(1)))
                // other facets are narrowed by the level filter
                .andExpect(jsonPath("$.facets.workMode.REMOTE", is(2)))
                .andExpect(jsonPath("$.facets.workMode.HYBRID").doesNotExist());
        mvc.perform(get("/api/jobs").param("level", "SENIOR,MID"))
                .andExpect(jsonPath("$.totalHits", is(3)));
    }

    @Test
    void filters() throws Exception {
        mvc.perform(get("/api/jobs").param("level", "not_specified"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Data Engineer")));
        mvc.perform(get("/api/jobs").param("employmentType", "CONTRACT"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("DevOps Engineer (Contract)")));
        mvc.perform(get("/api/jobs").param("sponsorship", "SPONSORSHIP_AVAILABLE"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Frontend Engineer")));
        mvc.perform(get("/api/jobs").param("locationConfidence", "REMOTE_UNSPECIFIED"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Data Engineer")));
        mvc.perform(get("/api/jobs").param("tags", "Kubernetes"))
                .andExpect(jsonPath("$.totalHits", is(2)));
        mvc.perform(get("/api/jobs").param("category", "Software Engineering").param("workMode", "HYBRID"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Frontend Engineer")));
        mvc.perform(get("/api/jobs").param("q", "kubernetes"))
                .andExpect(jsonPath("$.totalHits", is(2)));
    }

    @Test
    void sinceUsesFreshAtSoRecentlyPostedBaselineJobsCount() throws Exception {
        // the baseline job was first seen 20 days ago but posted 3 days ago: inside 7d
        mvc.perform(get("/api/jobs").param("since", "7d"))
                .andExpect(jsonPath("$.totalHits", is(5)));
        mvc.perform(get("/api/jobs").param("since", "24h"))
                .andExpect(jsonPath("$.totalHits", is(4)));
        mvc.perform(get("/api/jobs").param("since", "1h").param("sort", "newest"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Senior Backend Engineer")));
    }

    @Test
    void freshOnlyHidesBaselineJobs() throws Exception {
        mvc.perform(get("/api/jobs").param("fresh", "true"))
                .andExpect(jsonPath("$.totalHits", is(4)))
                .andExpect(jsonPath("$.hits[*].isBaseline", everyItem(is(false))));
    }

    @Test
    void cardsCarryFreshnessFields() throws Exception {
        String body = mvc.perform(get("/api/jobs").param("sort", "newest")).andReturn().getResponse()
                .getContentAsString();
        var hits = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).path("hits");
        var detected = hits.get(0);   // found after baseline: fresh = detected
        assertThat(detected.path("isBaseline").asBoolean()).isFalse();
        assertThat(detected.path("freshAt").asText()).isEqualTo(detected.path("firstSeenAt").asText());
        var baseline = hits.get(4);   // baseline: fresh = posted date, not first seen
        assertThat(baseline.path("title").asText()).isEqualTo("Staff Software Engineer");
        assertThat(baseline.path("isBaseline").asBoolean()).isTrue();
        assertThat(baseline.path("freshAt").asText()).isEqualTo(baseline.path("postedAt").asText());
        assertThat(baseline.path("freshAt").asText()).isNotEqualTo(baseline.path("firstSeenAt").asText());
    }

    @Test
    void freshAtIsPostedDateForBaselineFallingBackToFirstSeen() {
        var doc = meili.get("/indexes/jobs/documents/" + oldBaseline);
        var seen = jdbc.sql("SELECT floor(extract(epoch FROM first_seen_at))::bigint, floor(extract(epoch FROM posted_at))::bigint "
                + "FROM jobs WHERE id = ?").param(oldBaseline).query((rs, n) -> new long[]{rs.getLong(1), rs.getLong(2)})
                .single();
        assertThat(doc.path("freshAt").asLong()).isEqualTo(seen[1]);   // posted date
        assertThat(doc.path("isBaseline").asBoolean()).isTrue();

        jdbc.sql("UPDATE jobs SET posted_at = NULL, index_dirty_at = now() WHERE id = ?").param(oldBaseline).update();
        sync.flush();
        assertThat(meili.get("/indexes/jobs/documents/" + oldBaseline).path("freshAt").asLong()).isEqualTo(seen[0]);

        // a job detected after baseline: freshAt = first seen, whatever the company says it posted
        jdbc.sql("UPDATE jobs SET posted_at = now() - interval '90 days', index_dirty_at = now() WHERE id = ?")
                .param(frontendMid).update();
        sync.flush();
        var mid = meili.get("/indexes/jobs/documents/" + frontendMid);
        assertThat(mid.path("freshAt").asLong()).isEqualTo(mid.path("firstSeenAt").asLong());
    }

    @Test
    void facetSearchForCompanyAndState() throws Exception {
        long other = jdbc.sql("INSERT INTO companies (name, domain) VALUES ('Acorn Labs', 'acorn.test') RETURNING id")
                .query(Long.class).single();
        jdbc.sql("""
                        INSERT INTO jobs (company_id, source_id, external_id, url, url_hash, title, state, is_it,
                                          category, level, content_hash, location_confidence, index_dirty_at)
                        VALUES (?, ?, 'acorn-1', 'https://acorn.test/1', 'h', 'Backend Engineer', 'CA', true,
                                'Software Engineering', 'MID', 'x', 'US_EXPLICIT', now())
                        """).params(other, source).update();
        sync.flush();
        mvc.perform(get("/api/jobs/facets/company").param("facetQuery", "ac"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].value", is("Acme")))
                .andExpect(jsonPath("$[0].count", is(5)))
                .andExpect(jsonPath("$[1].value", is("Acorn Labs")))
                .andExpect(jsonPath("$[1].count", is(1)));
        // counted under the current filters, except the company filter itself
        mvc.perform(get("/api/jobs/facets/company").param("facetQuery", "ac").param("level", "MID")
                        .param("company", "Acme"))
                .andExpect(jsonPath("$[*].value", containsInAnyOrder("Acme", "Acorn Labs")));
        mvc.perform(get("/api/jobs/facets/state").param("facetQuery", "c"))
                .andExpect(jsonPath("$[0].value", is("CA")));
        mvc.perform(get("/api/jobs/facets/category")).andExpect(status().isBadRequest());
    }

    @Test
    void salaryFloorUsesYearlyEquivalentButShowsHourlyPay() throws Exception {
        // $60/hour = $124,800/year
        mvc.perform(get("/api/jobs").param("salaryMin", "120000").param("sort", "salary"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Staff Software Engineer",
                        "Senior Backend Engineer", "Frontend Engineer", "DevOps Engineer (Contract)")))
                .andExpect(jsonPath("$.hits[0].title", is("Staff Software Engineer")));
        mvc.perform(get("/api/jobs").param("employmentType", "CONTRACT"))
                .andExpect(jsonPath("$.hits[0].salary.min", is(60.0)))
                .andExpect(jsonPath("$.hits[0].salary.period", is("HOUR")))
                .andExpect(jsonPath("$.hits[0].salary.maxAnnual", is(124800.0)));
        mvc.perform(get("/api/jobs").param("salaryMin", "130000"))
                .andExpect(jsonPath("$.totalHits", is(3)));
    }

    @Test
    void badParametersAreProblemDetails() throws Exception {
        mvc.perform(get("/api/jobs").param("level", "GURU"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail", containsString("Unknown level 'GURU'")));
        mvc.perform(get("/api/jobs").param("since", "2w")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/jobs").param("size", "500")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/jobs").param("sort", "random")).andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------ detail + status

    @Test
    void jobDetailFromPostgres() throws Exception {
        mvc.perform(get("/api/jobs/{id}", nonIt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.it", is(false)))
                .andExpect(jsonPath("$.description", is("About the role: Registered Nurse")));
        mvc.perform(get("/api/jobs/{id}", 999_999))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status", is(404)));
    }

    @Test
    void hiddenJobsLeaveTheFeedAndStatusFiltersWork() throws Exception {
        mvc.perform(put("/api/jobs/{id}/status", backendSenior).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"hidden\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("HIDDEN")));
        mvc.perform(put("/api/jobs/{id}/status", frontendMid).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"SAVED\"}")).andExpect(status().isOk());

        mvc.perform(get("/api/jobs")).andExpect(jsonPath("$.totalHits", is(4)));
        mvc.perform(get("/api/jobs").param("status", "HIDDEN"))
                .andExpect(jsonPath("$.hits[*].title", containsInAnyOrder("Senior Backend Engineer")));
        mvc.perform(get("/api/jobs").param("status", "saved"))
                .andExpect(jsonPath("$.hits[0].userStatus", is("SAVED")));

        mvc.perform(put("/api/jobs/{id}/status", backendSenior).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":null}"))
                .andExpect(jsonPath("$.status", nullValue()));
        mvc.perform(get("/api/jobs")).andExpect(jsonPath("$.totalHits", is(5)));

        mvc.perform(put("/api/jobs/{id}/status", backendSenior).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"LOVED\"}")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/jobs/{id}/status", 999_999).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"SAVED\"}")).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ index lifecycle

    @Test
    void closingAJobKeepsItInTheIndexButOutOfResults() throws Exception {
        jdbc.sql("UPDATE jobs SET closed_at = now(), index_dirty_at = now() WHERE id = ?").param(frontendMid).update();
        sync.flush();
        mvc.perform(get("/api/jobs")).andExpect(jsonPath("$.totalHits", is(4)));
        assertThat(meili.get("/indexes/jobs/documents/" + frontendMid).path("closed").asBoolean()).isTrue();
    }

    @Test
    void jobThatBecomesNonItIsRemovedFromTheIndex() throws Exception {
        jdbc.sql("UPDATE jobs SET is_it = false, index_dirty_at = now() WHERE id = ?").param(dataNoLevel).update();
        sync.flush();
        mvc.perform(get("/api/jobs")).andExpect(jsonPath("$.totalHits", is(4)));
        assertThat(jdbc.sql("SELECT count(*) FROM jobs WHERE index_dirty_at IS NOT NULL").query(Long.class).single())
                .isZero();
    }

    @Test
    void reindexRebuildsAndSwaps() throws Exception {
        jdbc.sql("UPDATE jobs SET index_dirty_at = now()").update();
        assertThat(reindex.run(new String[0])).isZero();
        // 6 IT jobs in retention: 5 open + 1 closed an hour ago
        assertThat(meili.get("/indexes/jobs/stats").path("numberOfDocuments").asLong()).isEqualTo(6);
        assertThat(meili.indexExists(JobIndex.TMP)).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM jobs WHERE index_dirty_at IS NOT NULL").query(Long.class).single())
                .isZero();
        mvc.perform(get("/api/jobs")).andExpect(jsonPath("$.totalHits", is(5)));
    }

    // ------------------------------------------------------------------ events + SSE

    @Test
    void newJobEventsOnlyForOpenItJobs() {
        int n = publisher.publish(List.of(backendSenior, closedJob, nonIt));
        assertThat(n).isEqualTo(1);
        assertThat(events.stream(com.cya.events.NewJobEvent.class).map(e -> e.job().title()))
                .containsExactly("Senior Backend Engineer");
    }

    @Test
    void streamDeliversNewJobEvents() throws Exception {
        MvcResult stream = mvc.perform(get("/api/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(post("/api/dev/emit-test-job")).andExpect(status().isOk());
        publisher.publish(List.of(frontendMid));
        String body = stream.getResponse().getContentAsString();
        assertThat(body).contains(":connected");
        assertThat(body).contains("event:new-job");
        assertThat(body).contains("\"title\":\"Senior Backend Engineer (test event)\"");
        assertThat(body).contains("id:" + frontendMid);
        assertThat(body).contains("\"title\":\"Frontend Engineer\"");
    }

    // ------------------------------------------------------------------ saved searches

    @Test
    void savedSearchCrud() throws Exception {
        String created = mvc.perform(post("/api/saved-searches").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Remote senior backend","query":"java",
                                 "filters":{"level":["SENIOR"],"workMode":["REMOTE"]},"alertsEnabled":true}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.filters.level[0]", is("SENIOR")))
                .andExpect(jsonPath("$.alertsEnabled", is(true)))
                .andReturn().getResponse().getContentAsString();
        long id = Long.parseLong(created.replaceAll(".*\"id\":(\\d+).*", "$1"));

        mvc.perform(get("/api/saved-searches")).andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(put("/api/saved-searches/{id}", id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Renamed\",\"alertsEnabled\":false}"))
                .andExpect(jsonPath("$.name", is("Renamed")))
                .andExpect(jsonPath("$.alertsEnabled", is(false)));
        mvc.perform(post("/api/saved-searches").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/saved-searches").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\",\"filters\":[1]}")).andExpect(status().isBadRequest());
        mvc.perform(delete("/api/saved-searches/{id}", id)).andExpect(status().isNoContent());
        mvc.perform(get("/api/saved-searches/{id}", id)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/saved-searches/{id}", id)).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ admin

    @Test
    void adminSourcesAndStats() throws Exception {
        mvc.perform(get("/api/admin/sources").param("type", "greenhouse"))
                .andExpect(jsonPath("$.total", is(1)))
                .andExpect(jsonPath("$.items[0].company", is("Acme")))
                .andExpect(jsonPath("$.items[0].openJobs", is(6)))
                .andExpect(jsonPath("$.items[0].openItJobs", is(5)));
        mvc.perform(get("/api/admin/sources").param("tier", "COLD")).andExpect(jsonPath("$.total", is(0)));
        mvc.perform(get("/api/admin/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobs.openIt", is(5)))
                .andExpect(jsonPath("$.jobs.openNonIt", is(1)))
                .andExpect(jsonPath("$.newItJobs['7d']", is(5)))
                .andExpect(jsonPath("$.newItJobs['1h']", is(1)))
                .andExpect(jsonPath("$.search.documents", is(6)))
                .andExpect(jsonPath("$.projectedLoad[0].host").exists());
    }

    @Test
    void discoveryTriggerNeedsThePollingProcess() throws Exception {
        // this context doesn't poll (API-only): it holds no network lock, so it must not crawl or validate
        mvc.perform(get("/api/admin/discovery"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state", is("IDLE")));
        mvc.perform(post("/api/admin/discovery/crawl"))
                .andExpect(status().isConflict())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("./cya run")));
        mvc.perform(get("/api/admin/discovery")).andExpect(jsonPath("$.state", is("IDLE")));
    }
}
