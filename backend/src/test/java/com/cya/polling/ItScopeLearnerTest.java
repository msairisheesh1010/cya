package com.cya.polling;

import com.cya.polling.ItFamilies.Verdict;
import com.cya.polling.ItScopeLearner.FamilyStats;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ItScopeLearnerTest {

    /** Family names seen live on accenture, target, capitalone, kroger, jpmc (2026-12-03). */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Software Engineering | IT",
            "AI & Data | IT",
            "Information Technology Operations | IT",
            "Technology & Information Architectures | IT",
            "Engineering & Networks | IT",
            "Digital | IT",
            "Product Management | IT",
            "Predictive Science | IT",
            "Store Operations | NOT_IT",
            "Facility Eng/Construction/Maintenance | NOT_IT",
            "Supply Chain/Logistics | NOT_IT",
            "Human Resources | NOT_IT",
            "Associate Bankers | NOT_IT",
            "Sales as a Service | NOT_IT",
            "Consulting | UNMAPPED",
            "Security | UNMAPPED",
            "Business Process Delivery | UNMAPPED",
    })
    void namesGiveAFirstGuess(String name, Verdict verdict) {
        assertThat(ItFamilies.verdict(name)).isEqualTo(verdict);
    }

    private final ItScopeLearner learner = new ItScopeLearner(null, null, new ObjectMapper());

    @Test
    void jobsDecideWhatTheNameDoesNotAndTheyWinOverTheName() {
        var scope = learner.scope("jobFamilyGroup", List.of(
                new FamilyStats("swe", "Software Engineering", 900, 300, 290, Verdict.IT),
                new FamilyStats("cons", "Consulting", 500, 120, 40, Verdict.UNMAPPED),        // IT jobs inside
                new FamilyStats("hr", "Human Resources", 80, 30, 0, Verdict.NOT_IT),
                new FamilyStats("ops", "Store Operations", 5000, 4000, 12, Verdict.NOT_IT),   // 0.3%: noise
                new FamilyStats("fin", "Finance", 100, 40, 9, Verdict.NOT_IT),                // 22%: data wins
                new FamilyStats("sec", "Security", 60, 20, 0, Verdict.UNMAPPED)));             // unknown, no IT

        assertThat(scope.path("itIds").toString()).isEqualTo("[\"swe\",\"cons\",\"fin\"]");
        assertThat(scope.path("itJobs").asInt()).isEqualTo(351);
        assertThat(scope.path("itJobsInScope").asInt()).isEqualTo(339);
        assertThat(scope.path("recall").asDouble()).isEqualTo(0.966);
        assertThat(scope.path("scopedListed").asInt()).isEqualTo(1500);  // vs 6640 listed in all families
        assertThat(scope.path("families").get(1).path("reason").asText()).isEqualTo("jobs");
    }

    @Test
    void aBigUnmappedFamilyWithAFewItJobsIsLeftToTheFullSync() {
        var scope = learner.scope("jobFamilyGroup", List.of(
                new ItScopeLearner.FamilyStats("interns", "Internships and Devlpmt Pgms", 2833, 592, 5, Verdict.UNMAPPED),
                new ItScopeLearner.FamilyStats("admin", "Business Administration", 58, 26, 1, Verdict.UNMAPPED),
                new ItScopeLearner.FamilyStats("tech", "Technology", 129, 112, 88, Verdict.IT)));
        assertThat(ItScopeLearner.itIds(scope)).containsExactly("admin", "tech");
        assertThat(scope.path("families").get(0).path("reason").asText()).startsWith("too costly");
    }

    @Test
    void anIncompleteSyncOnlyAddsFamilies() {
        // Capital One, 2026-12-04: the sync stopped after 2 of 28 families; the other IT families must stay
        var previous = learner.scope("jobFamilyGroup", List.of(
                new FamilyStats("swe", "Software-Engineering", 400, 390, 380, Verdict.IT),
                new FamilyStats("cyber", "Cyber", 60, 60, 55, Verdict.IT)));
        var partial = learner.scope("jobFamilyGroup", List.of(
                new FamilyStats("ai", "AI & ML Engineering and Sciences", 50, 50, 49, Verdict.IT),
                new FamilyStats("swe", "Software-Engineering", 0, 0, 0, Verdict.IT)));
        ItScopeLearner.keepPrevious(partial, previous);
        assertThat(ItScopeLearner.itIds(partial)).containsExactlyInAnyOrder("ai", "swe", "cyber");
        assertThat(partial.path("partial").asBoolean()).isTrue();
    }
}
