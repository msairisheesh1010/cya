package com.cya.pipeline.classify;

import com.cya.pipeline.classify.Classification.Sponsorship;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SponsorshipDetectorTest {

    private static Sponsorship detect(String d) {
        return SponsorshipDetector.detect(d.toLowerCase());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            We are unable to sponsor visas for this role.
            This position is not eligible for visa sponsorship.
            We do not provide sponsorship now or in the future.
            Candidates must be authorized to work in the US without sponsorship.
            Applicants must be U.S. citizens.
            US citizenship is required for this position.
            An active Secret security clearance is required.
            Must be able to obtain a Top Secret clearance.
            Will not sponsor H-1B.
            """)
    void noSponsorship(String d) {
        assertThat(detect(d)).isEqualTo(Sponsorship.NO_SPONSORSHIP);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            Visa sponsorship is available for this role.
            We sponsor visas for qualified candidates.
            We offer H-1B sponsorship and green card support.
            Immigration sponsorship available.
            """)
    void sponsorshipAvailable(String d) {
        assertThat(detect(d)).isEqualTo(Sponsorship.SPONSORSHIP_AVAILABLE);
    }

    @Test
    void noBeatsAvailableWhenBothAppear() {
        assertThat(detect("Visa sponsorship is available for some roles, but this role is not eligible for "
                + "visa sponsorship.")).isEqualTo(Sponsorship.NO_SPONSORSHIP);
    }

    @Test
    void notMentioned() {
        assertThat(detect("Build distributed systems in Go.")).isEqualTo(Sponsorship.NOT_MENTIONED);
        assertThat(SponsorshipDetector.detect(null)).isEqualTo(Sponsorship.NOT_MENTIONED);
    }

    @Test
    void sponsorWordsInOtherSensesAreNotDecisions() {
        assertThat(detect("We sponsor local hackathons and our team is our sponsor."))
                .isEqualTo(Sponsorship.NOT_MENTIONED);
    }
}
