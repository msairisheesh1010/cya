package com.cya.alerts;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * {@code cya.alerts.*}: saved-search alerts. See application.yml.
 *
 * @param appUrl         where a notification click goes: {@code <appUrl>/?job=<id>} (the deployed URL later)
 * @param groupThreshold matches sent one by one per user per window; more are held and sent as one grouped notification
 * @param groupWindow    the window (1 minute)
 * @param batchDelay     new jobs are collected this long, then matched against all alert searches at once
 * @param ttl            how long a push service keeps an undelivered message (the browser was offline)
 * @param pushHosts      push service hosts we send to (a host suffix, ".push.apple.com"): the endpoint comes from the
 *                       browser, so we only POST to known push services
 */
@ConfigurationProperties(prefix = "cya.alerts")
public record AlertsProperties(String appUrl, int groupThreshold, Duration groupWindow, Duration batchDelay,
                               Duration ttl, List<String> pushHosts, VapidKeys vapid) {

    /** From .env: VAPID_PUBLIC_KEY, VAPID_PRIVATE_KEY, VAPID_SUBJECT ({@code ./cya vapid-keys} makes them). */
    public record VapidKeys(String publicKey, String privateKey, String subject) {
        public boolean configured() {
            return notBlank(publicKey) && notBlank(privateKey) && notBlank(subject);
        }
    }

    public AlertsProperties {
        if (appUrl == null || appUrl.isBlank()) appUrl = "http://localhost:5173";
        appUrl = appUrl.replaceAll("/+$", "");
        if (groupThreshold <= 0) groupThreshold = 5;
        if (groupWindow == null) groupWindow = Duration.ofMinutes(1);
        if (batchDelay == null) batchDelay = Duration.ofSeconds(2);
        if (ttl == null) ttl = Duration.ofHours(24);
        if (pushHosts == null || pushHosts.isEmpty()) {
            pushHosts = List.of("fcm.googleapis.com", "updates.push.services.mozilla.com", ".push.apple.com",
                    ".notify.windows.com");
        }
        if (vapid == null) vapid = new VapidKeys(null, null, null);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** Whether we may POST to this push endpoint's host. */
    public boolean allowedPushHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        for (String allowed : pushHosts) {
            String a = allowed.toLowerCase(java.util.Locale.ROOT);
            if (a.startsWith(".") ? h.endsWith(a) : h.equals(a)) return true;
        }
        return false;
    }
}
