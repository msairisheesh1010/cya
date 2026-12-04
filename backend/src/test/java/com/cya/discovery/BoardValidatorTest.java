package com.cya.discovery;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.AdapterTestSupport.FakeHttp;
import com.cya.adapters.ashby.AshbyAdapter;
import com.cya.adapters.greenhouse.GreenhouseAdapter;
import com.cya.adapters.lever.LeverAdapter;
import com.cya.config.PollingProperties;
import com.cya.pipeline.LocationParser;
import com.cya.pipeline.Normalizer;
import com.cya.polling.HostRateLimiter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.SourceType.ASHBY;
import static com.cya.adapters.SourceType.GREENHOUSE;
import static com.cya.adapters.SourceType.LEVER;
import static org.assertj.core.api.Assertions.assertThat;

class BoardValidatorTest {

    private final HostRateLimiter limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofMinutes(10), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(1000, 1000, Map.of(), Map.of())));
    private final AdapterRegistry adapters = new AdapterRegistry(List.of(
            new GreenhouseAdapter(JSON), new LeverAdapter(JSON), new AshbyAdapter(JSON)));

    private BoardValidator validator(FakeHttp http) {
        return new BoardValidator(adapters, http, limiter, new Normalizer(new LocationParser()), JSON);
    }

    @Test
    void greenhouseBoardIsValidatedLightWithUsCountAndCompanyName() {
        var http = new FakeHttp(200, fixture("greenhouse/stripe_jobs.json"), Map.of());
        var r = validator(http).validate(GREENHOUSE, "stripe");

        assertThat(r.status()).isEqualTo(BoardValidator.Status.VALID);
        assertThat(r.jobCount()).isEqualTo(5);
        // South San Francisco, N/A (offices: US), US / Canada, Seattle...: 4 US; Dublin is not.
        assertThat(r.usJobCount()).isEqualTo(4);
        assertThat(r.companyName()).isEqualTo("Stripe");
        // Light mode: no description bodies requested.
        assertThat(http.requests.getFirst().uri().toString())
                .isEqualTo("https://boards-api.greenhouse.io/v1/boards/stripe/jobs");
        assertThat(http.requests.getFirst().headers()).isEmpty();
    }

    @Test
    void leverNameFallsBackToToken() {
        var r = validator(new FakeHttp(200, fixture("lever/palantir_postings.json"), Map.of()))
                .validate(LEVER, "lemon.markets");
        assertThat(r.status()).isEqualTo(BoardValidator.Status.VALID);
        assertThat(r.usJobCount()).isEqualTo(2);
        assertThat(r.companyName()).isEqualTo("Lemon Markets");
    }

    @Test
    void emptyBoard() {
        var r = validator(new FakeHttp(200, "{\"apiVersion\":\"1\",\"jobs\":[]}", Map.of())).validate(ASHBY, "quiet");
        assertThat(r.status()).isEqualTo(BoardValidator.Status.EMPTY);
    }

    @Test
    void missingBoard() {
        var r = validator(new FakeHttp(404, "", Map.of())).validate(LEVER, "gone");
        assertThat(r.status()).isEqualTo(BoardValidator.Status.NOT_FOUND);
    }

    @Test
    void rateLimitedIsRetryableError() {
        var r = validator(new FakeHttp(429, "", Map.of())).validate(ASHBY, "busy");
        assertThat(r.status()).isEqualTo(BoardValidator.Status.ERROR);
        assertThat(r.error()).contains("429");
    }

    @Test
    void garbageBodyIsError() {
        var r = validator(new FakeHttp(200, "<html>maintenance</html>", Map.of())).validate(GREENHOUSE, "x");
        assertThat(r.status()).isEqualTo(BoardValidator.Status.ERROR);
    }

    @Test
    void humanize() {
        assertThat(BoardConfigs.humanize("lemon.markets")).isEqualTo("Lemon Markets");
        assertThat(BoardConfigs.humanize("acme_co-inc")).isEqualTo("Acme Co Inc");
        assertThat(BoardConfigs.sourceKey(GREENHOUSE, "stripe")).isEqualTo("greenhouse:stripe");
        assertThat(BoardConfigs.configJson(ASHBY, "ramp")).isEqualTo("{\"boardName\":\"ramp\"}");
    }
}
