package com.cya.alerts;

import com.cya.alerts.PushSubscriptions.Subscription;
import com.cya.polling.HostRateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Encrypts a payload for one subscription and posts it to the subscription's push service (Google's FCM for Chrome
 * and Brave, Mozilla's autopush for Firefox, ...), signed with VAPID. The push service then delivers it to the browser,
 * whose service worker shows the notification.
 */
public class WebPushSender {

    private static final Logger log = LoggerFactory.getLogger(WebPushSender.class);

    public enum Outcome { SENT, EXPIRED, FAILED }

    private final Vapid vapid;
    private final PushTransport transport;
    private final PushSubscriptions subscriptions;
    private final HostRateLimiter rateLimiter;
    private final AlertsProperties props;

    public WebPushSender(Vapid vapid, PushTransport transport, PushSubscriptions subscriptions,
                         HostRateLimiter rateLimiter, AlertsProperties props) {
        this.vapid = vapid;
        this.transport = transport;
        this.subscriptions = subscriptions;
        this.rateLimiter = rateLimiter;
        this.props = props;
    }

    /**
     * @param topic replaces an undelivered message with the same topic at the push service (at most 32 URL-safe chars)
     */
    public Outcome send(Subscription s, String payloadJson, String topic) {
        URI endpoint;
        try {
            endpoint = URI.create(s.endpoint());
        } catch (IllegalArgumentException e) {
            subscriptions.expired(s.id());
            return Outcome.EXPIRED;
        }
        if (!"https".equals(endpoint.getScheme()) || !props.allowedPushHost(endpoint.getHost())) {
            // never POST to an arbitrary URL a client handed us
            subscriptions.failed(s.id(), "push host not allowed: " + endpoint.getHost());
            log.warn("push skipped subscription={} host={} (not in cya.alerts.push-hosts)", s.id(), endpoint.getHost());
            return Outcome.FAILED;
        }
        try {
            byte[] body = WebPushCrypto.encrypt(payloadJson.getBytes(StandardCharsets.UTF_8),
                    WebPushCrypto.b64(s.p256dh()), WebPushCrypto.b64(s.auth()));
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("TTL", String.valueOf(props.ttl().toSeconds()));
            headers.put("Content-Encoding", "aes128gcm");
            headers.put("Content-Type", "application/octet-stream");
            headers.put("Urgency", "normal");
            headers.put("Authorization", vapid.authorization(endpoint));
            if (topic != null) headers.put("Topic", topic);
            rateLimiter.acquire(endpoint.getHost());
            var res = transport.post(endpoint, headers, body);
            if (res.status() >= 200 && res.status() < 300) {
                subscriptions.succeeded(s.id());
                return Outcome.SENT;
            }
            if (res.status() == 404 || res.status() == 410) {
                // the browser unsubscribed, or the subscription expired: it will never work again
                subscriptions.expired(s.id());
                log.info("push subscription expired, removed subscription={} host={} status={}", s.id(),
                        endpoint.getHost(), res.status());
                return Outcome.EXPIRED;
            }
            String error = "HTTP " + res.status() + (res.body() == null || res.body().isBlank() ? ""
                    : ": " + res.body().strip().substring(0, Math.min(200, res.body().strip().length())));
            subscriptions.failed(s.id(), error);
            log.warn("push failed subscription={} host={} error=\"{}\"", s.id(), endpoint.getHost(), error);
            return Outcome.FAILED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.FAILED;
        } catch (Exception e) {
            subscriptions.failed(s.id(), e.toString());
            log.warn("push failed subscription={} host={} error=\"{}\"", s.id(), endpoint.getHost(), e.toString());
            return Outcome.FAILED;
        }
    }
}
