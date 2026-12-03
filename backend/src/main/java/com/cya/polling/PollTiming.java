package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.registry.PollTier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/** When to poll next: tier interval with jitter on success, exponential backoff on failure. */
@Component
public class PollTiming {

    private final PollingProperties props;
    private final DoubleSupplier random; // uniform [0, 1)

    @Autowired
    public PollTiming(PollingProperties props) {
        this(props, () -> ThreadLocalRandom.current().nextDouble());
    }

    PollTiming(PollingProperties props, DoubleSupplier random) {
        this.props = props;
        this.random = random;
    }

    /** Tier interval ± jitter (e.g. 30 min ± 20%) so sources don't all fire in lockstep. */
    public Instant nextAfterSuccess(PollTier tier, Instant now) {
        return now.plus(jittered(props.tiers().of(tier)));
    }

    /** base * 2^(errors-1) with jitter, capped at max, and never sooner than the server's Retry-After. */
    public Instant nextAfterFailure(int consecutiveErrors, Duration retryAfter, Instant now) {
        return now.plus(backoff(consecutiveErrors, retryAfter));
    }

    Duration backoff(int consecutiveErrors, Duration retryAfter) {
        int exp = Math.max(0, Math.min(consecutiveErrors - 1, 20));
        long base = props.backoffBase().toMillis();
        long max = props.backoffMax().toMillis();
        long delay = Math.min(max, base * (1L << exp));
        Duration d = jittered(Duration.ofMillis(delay));
        if (retryAfter != null && retryAfter.compareTo(d) > 0) d = retryAfter;
        return d;
    }

    Duration jittered(Duration d) {
        double factor = 1 + props.jitter() * (2 * random.getAsDouble() - 1);
        return Duration.ofMillis(Math.round(d.toMillis() * factor));
    }
}
