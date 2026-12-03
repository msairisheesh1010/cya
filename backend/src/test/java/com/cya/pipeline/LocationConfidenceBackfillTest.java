package com.cya.pipeline;

import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class LocationConfidenceBackfillTest {

    private final LocationConfidenceBackfill backfill = new LocationConfidenceBackfill();

    @ParameterizedTest
    @EnumSource(value = SourceType.class, names = {"GREENHOUSE", "LEVER", "ASHBY"})
    void usTextIsExplicitForAnySource(SourceType type) {
        assertThat(backfill.infer("New York, NY (HQ)", type)).isEqualTo(LocationConfidence.US_EXPLICIT);
    }

    @ParameterizedTest
    @EnumSource(value = SourceType.class, names = {"GREENHOUSE", "LEVER", "ASHBY"})
    void bareRemoteTextIsUnspecified(SourceType type) {
        assertThat(backfill.infer("Remote, Global", type)).isEqualTo(LocationConfidence.REMOTE_UNSPECIFIED);
    }

    @Test
    void unusableGreenhouseTextMustHaveComeFromOffices() {
        assertThat(backfill.infer("N/A", SourceType.GREENHOUSE)).isEqualTo(LocationConfidence.US_FROM_OFFICE);
        assertThat(backfill.infer(null, SourceType.GREENHOUSE)).isEqualTo(LocationConfidence.US_FROM_OFFICE);
    }

    @Test
    void unusableLeverOrAshbyTextMustHaveComeFromTheCountryField() {
        assertThat(backfill.infer("HQ", SourceType.LEVER)).isEqualTo(LocationConfidence.US_EXPLICIT);
        assertThat(backfill.infer("Hybrid", SourceType.ASHBY)).isEqualTo(LocationConfidence.US_EXPLICIT);
    }
}
