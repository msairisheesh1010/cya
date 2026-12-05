package com.cya.polling;

import com.cya.adapters.SourceType;
import com.cya.config.DetailProperties;
import com.cya.config.PollingProperties;
import com.cya.registry.PollTier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CostAwareTieringTest {

    private static final PollingProperties.HostLimit TENANT = new PollingProperties.HostLimit(1.0, 2);
    private static final PollingProperties.HostLimit WORKDAY = new PollingProperties.HostLimit(5.0, 5);
    private final PollingProperties polling = PollTimingTest.props(new PollingProperties.RateLimit(2.0, 2,
            Map.of(".myworkdayjobs.com", TENANT), Map.of(".myworkdayjobs.com", WORKDAY)));
    private final DetailProperties details = new DetailProperties(200, Duration.ofHours(24), null);
    private final HostRateLimiter limiter = new HostRateLimiter(polling);
    private final TierManager tiers = new TierManager(null, null, polling, null, limiter, details);

    private static PollCost.SourceCost workday(long id, String tenant, double steady, PollTier tier) {
        return new PollCost.SourceCost(id, SourceType.WORKDAY, tenant + ".wd5.myworkdayjobs.com", ".myworkdayjobs.com",
                tier, steady, steady * 5, true, true);
    }

    @Test
    void anExpensiveTenantIsLoweredUntilItsHostFitsUnderEightyPercent() {
        // 720 requests every 5 minutes = 2.4 req/s on a 1 req/s tenant host; every 30 minutes = 0.4 req/s
        var target = workday(1, "target", 720, PollTier.HOT);
        Map<Long, PollTier> desired = new HashMap<>(Map.of(1L, PollTier.HOT));
        tiers.capByCost(List.of(target), desired);
        assertThat(desired.get(1L)).isEqualTo(PollTier.WARM);
    }

    @Test
    void aCheapScopedTenantStaysHot() {
        // 6 requests per scoped poll: 0.02 req/s at HOT
        Map<Long, PollTier> desired = new HashMap<>(Map.of(1L, PollTier.HOT));
        tiers.capByCost(List.of(workday(1, "usaa", 6, PollTier.HOT)), desired);
        assertThat(desired.get(1L)).isEqualTo(PollTier.HOT);
    }

    @Test
    void thePlatformAggregateLowersTheMostExpensiveTenantsFirst() {
        // 40 tenants at 100 requests/HOT poll: 0.33 req/s each, fine per host, 13.3 req/s for *.myworkdayjobs.com
        Map<Long, PollTier> desired = new HashMap<>();
        var list = new java.util.ArrayList<PollCost.SourceCost>();
        for (long i = 0; i < 40; i++) {
            list.add(workday(i, "t" + i, i == 0 ? 200 : 100, PollTier.HOT));
            desired.put(i, PollTier.HOT);
        }
        tiers.capByCost(list, desired);

        assertThat(desired.get(0L)).isNotEqualTo(PollTier.HOT); // the most expensive one goes first
        double need = 0;
        for (var c : list) need += c.need(desired.get(c.id()), polling, details);
        assertThat(need).isLessThanOrEqualTo(0.8 * 5.0);
        assertThat(desired.values()).contains(PollTier.HOT); // only as many as needed were lowered
    }
}
