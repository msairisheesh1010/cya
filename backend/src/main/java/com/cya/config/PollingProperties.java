package com.cya.config;

import com.cya.registry.PollTier;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/** {@code cya.polling.*} — see application.yml for defaults and meaning. */
@ConfigurationProperties(prefix = "cya.polling")
public record PollingProperties(
        boolean enabled,
        Duration tickInterval,
        int maxConcurrent,
        Duration lease,
        Tiers tiers,
        double jitter,
        Duration backoffBase,
        Duration backoffMax,
        int degradedAfterErrors,
        int brokenAfterPermanentErrors,
        RateLimit rateLimit) {

    public record Tiers(Duration hot, Duration warm, Duration cold) {
        public Duration of(PollTier tier) {
            return switch (tier) {
                case HOT -> hot;
                case WARM -> warm;
                case COLD -> cold;
            };
        }
    }

    /**
     * @param hosts     per-host limit; key is a host, or ".example.com" for each subdomain on its own (so every
     *                  Workday tenant host gets this limit separately)
     * @param platforms aggregate limit shared by every host under a suffix, e.g. ".myworkdayjobs.com": all
     *                  tenants together. Applies on top of the per-host limit.
     */
    public record RateLimit(double defaultPerSecond, int defaultBurst, Map<String, HostLimit> hosts,
                            Map<String, HostLimit> platforms) {
        public RateLimit {
            hosts = hosts == null ? Map.of() : Map.copyOf(hosts);
            platforms = platforms == null ? Map.of() : Map.copyOf(platforms);
        }
    }

    public record HostLimit(double perSecond, int burst) {}
}
