package com.cya.adapters;

import com.cya.adapters.HttpFetcher.HttpResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HttpResponsesTest {

    @Test
    void okIsParsed() {
        assertThat(HttpResponses.nonSuccess(new HttpResult(200, "{}", Map.of()))).isEmpty();
    }

    @Test
    void notModified() {
        assertThat(HttpResponses.nonSuccess(new HttpResult(304, "", Map.of())))
                .containsInstanceOf(FetchResult.NotModified.class);
    }

    @Test
    void rateLimitedIsRetryableAndHonorsRetryAfterSeconds() {
        var r = (FetchResult.Failure) HttpResponses.nonSuccess(
                new HttpResult(429, "", Map.of("retry-after", "120"))).orElseThrow();
        assertThat(r.retryable()).isTrue();
        assertThat(r.httpStatus()).isEqualTo(429);
        assertThat(r.retryAfter()).isEqualTo(Duration.ofSeconds(120));
    }

    @Test
    void serverErrorIsRetryable() {
        var r = (FetchResult.Failure) HttpResponses.nonSuccess(new HttpResult(503, "", Map.of())).orElseThrow();
        assertThat(r.retryable()).isTrue();
        assertThat(r.retryAfter()).isNull();
    }

    @Test
    void missingBoardIsPermanent() {
        var r = (FetchResult.Failure) HttpResponses.nonSuccess(new HttpResult(404, "", Map.of())).orElseThrow();
        assertThat(r.retryable()).isFalse();
    }

    @Test
    void retryAfterHttpDateInThePastIsZero() {
        var res = new HttpResult(503, "", Map.of("retry-after", "Wed, 21 Oct 2015 07:28:00 GMT"));
        assertThat(res.retryAfter()).contains(Duration.ZERO);
    }
}
