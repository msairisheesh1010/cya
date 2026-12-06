package com.cya.api;

import com.cya.alerts.AlertChannel;
import com.cya.alerts.CurrentUser;
import com.cya.alerts.PushSubscriptions;
import com.cya.alerts.WebPushChannel;
import com.cya.alerts.WebPushCrypto;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/**
 * Browser push: the key browsers subscribe with, subscribe / unsubscribe this browser, and a test notification.
 * A subscription is what {@code PushManager.subscribe()} returns in the browser ({@code subscription.toJSON()}).
 */
@RestController
@RequestMapping("/api/push")
public class PushController {

    public record Keys(String p256dh, String auth) {}

    public record SubscribeRequest(String endpoint, Keys keys) {}

    public record UnsubscribeRequest(String endpoint) {}

    /** @param enabled false when VAPID keys are missing; {@code reason} then says what to do */
    public record Config(boolean enabled, String publicKey, String reason, int subscriptions) {}

    private final WebPushChannel push;
    private final PushSubscriptions subscriptions;
    private final CurrentUser user;

    public PushController(WebPushChannel push, PushSubscriptions subscriptions, CurrentUser user) {
        this.push = push;
        this.subscriptions = subscriptions;
        this.user = user;
    }

    @GetMapping("/vapid-public-key")
    public Config config() {
        return new Config(push.enabled(), push.publicKey(), push.disabledReason(), subscriptions.count(user.id()));
    }

    @PostMapping("/subscribe")
    public Config subscribe(@RequestBody SubscribeRequest r,
                            @RequestHeader(value = "User-Agent", required = false) String userAgent) {
        requireEnabled();
        if (r == null || r.endpoint() == null || r.keys() == null) throw ApiException.badRequest("endpoint and keys are required");
        URI endpoint;
        try {
            endpoint = URI.create(r.endpoint().trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("endpoint is not a URL");
        }
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null) {
            throw ApiException.badRequest("endpoint must be an https URL");
        }
        try {
            byte[] p256dh = WebPushCrypto.b64(r.keys().p256dh());
            WebPushCrypto.publicKey(p256dh);
            if (WebPushCrypto.b64(r.keys().auth()).length != 16) throw new IllegalArgumentException("auth");
        } catch (Exception e) {
            throw ApiException.badRequest("keys.p256dh must be a P-256 public key and keys.auth 16 bytes (base64url)");
        }
        subscriptions.upsert(user.id(), endpoint.toString(), r.keys().p256dh(), r.keys().auth(),
                userAgent == null ? null : userAgent.substring(0, Math.min(300, userAgent.length())));
        return config();
    }

    @PostMapping("/unsubscribe")
    public Config unsubscribe(@RequestBody UnsubscribeRequest r) {
        if (r == null || r.endpoint() == null) throw ApiException.badRequest("endpoint is required");
        subscriptions.delete(user.id(), r.endpoint().trim());
        return config();
    }

    /** Sends a test notification to every browser of this user: sent, failed, removed (expired). */
    @PostMapping("/test")
    public AlertChannel.Result test() {
        requireEnabled();
        if (subscriptions.count(user.id()) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "No browser has notifications enabled yet");
        }
        return push.sendTest(user.id());
    }

    private void requireEnabled() {
        if (!push.enabled()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, push.disabledReason());
    }
}
