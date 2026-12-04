package com.cya.pipeline;

import com.cya.pipeline.NormalizedJob.WorkMode;
import com.cya.pipeline.classify.Classification;
import com.cya.pipeline.classify.Classification.EmploymentType;
import com.cya.pipeline.classify.Classification.Level;
import com.cya.pipeline.classify.Classification.Salary;
import com.cya.pipeline.classify.Classification.SalaryPeriod;
import com.cya.pipeline.classify.Classification.Sponsorship;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Dedupe, change detection and closed-job lifecycle against a real Postgres 16 with the Flyway schema. */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import(JobStore.class)
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
class JobStoreIntegrationTest {

    static final int VERSION = 7;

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
        return job(id, title, confidence, Map.of());
    }

    static NormalizedJob job(String id, String title, LocationConfidence confidence, Map<String, String> hints) {
        var salary = new Salary(new BigDecimal("50.00"), new BigDecimal("60.00"), "USD", SalaryPeriod.HOUR,
                new BigDecimal("104000.00"), new BigDecimal("124800.00"));
        var c = new Classification(true, "Software Engineering", "Backend", Level.SENIOR, "backend", WorkMode.ONSITE,
                EmploymentType.CONTRACT, Sponsorship.NO_SPONSORSHIP, List.of("Java", "AWS"), salary);
        return new NormalizedJob(id, title, "https://acme.test/jobs/" + id, "h" + id, "desc", "Austin, TX",
                "Austin", "TX", "US", true, confidence, false, hints, null, "hash:" + id + ":" + title,
                "list:" + id + ":" + title, false, c);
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
    void storesClassificationWithPostedHourlyPayAndMarksTheRowForIndexing() {
        save(List.of(job("A", "Senior Java Engineer")), List.of("A"), true, true);
        var row = jdbc.sql("""
                        SELECT is_it, category, subcategory, level, array_to_string(tech_tags, ','), work_mode,
                               employment_type, sponsorship, salary_min, salary_period, salary_max_annual,
                               classifier_version, classifier_rule, index_dirty_at IS NOT NULL
                        FROM jobs WHERE external_id = 'A'
                        """)
                .query((rs, n) -> List.of(rs.getBoolean(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                        rs.getBigDecimal(9).toPlainString(), rs.getString(10), rs.getBigDecimal(11).toPlainString(),
                        rs.getInt(12), rs.getString(13), rs.getBoolean(14)))
                .single();
        assertThat(row).containsExactly(true, "Software Engineering", "Backend", "SENIOR", "Java,AWS", "ONSITE",
                "CONTRACT", "NO_SPONSORSHIP", "50.00", "HOUR", "124800.00", VERSION, "backend", true);
    }

    @Test
    void newClassifierVersionOrNewHintsRewriteTheRow() {
        save(List.of(job("A", "Engineer")), List.of("A"), true, true);
        assertThat(save(List.of(job("A", "Engineer")), List.of("A"), true, false))
                .isEqualTo(new SaveResultView(0, 0, 1, 0, 0));
        // Rules changed: same content is reclassified and stored.
        assertThat(save(List.of(job("A", "Engineer")), List.of("A"), true, false, VERSION + 1))
                .isEqualTo(new SaveResultView(0, 1, 0, 0, 0));
        // The ATS now gives a field we did not have before.
        var withHint = job("A", "Engineer", LocationConfidence.US_EXPLICIT, Map.of("employmentType", "Contract"));
        assertThat(save(List.of(withHint), List.of("A"), true, false, VERSION + 1))
                .isEqualTo(new SaveResultView(0, 1, 0, 0, 0));
        assertThat(jdbc.sql("SELECT source_hints->>'employmentType' FROM jobs WHERE external_id = 'A'")
                .query(String.class).single()).isEqualTo("Contract");
        assertThat(save(List.of(withHint), List.of("A"), true, false, VERSION + 1))
                .isEqualTo(new SaveResultView(0, 0, 1, 0, 0));
    }

    @Test
    void closingAndReopeningMarkTheRowForIndexing() {
        save(List.of(job("A", "Engineer")), List.of("A"), true, true);
        jdbc.sql("UPDATE jobs SET index_dirty_at = NULL").update();
        for (int i = 0; i < JobStore.CLOSE_AFTER_MISSING_POLLS; i++) save(List.of(), List.of(), true, false);
        assertThat(count("closed_at IS NOT NULL AND index_dirty_at IS NOT NULL")).isEqualTo(1);

        jdbc.sql("UPDATE jobs SET index_dirty_at = NULL").update();
        save(List.of(job("A", "Engineer")), List.of("A"), true, false);   // listed again, unchanged
        assertThat(count("closed_at IS NULL AND index_dirty_at IS NOT NULL")).isEqualTo(1);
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
        return save(jobs, listed, complete, baseline, VERSION);
    }

    SaveResultView save(List<NormalizedJob> jobs, List<String> listed, boolean complete, boolean baseline,
                        int version) {
        var r = store.save(companyId, sourceId, jobs, listed, complete, baseline, version);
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
