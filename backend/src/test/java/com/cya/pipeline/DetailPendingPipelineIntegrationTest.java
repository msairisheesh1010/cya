package com.cya.pipeline;

import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.cya.pipeline.classify.JobClassifier;
import com.cya.registry.CompanySource;
import com.cya.registry.PollTier;
import com.cya.registry.SourceStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Enterprise adapters skip the per-job detail request for jobs already stored. Those jobs arrive with list
 * fields only; the stored description, detail hints and classification must survive, and an unchanged job must
 * not be rewritten (or re-indexed) on every poll.
 */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import(JobStore.class)
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
class DetailPendingPipelineIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    JobStore store;
    @Autowired
    JdbcClient jdbc;

    final JobClassifier classifier = JobClassifier.fromClasspath();
    JobPipeline pipeline;
    long companyId;
    long sourceId;

    @BeforeEach
    void setUp() {
        pipeline = new JobPipeline(new Normalizer(new LocationParser()), classifier, store);
        companyId = jdbc.sql("INSERT INTO companies (name, domain) VALUES ('Acme', 'acme.test') RETURNING id")
                .query(Long.class).single();
        sourceId = jdbc.sql("""
                        INSERT INTO company_sources (company_id, source_key, source_type, config)
                        VALUES (?, 'workday:acme', 'WORKDAY', '{}') RETURNING id
                        """)
                .param(companyId).query(Long.class).single();
    }

    private CompanySource source(Instant lastSuccess) {
        return new CompanySource(sourceId, companyId, "Acme", "workday:acme", SourceType.WORKDAY,
                new ObjectMapper().createObjectNode(), PollTier.WARM, null, null, null, null, lastSuccess, 1, 0,
                SourceStatus.ACTIVE);
    }

    /** "Engineer" alone is ambiguous: IT or not depends on the description. */
    private static RawJob listOnly(String id, String title, String location) {
        var extra = new HashMap<String, String>();
        extra.put(RawJob.Extra.LIST_SIGNATURE, title + "|" + location);
        extra.put(RawJob.Extra.DETAIL_PENDING, "true");
        return new RawJob(id, title, "https://acme.test/jobs/" + id, location, null, null, null, extra);
    }

    private static RawJob detailed(String id, String title, String location, String description) {
        var extra = new HashMap<String, String>();
        extra.put(RawJob.Extra.LIST_SIGNATURE, title + "|" + location);
        extra.put(RawJob.Extra.EMPLOYMENT_TYPE, "Full time"); // only the detail call gives this
        return new RawJob(id, title, "https://acme.test/jobs/" + id, location, description, null, null, extra);
    }

    private Map<String, Object> row(String id) {
        return jdbc.sql("""
                        SELECT description_text, is_it, employment_type, list_hash, index_dirty_at, title
                        FROM jobs WHERE external_id = ?
                        """)
                .param(id).query().singleRow();
    }

    private static final String SOFTWARE = "You will build backend services in Java and Kubernetes, own APIs, "
            + "write code with our software engineering team, design distributed systems and cloud infrastructure.";

    @Test
    void backlogWithoutDetailThenDetailThenListOnlyKeepsEverything() {
        // 1. baseline poll, detail budget exhausted: inserted from the list alone, not IT without a description
        pipeline.process(source(null), List.of(listOnly("A", "Engineer", "Austin, TX")), true, false);
        assertThat(row("A").get("description_text")).isNull();
        assertThat(row("A").get("is_it")).isEqualTo(false);
        assertThat(row("A").get("list_hash")).isNotNull();

        // 2. a later poll fetches the detail: description stored, reclassified as IT
        Instant synced = Instant.now();
        pipeline.process(source(synced), List.of(detailed("A", "Engineer", "Austin, TX", SOFTWARE)), true, false);
        assertThat((String) row("A").get("description_text")).contains("Kubernetes");
        assertThat(row("A").get("is_it")).isEqualTo(true);
        assertThat(row("A").get("employment_type")).isEqualTo("FULL_TIME");
        jdbc.sql("UPDATE jobs SET index_dirty_at = NULL").update();

        // 3. regular poll, detail skipped (already stored): nothing rewritten, nothing re-indexed
        var r = pipeline.process(source(synced), List.of(listOnly("A", "Engineer", "Austin, TX")), true, false);
        assertThat(r.updated()).isZero();
        assertThat((String) row("A").get("description_text")).contains("Kubernetes");
        assertThat(row("A").get("is_it")).isEqualTo(true);
        assertThat(row("A").get("employment_type")).isEqualTo("FULL_TIME");
        assertThat(row("A").get("index_dirty_at")).isNull();
    }

    @Test
    void aListChangeWithoutDetailKeepsTheStoredDescriptionAndHints() {
        Instant synced = Instant.now();
        pipeline.process(source(null), List.of(detailed("B", "Engineer", "Austin, TX", SOFTWARE)), true, false);

        // the title changed, but this poll had no budget for the detail
        var r = pipeline.process(source(synced), List.of(listOnly("B", "Senior Engineer", "Austin, TX")), true, false);

        assertThat(r.updated()).isEqualTo(1);
        assertThat(row("B").get("title")).isEqualTo("Senior Engineer");
        assertThat((String) row("B").get("description_text")).contains("Kubernetes");
        assertThat(row("B").get("is_it")).isEqualTo(true);
        assertThat(row("B").get("employment_type")).isEqualTo("FULL_TIME");
    }

    @Test
    void newPostingsAfterTheBaselineAreNew() {
        pipeline.process(source(null), List.of(listOnly("C", "Engineer", "Austin, TX")), true, false);
        var r = pipeline.process(source(Instant.now()), List.of(listOnly("C", "Engineer", "Austin, TX"),
                detailed("D", "Software Engineer", "Austin, TX", SOFTWARE)), true, false);
        assertThat(r.newJobs()).isEqualTo(1);
        assertThat(r.newJobIds()).hasSize(1);
    }
}
