package com.cya.polling;

import com.cya.config.DiscoveryProperties;
import com.cya.config.PollingProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A full sync's share of its host never goes above 80%: a share of 1 or more would turn its pacing off. */
class FullSyncShareCapTest {

    private static final PollCost NO_COSTS = new PollCost(null, null, null, null) {
        @Override
        public List<SourceCost> all() {
            return List.of();
        }
    };

    private static PollingProperties polling(PollingProperties.RateLimit rateLimit) {
        return new PollingProperties(false, Duration.ofSeconds(5), 4, Duration.ofHours(2), null, 0.2,
                Duration.ofMinutes(1), Duration.ofHours(1), 3, 3, rateLimit);
    }

    private static FullSyncGate gate(PollingProperties polling) {
        return new FullSyncGate(new HostRateLimiter(polling), NO_COSTS, polling,
                new DiscoveryProperties(null, 1, null, 3, 3, 2, List.of()));
    }

    @Test
    void aHostSlowerThanItsPlatformsTenantsIsCappedAtEightyPercent() {
        // iCIMS tenants 0.5/s, but one tenant is configured at 0.25/s: the group pace (0.4/s) is 160% of that host
        var gate = gate(polling(new PollingProperties.RateLimit(2, 2,
                Map.of(".icims.com", new PollingProperties.HostLimit(0.5, 1),
                        "slow.icims.com", new PollingProperties.HostLimit(0.25, 1)),
                Map.of(".icims.com", new PollingProperties.HostLimit(2, 2)))));
        assertThat(gate.share("slow.icims.com")).isEqualTo(0.8);
        assertThat(gate.share("careers-axway.icims.com")).isCloseTo(0.8, org.assertj.core.data.Offset.offset(1e-9));
    }

    /** Every group of the shipped config: is any host's full-sync pace above 80% of its limit (before the cap)? */
    @Test
    void noGroupOfTheShippedConfigNeedsTheCap() throws Exception {
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        var rateLimit = Binder.get(env).bind("cya.polling.rate-limit", PollingProperties.RateLimit.class).get();
        var polling = polling(rateLimit);
        var limiter = new HostRateLimiter(polling);
        var gate = gate(polling);

        assertThat(rateLimit.platforms()).containsKeys(".myworkdayjobs.com", ".icims.com", ".oraclecloud.com", ".bamboohr.com");
        for (String key : rateLimit.hosts().keySet()) {
            String host = key.startsWith(".") ? "tenant" + key : key;
            double uncapped = gate.capacity(gate.group(host)).pace() / limiter.limitFor(host).perSecond();
            assertThat(uncapped).as(host).isLessThanOrEqualTo(0.8 + 1e-9);
            assertThat(gate.share(host)).as(host).isLessThanOrEqualTo(0.8);
        }
    }
}
