package com.cya.alerts;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * VAPID (RFC 8292): identifies this server to push services. Each request carries a short-lived JWT, signed with our
 * private key (ES256), naming the push service's origin and a contact ({@code mailto:} or {@code https:}); the browser
 * subscribed with our public key, so the push service accepts only messages signed by us.
 */
public final class Vapid {

    /** Push services accept at most 24 h; a token is reused for 12 h. */
    private static final Duration LIFETIME = Duration.ofHours(12);

    private final String publicKey;
    private final ECPrivateKey privateKey;
    private final String subject;
    private final Clock clock;
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();

    private record Token(String jwt, Instant expires) {}

    /**
     * @param publicKey  base64url uncompressed P-256 point (what the browser subscribes with)
     * @param privateKey base64url 32-byte private scalar
     * @param subject    mailto: or https: contact for the push service operators
     */
    public Vapid(String publicKey, String privateKey, String subject, Clock clock) {
        if (subject == null || !(subject.startsWith("mailto:") || subject.startsWith("https://"))) {
            throw new IllegalArgumentException("VAPID subject must start with mailto: or https://");
        }
        try {
            byte[] pub = WebPushCrypto.b64(publicKey);
            WebPushCrypto.publicKey(pub); // valid point
            this.privateKey = WebPushCrypto.privateKey(WebPushCrypto.b64(privateKey));
            this.publicKey = WebPushCrypto.b64(pub);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid VAPID keys: " + e.getMessage(), e);
        }
        this.subject = subject;
        this.clock = clock;
    }

    public String publicKey() {
        return publicKey;
    }

    /** The Authorization header value for a request to this push endpoint. */
    public String authorization(URI endpoint) {
        String audience = endpoint.getScheme() + "://" + endpoint.getRawAuthority();
        Instant now = clock.instant();
        Token t = tokens.compute(audience, (k, old) ->
                old != null && old.expires().isAfter(now.plus(Duration.ofHours(1))) ? old : sign(k, now));
        return "vapid t=" + t.jwt() + ", k=" + publicKey;
    }

    private Token sign(String audience, Instant now) {
        Instant exp = now.plus(LIFETIME);
        String header = enc("{\"typ\":\"JWT\",\"alg\":\"ES256\"}");
        String claims = enc("{\"aud\":\"" + json(audience) + "\",\"exp\":" + exp.getEpochSecond() + ",\"sub\":\""
                + json(subject) + "\"}");
        String signingInput = header + "." + claims;
        try {
            // JWS wants the raw 64-byte r || s signature, not DER
            var sig = Signature.getInstance("SHA256withECDSAinP1363Format");
            sig.initSign(privateKey);
            sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return new Token(signingInput + "." + WebPushCrypto.b64(sig.sign()), exp);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("VAPID signing failed", e);
        }
    }

    private static String enc(String s) {
        return WebPushCrypto.b64(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String json(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** A new key pair as base64url strings: [public, private]. */
    public static String[] generateKeys() throws GeneralSecurityException {
        var kp = WebPushCrypto.newKeyPair();
        return new String[]{
                WebPushCrypto.b64(WebPushCrypto.encodePoint((java.security.interfaces.ECPublicKey) kp.getPublic())),
                WebPushCrypto.b64(WebPushCrypto.encodePrivate((ECPrivateKey) kp.getPrivate()))};
    }
}
