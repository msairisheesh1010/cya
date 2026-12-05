package com.cya.polling;

import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BaselineAdmissionTest {

    private static final String WD = ".myworkdayjobs.com";

    /** Workday: 5/s for all tenants, each full sync paced at 0.8/s. */
    private static FullSyncGate.Capacity workday(double steady, double full, int runningFull, int runningBaseline) {
        int slots = Math.max(1, (int) Math.floor((0.8 * 5.0 - steady) / 0.8 + 1e-9));
        return new FullSyncGate.Capacity(WD, 5.0, steady, full, 0.8, slots, runningFull, runningBaseline);
    }

    private static List<BaselineAdmission.Queued> queued(int n, int estimate) {
        List<BaselineAdmission.Queued> q = new ArrayList<>();
        for (int i = 0; i < n; i++) q.add(new BaselineAdmission.Queued(i, "t" + i + ".wd1" + WD, SourceType.WORKDAY, 500 - i, estimate));
        return q;
    }

    @Test
    void admitsIntoFreeSlotsKeepingOneForDailyFullSyncs() {
        // 80% of 5/s = 4/s; regular polls 1.6/s -> (4 - 1.6) / 0.8 = 3 slots; one kept for daily full syncs
        var p = BaselineAdmission.plan(WD, queued(10, 50), workday(1.6, 0.3, 0, 0), 0, 0, 0, 60, 0.8);
        assertThat(p.capacity().slots()).isEqualTo(3);
        assertThat(p.admit()).hasSize(2);
        assertThat(p.limitedBy()).isEqualTo("slots");
        assertThat(p.admit().getFirst().usJobs()).isEqualTo(500); // most US jobs first
    }

    @Test
    void runningAndAdmittedButNotStartedSyncsHoldSlots() {
        var p = BaselineAdmission.plan(WD, queued(10, 50), workday(1.6, 0.3, 1, 0), 1, 0, 0, 60, 0.8);
        assertThat(p.admit()).isEmpty(); // 3 slots - 1 kept - 1 running - 1 admitted = 0
    }

    @Test
    void thePerHourCapLimits() {
        var p = BaselineAdmission.plan(WD, queued(10, 50), workday(0.4, 0.1, 0, 0), 0, 59, 59 * 50L, 60, 0.8);
        assertThat(p.admit()).hasSize(1);
        assertThat(p.limitedBy()).isEqualTo("per-hour cap");
    }

    @Test
    void theHourlyRequestBudgetLimits() {
        // budget = (4 - 3.2) * 3600 = 2,880 requests; 2,700 already reserved: a 500-request first sync doesn't fit
        var p = BaselineAdmission.plan(WD, queued(3, 500), workday(3.2, 0.0, 0, 0), 0, 5, 2_700, 60, 0.8);
        assertThat(p.admit()).isEmpty();
        assertThat(p.limitedBy()).isIn("hourly budget", "slots");
    }

    @Test
    void noFirstSyncWhenRegularPollsAlreadyUseTheGroupsShare() {
        var p = BaselineAdmission.plan(WD, queued(3, 50), workday(3.5, 0.2, 0, 0), 0, 0, 0, 60, 0.8);
        assertThat(p.admit()).isEmpty();
        assertThat(p.limitedBy()).isEqualTo("steady load");
    }

    @Test
    void aBigFirstSyncStillGetsInWhenNothingElseIsReserved() {
        // a 5,000-request tenant exceeds the hourly budget on its own: it must not wait forever
        var p = BaselineAdmission.plan(WD, queued(1, 5_000), workday(1.6, 0.0, 0, 0), 0, 0, 0, 60, 0.8);
        assertThat(p.admit()).hasSize(1);
    }

    @Test
    void aOneHostGroupWithSomeRegularLoadStillAdmitsOneAtATime() {
        // api.smartrecruiters.com is its own group: 2/s, 80% = 1.6/s. A first sync takes what regular polls leave.
        double steady = 0.005, headroom = 0.8 * 2.0 - steady;
        double pace = Math.min(1.6, Math.max(headroom, FullSyncGate.MIN_PACE_SHARE * 2.0));
        var cap = new FullSyncGate.Capacity("api.smartrecruiters.com", 2.0, steady, 0.0, pace, 1, 0, 0);
        var q = List.of(new BaselineAdmission.Queued(1, "api.smartrecruiters.com", SourceType.SMARTRECRUITERS, 300, 100),
                new BaselineAdmission.Queued(2, "api.smartrecruiters.com", SourceType.SMARTRECRUITERS, 200, 100));
        var p = BaselineAdmission.plan("api.smartrecruiters.com", q, cap, 0, 0, 0, 60, 0.8);
        assertThat(p.admit()).hasSize(1);
        assertThat(p.limitedBy()).isEqualTo("slots");
        assertThat(steady + pace).isLessThanOrEqualTo(0.8 * 2.0 + 1e-9); // regular + the first sync stay within 80%
    }

    @Test
    void estimatesGrowWithUsJobs() {
        assertThat(BaselineAdmission.estimate(SourceType.WORKDAY, 100)).isEqualTo(2 + 5 + 50);
        assertThat(BaselineAdmission.estimate(SourceType.WORKDAY, 1_000)).isEqualTo(2 + 50 + 25 + 200); // families, capped details
        assertThat(BaselineAdmission.estimate(SourceType.JOBVITE, 40)).isEqualTo(2 + 20);
    }
}
