package com.cya.pipeline;

import com.cya.pipeline.classify.ItClassifier.TitleVerdict;
import com.cya.pipeline.classify.JobClassifier;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DetailPlannerTest {

    private static final JobClassifier CLASSIFIER = JobClassifier.fromClasspath();

    private static JobStore.Existing stored(boolean description, String signature) {
        return new JobStore.Existing("h", false, "US_EXPLICIT", 1, Map.of(),
                signature == null ? null : Normalizer.listHash(signature), description);
    }

    @Test
    void newPostingsAlwaysGetDetailsAndAreNotLimitedByTheBacklogBudget() {
        var planner = new DetailPlanner(Map.of(), false, CLASSIFIER, 0);
        for (int i = 0; i < 50; i++) assertThat(planner.want("new" + i, "Software Engineer", "s" + i)).isTrue();
        assertThat(planner.counts().fresh()).isEqualTo(50);
        assertThat(planner.counts().deferred()).isZero();
    }

    @Test
    void theBaselineBacklogIsCappedPerPoll() {
        var planner = new DetailPlanner(Map.of(), true, CLASSIFIER, 2);
        assertThat(planner.want("a", "Data Engineer", null)).isTrue();
        assertThat(planner.want("b", "Data Engineer", null)).isTrue();
        assertThat(planner.want("c", "Data Engineer", null)).isFalse();
        assertThat(planner.counts()).isEqualTo(new DetailPlanner.Counts(0, 0, 2, 1, 0));
    }

    @Test
    void storedWithoutDescriptionIsBacklogButNewPostingsComeFirst() {
        var planner = new DetailPlanner(Map.of("old", stored(false, "x")), false, CLASSIFIER, 1);
        assertThat(planner.want("fresh", "Backend Engineer", "y")).isTrue();  // not counted against the cap
        assertThat(planner.want("old", "Backend Engineer", "x")).isTrue();    // uses the one backlog slot
        assertThat(planner.counts().fresh()).isEqualTo(1);
        assertThat(planner.counts().backlog()).isEqualTo(1);
    }

    @Test
    void storedWithDescriptionIsSkippedUnlessItsListFieldsChanged() {
        var planner = new DetailPlanner(Map.of("j", stored(true, "Engineer|Austin")), false, CLASSIFIER, 0);
        assertThat(planner.want("j", "Engineer", "Engineer|Austin")).isFalse();
        assertThat(planner.want("j", "Engineer", "Engineer|Dallas")).isTrue(); // changed: uncapped
        assertThat(planner.counts().changed()).isEqualTo(1);
    }

    @Test
    void clearlyNonItTitlesNeverGetDetails() {
        var planner = new DetailPlanner(Map.of(), false, CLASSIFIER, 100);
        assertThat(planner.want("n", "Registered Nurse - ICU", null)).isFalse();
        assertThat(planner.want("t", "Bank Teller", null)).isFalse();
        assertThat(planner.counts().skippedNotIt()).isEqualTo(2);
        assertThat(planner.known("n")).isFalse();
    }

    @Test
    void titleVerdicts() {
        assertThat(CLASSIFIER.titleVerdict("Senior Software Engineer")).isEqualTo(TitleVerdict.IT);
        assertThat(CLASSIFIER.titleVerdict("Engineer")).isEqualTo(TitleVerdict.NEEDS_DESCRIPTION);
        // rescue rules can still make a "Product Manager" IT from its description
        assertThat(CLASSIFIER.titleVerdict("Product Manager, Payments")).isNotEqualTo(TitleVerdict.NOT_IT);
        assertThat(CLASSIFIER.titleVerdict("Registered Nurse")).isEqualTo(TitleVerdict.NOT_IT);
        assertThat(CLASSIFIER.titleVerdict("Store Associate")).isEqualTo(TitleVerdict.NOT_IT);
    }
}
