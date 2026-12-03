package com.cya.pipeline;

import com.cya.pipeline.NormalizedJob.WorkMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Dedupe, change detection and closed-job lifecycle against a real Postgres 16 with the Flyway schema. */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import(JobStore.class)
class JobStoreIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    JobStore store;
    @Autowired
    JdbcClient jdbc;

    long companyId;
    long sourceId;

    @BeforeEach
    void registry() {
        companyId = jdbc.sql("INSERT INTO companies (name, domain) VALUES ('Acme', 'acme.test') RETURNING id")
                .query(Long.class).single();
        sourceId = jdbc.sql("""
                        INSERT INTO company_sources (company_id, source_key, source_type, config)
                        VALUES (?, 'greenhouse:acme', 'GREENHOUSE', '{"boardToken":"acme"}') RETURNING id
                        """)
                .param(companyId).query(Long.class).single();
    }

    static NormalizedJob job(String id, String title) {
        return job(id, title, LocationConfidence.US_EXPLICIT);
    }

    static NormalizedJob job(String id, String title, LocationConfidence confidence) {
        return new NormalizedJob(id, title, "https://acme.test/jobs/" + id, "h" + id, "desc", "Austin, TX",
                "Austin", "TX", "US", true, confidence, WorkMode.ONSITE, null, null, null, null,
                "hash:" + id + ":" + title);
    }

    @Test
    void storesLocationConfidenceAndCorrectsAStaleOne() {
        save(List.of(job("A", "Engineer", LocationConfidence.REMOTE_UNSPECIFIED)), List.of("A"), true, true);
        assertThat(confidence("A")).isEqualTo("REMOTE_UNSPECIFIED");

        // Same content, but a fresh parse now says otherwise (e.g. a backfilled guess): the row is rewritten.
        var r = save(List.of(job("A", "Engineer", LocationConfidence.US_EXPLICIT)), List.of("A"), true, false);
        assertThat(r).isEqualTo(new SaveResultView(0, 1, 0, 0, 0));
        assertThat(confidence("A")).isEqualTo("US_EXPLICIT");

        // Nothing differs any more: only touched.
        assertThat(save(List.of(job("A", "Engineer", LocationConfidence.US_EXPLICIT)), List.of("A"), true, false))
                .isEqualTo(new SaveResultView(0, 0, 1, 0, 0));
    }

    @Test
    void refusesToStoreAUsJobWithoutConfidence() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> save(List.of(job("A", "Engineer", null)), List.of("A"), true, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private String confidence(String externalId) {
        return jdbc.sql("SELECT location_confidence FROM jobs WHERE external_id = ?").param(externalId)
                .query(String.class).single();
    }

    SaveResultView save(List<NormalizedJob> jobs, List<String> listed, boolean complete, boolean baseline) {
        var r = store.save(companyId, sourceId, jobs, listed, complete, baseline);
        return new SaveResultView(r.insertedIds().size(), r.updated(), r.unchanged(), r.reopened(), r.closed());
    }

    record SaveResultView(int inserted, int updated, int unchanged, int reopened, int closed) {}

    @Test
    void lifecycle() {
        var a = job("A", "Backend Engineer");
        var b = job("B", "Data Engineer");

        // First sync: everything is baseline.
        assertThat(save(List.of(a, b), List.of("A", "B"), true, true)).isEqualTo(new SaveResultView(2, 0, 0, 0, 0));
        assertThat(count("baseline")).isEqualTo(2);

        // Same listing again: nothing new (dedupe), nothing changed.
        assertThat(save(List.of(a, b), List.of("A", "B"), true, false)).isEqualTo(new SaveResultView(0, 0, 2, 0, 0));

        // A edited, C posted, B gone.
        var a2 = job("A", "Senior Backend Engineer");
        var c = job("C", "SRE");
        assertThat(save(List.of(a2, c), List.of("A", "C"), true, false)).isEqualTo(new SaveResultView(1, 1, 0, 0, 0));
        assertThat(jdbc.sql("SELECT title FROM jobs WHERE external_id = 'A'").query(String.class).single())
                .isEqualTo("Senior Backend Engineer");
        assertThat(jdbc.sql("SELECT baseline FROM jobs WHERE external_id = 'C'").query(Boolean.class).single())
                .isFalse();

        // An incomplete fetch must not count B as missing.
        save(List.of(a2, c), List.of("A", "C"), false, false);
        assertThat(missingPolls("B")).isEqualTo(1);

        // Missing for 3 complete polls in total -> closed on the third.
        assertThat(save(List.of(a2, c), List.of("A", "C"), true, false).closed()).isZero();
        assertThat(save(List.of(a2, c), List.of("A", "C"), true, false).closed()).isEqualTo(1);
        assertThat(count("closed_at IS NOT NULL")).isEqualTo(1);

        // B is listed again -> reopened, counters reset.
        assertThat(save(List.of(a2, b, c), List.of("A", "B", "C"), true, false).reopened()).isEqualTo(1);
        assertThat(count("closed_at IS NOT NULL")).isZero();
        assertThat(missingPolls("B")).isZero();
    }

    @Test
    void listedButFilteredJobsAreNotCountedMissing() {
        save(List.of(job("A", "Engineer")), List.of("A"), true, true);
        // A moved abroad: still listed by the source, but filtered out of the US jobs.
        save(List.of(), List.of("A"), true, false);
        assertThat(missingPolls("A")).isZero();
    }

    private int count(String where) {
        return jdbc.sql("SELECT count(*) FROM jobs WHERE " + where).query(Integer.class).single();
    }

    private int missingPolls(String externalId) {
        return jdbc.sql("SELECT missing_polls FROM jobs WHERE external_id = ?").param(externalId)
                .query(Integer.class).single();
    }
}
