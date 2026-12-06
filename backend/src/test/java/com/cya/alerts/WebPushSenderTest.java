package com.cya.alerts;

import com.cya.alerts.PushSubscriptions.Subscription;
import com.cya.config.PollingProperties;
import com.cya.polling.HostRateLimiter;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WebPushSenderTest {

    /** The subscription store, in memory. */
    static final class Subs extends PushSubscriptions {
        final List<String> events = new ArrayList<>();

        Subs() {
            super(null);
        }

        @Override
        public void expired(long id) {
            events.add("expired " + id);
        }

        @Override
        public void succeeded(long id) {
            events.add("ok " + id);
        }

        @Override
        public void failed(long id, String error) {
            events.add("failed " + id + " " + error);
        }
    }

    record Call(URI uri, Map<String, String> headers, byte[] body) {}

    final List<Call> calls = new ArrayList<>();
    int status = 201;
    final Subs subs = new Subs();
    final AlertsProperties props = new AlertsProperties("http://localhost:5173", 5, null, null, Duration.ofHours(24),
            null, null);
    final HostRateLimiter limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofHours(2), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(100, 100, Map.of(), Map.of())));
    final WebPushSender sender;
    final TestBrowser browser;

    WebPushSenderTest() throws Exception {
        String[] keys = Vapid.generateKeys();
        sender = new WebPushSender(new Vapid(keys[0], keys[1], "mailto:a@example.com", Clock.systemUTC()),
                (uri, headers, body) -> {
                    calls.add(new Call(uri, headers, body));
                    return new PushTransport.Response(status, status == 410 ? "subscription gone" : "");
                }, subs, limiter, props);
        browser = new TestBrowser("https://fcm.googleapis.com/fcm/send/abc:def");
    }

    Subscription sub(String endpoint) {
        return new Subscription(9, 1, endpoint, browser.p256dh(), browser.authB64());
    }

    @Test
    void sendsAnEncryptedVapidSignedMessageTheBrowserCanRead() throws Exception {
        var out = sender.send(sub(browser.endpoint), "{\"title\":\"Senior Backend Engineer\"}", "job-42");

        assertThat(out).isEqualTo(WebPushSender.Outcome.SENT);
        assertThat(subs.events).containsExactly("ok 9");
        var c = calls.getFirst();
        assertThat(c.uri()).hasToString(browser.endpoint);
        assertThat(c.headers()).containsEntry("TTL", "86400").containsEntry("Content-Encoding", "aes128gcm")
                .containsEntry("Topic", "job-42");
        assertThat(c.headers().get("Authorization")).startsWith("vapid t=");
        assertThat(browser.decrypt(c.body()).path("title").asText()).isEqualTo("Senior Backend Engineer");
    }

    @Test
    void goneSubscriptionsAreRemoved() {
        for (int s : List.of(404, 410)) {
            status = s;
            subs.events.clear();
            assertThat(sender.send(sub(browser.endpoint), "{}", null)).isEqualTo(WebPushSender.Outcome.EXPIRED);
            assertThat(subs.events).containsExactly("expired 9");
        }
    }

    @Test
    void otherErrorsKeepTheSubscription() {
        status = 503;
        assertThat(sender.send(sub(browser.endpoint), "{}", null)).isEqualTo(WebPushSender.Outcome.FAILED);
        assertThat(subs.events).singleElement().asString().startsWith("failed 9 HTTP 503");
    }

    @Test
    void neverPostsToAHostThatIsNotAPushService() {
        for (String endpoint : List.of("https://evil.example.com/steal", "http://fcm.googleapis.com/fcm/send/x",
                "https://169.254.169.254/latest")) {
            assertThat(sender.send(sub(endpoint), "{}", null)).isEqualTo(WebPushSender.Outcome.FAILED);
        }
        assertThat(calls).isEmpty();
        // the known services, including Apple's per-region hosts
        assertThat(props.allowedPushHost("updates.push.services.mozilla.com")).isTrue();
        assertThat(props.allowedPushHost("web.push.apple.com")).isTrue();
        assertThat(props.allowedPushHost("fcm.googleapis.com.evil.com")).isFalse();
    }
}
