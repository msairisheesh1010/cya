package com.cya.polling;

import com.cya.config.DiscoveryProperties;
import com.cya.config.PollingProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Validation inside `run` reserves a share of a group; polling and syncs then get only what is left of 80%. */
class FullSyncGateReservationTest {

    private static final String SR = "api.smartrecruiters.com"; // a one-host group, 2/s

    private final PollingProperties polling = new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofHours(2), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(2, 2, Map.of(), Map.of()));
    private final PollCost noCosts = new PollCost(null, null, null, null) {
        @Override
        public List<SourceCost> all() {
            return List.of();
        }
    };
    private final FullSyncGate gate = new FullSyncGate(new HostRateLimiter(polling), noCosts, polling,
            new DiscoveryProperties(null, 1, null, 3, 3, 2, List.of()));

    @Test
    void aReservationCountsAsSteadyLoadUntilReleased() {
        assertThat(gate.tryReserve(SR, 0.1)).isTrue();
        assertThat(gate.reservedShare(SR)).isEqualTo(0.1);
        var cap = gate.capacity(SR);
        assertThat(cap.steadyNeed()).isCloseTo(0.2, org.assertj.core.data.Offset.offset(1e-9)); // 10% of 2/s
        assertThat(cap.pace()).isCloseTo(1.4, org.assertj.core.data.Offset.offset(1e-9)); // syncs get 80% - 10%
        assertThat(gate.share(SR)).isCloseTo(0.7, org.assertj.core.data.Offset.offset(1e-9));

        gate.release(SR, 0.1);
        assertThat(gate.reservedShare(SR)).isZero();
        assertThat(gate.capacity(SR).steadyNeed()).isZero();
    }

    @Test
    void aReservationMustFitWithinEightyPercent() {
        assertThat(gate.tryReserve(SR, 0.5)).isTrue();
        assertThat(gate.tryReserve(SR, 0.2)).isTrue();  // 70%
        assertThat(gate.tryReserve(SR, 0.2)).isFalse(); // would be 90%
        assertThat(gate.reservedShare(SR)).isEqualTo(0.7, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void aRunningFirstSyncAlreadyUsesTheRoom() {
        gate.startBaseline(SR); // paced at 80% of the host: nothing left
        assertThat(gate.tryReserve(SR, 0.1)).isFalse();
        gate.finish(SR, true);
        assertThat(gate.tryReserve(SR, 0.1)).isTrue();
    }

    @Test
    void groupsAreIndependent() {
        assertThat(gate.tryReserve(SR, 0.1)).isTrue();
        assertThat(gate.reservedShare("api.lever.co")).isZero();
        assertThat(gate.capacity("api.lever.co").steadyNeed()).isZero();
    }
}
