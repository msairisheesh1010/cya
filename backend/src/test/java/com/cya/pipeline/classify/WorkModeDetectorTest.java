package com.cya.pipeline.classify;

import com.cya.pipeline.NormalizedJob.WorkMode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkModeDetectorTest {

    private static WorkMode detect(String hint, String title, boolean remoteLoc, String loc, String desc) {
        return WorkModeDetector.detect(hint, TitleNormalizer.normalize(title), remoteLoc, loc,
                desc == null ? null : desc.toLowerCase());
    }

    @Test
    void explicitAtsFieldWins() {
        assertThat(detect("ONSITE", "Engineer (Remote)", true, "Remote", null)).isEqualTo(WorkMode.ONSITE);
    }

    @Test
    void unknownHintFallsThrough() {
        assertThat(detect("UNKNOWN", "Engineer (Remote)", false, "NYC", null)).isEqualTo(WorkMode.REMOTE);
        assertThat(detect("something", "Engineer - Hybrid", false, "NYC", null)).isEqualTo(WorkMode.HYBRID);
    }

    @Test
    void title() {
        assertThat(detect(null, "Staff AI Engineer (Remote)", false, "NYC", null)).isEqualTo(WorkMode.REMOTE);
        assertThat(detect(null, "Senior Engineer - Hybrid", false, "NYC", null)).isEqualTo(WorkMode.HYBRID);
        assertThat(detect(null, "Data Engineer (Onsite)", false, "NYC", null)).isEqualTo(WorkMode.ONSITE);
    }

    @Test
    void location() {
        assertThat(detect(null, "Engineer", false, "Hybrid - Austin, TX", null)).isEqualTo(WorkMode.HYBRID);
        assertThat(detect(null, "Engineer", true, "Remote - US", null)).isEqualTo(WorkMode.REMOTE);
    }

    @Test
    void descriptionHybridBeatsOnsiteBeatsRemote() {
        assertThat(detect(null, "Engineer", false, "NYC",
                "This is a hybrid role, in office 3 days a week. Remote work on Fridays."))
                .isEqualTo(WorkMode.HYBRID);
        assertThat(detect(null, "Engineer", false, "NYC", "This role is fully remote within the US."))
                .isEqualTo(WorkMode.REMOTE);
    }

    @Test
    void nothingSaidIsUnknown() {
        assertThat(detect(null, "Engineer", false, "NYC", "Build great things.")).isEqualTo(WorkMode.UNKNOWN);
        assertThat(detect(null, "Engineer", false, null, null)).isEqualTo(WorkMode.UNKNOWN);
    }
}
