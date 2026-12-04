package com.cya.polling;

import com.cya.registry.SourceStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PollWorkerStatusTest {

    private final PollWorker worker = new PollWorker(null, null, null, null, null, null, null, PollTimingTest.props(), null, null, null, false,
            null, null, null);

    @Test
    void transientErrorsDegradeAfterThreshold() {
        assertThat(worker.statusAfterFailure(SourceStatus.ACTIVE, 1, true)).isEqualTo(SourceStatus.ACTIVE);
        assertThat(worker.statusAfterFailure(SourceStatus.ACTIVE, 3, true)).isEqualTo(SourceStatus.DEGRADED);
        // Transient errors never mark a source BROKEN, however many.
        assertThat(worker.statusAfterFailure(SourceStatus.DEGRADED, 50, true)).isEqualTo(SourceStatus.DEGRADED);
    }

    @Test
    void permanentErrorsBreakAfterThreshold() {
        assertThat(worker.statusAfterFailure(SourceStatus.ACTIVE, 2, false)).isEqualTo(SourceStatus.ACTIVE);
        assertThat(worker.statusAfterFailure(SourceStatus.ACTIVE, 3, false)).isEqualTo(SourceStatus.BROKEN);
    }

    @Test
    void disabledStaysDisabled() {
        assertThat(worker.statusAfterFailure(SourceStatus.DISABLED, 9, false)).isEqualTo(SourceStatus.DISABLED);
    }
}
