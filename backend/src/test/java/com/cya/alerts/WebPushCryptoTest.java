package com.cya.alerts;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

import static com.cya.alerts.WebPushCrypto.b64;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebPushCryptoTest {

    /** RFC 8291, Appendix A: the worked example, byte for byte. */
    @Test
    void matchesTheRfc8291Example() throws Exception {
        byte[] plaintext = "When I grow up, I want to be a watermelon".getBytes(StandardCharsets.US_ASCII);
        var asPrivate = WebPushCrypto.privateKey(b64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"));
        var asPublic = WebPushCrypto.publicKey(
                b64("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"));
        byte[] uaPublic = b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4");
        byte[] salt = b64("DGv6ra1nlYgDCS1FRnbzlw");
        byte[] auth = b64("BTBZMqHH6r4Tts7J_aSIgg");

        byte[] body = WebPushCrypto.encrypt(plaintext, uaPublic, auth, new KeyPair(asPublic, asPrivate), salt);

        assertThat(b64(body)).isEqualTo("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vC"
                + "YLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN");
    }

    /** What a browser does on receipt: decrypt with its private key. A fresh key and salt each time. */
    @Test
    void theSubscribersPrivateKeyDecryptsIt() throws Exception {
        var ua = WebPushCrypto.newKeyPair();
        byte[] uaPublic = WebPushCrypto.encodePoint((java.security.interfaces.ECPublicKey) ua.getPublic());
        byte[] auth = new byte[16];
        new java.security.SecureRandom().nextBytes(auth);
        byte[] msg = "{\"title\":\"Senior Backend Engineer\"}".getBytes(StandardCharsets.UTF_8);

        byte[] body = WebPushCrypto.encrypt(msg, uaPublic, auth);
        byte[] again = WebPushCrypto.encrypt(msg, uaPublic, auth);
        assertThat(body).isNotEqualTo(again); // new key pair and salt per message

        // receiver side, written out independently of the sender's helpers
        byte[] salt = Arrays.copyOfRange(body, 0, 16);
        int idlen = body[20];
        byte[] asPublic = Arrays.copyOfRange(body, 21, 21 + idlen);
        var ka = KeyAgreement.getInstance("ECDH");
        ka.init(ua.getPrivate());
        ka.doPhase(WebPushCrypto.publicKey(asPublic), true);
        byte[] ikm = WebPushCrypto.hkdf(auth, ka.generateSecret(), WebPushCrypto.concat(
                "WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uaPublic, asPublic), 32);
        byte[] cek = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        byte[] nonce = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);
        var c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] plain = c.doFinal(Arrays.copyOfRange(body, 21 + idlen, body.length));

        assertThat(plain[plain.length - 1]).isEqualTo((byte) 2); // last-record delimiter
        assertThat(Arrays.copyOf(plain, plain.length - 1)).isEqualTo(msg);
    }

    @Test
    void rejectsPayloadsThatDoNotFitOneRecord() {
        assertThatThrownBy(() -> WebPushCrypto.encrypt(new byte[WebPushCrypto.MAX_PAYLOAD + 1], new byte[65], new byte[16]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void vapidTokenIsAnEs256JwtForThePushServiceOrigin() throws Exception {
        String[] keys = Vapid.generateKeys();
        var clock = Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC);
        var vapid = new Vapid(keys[0], keys[1], "mailto:alerts@example.com", clock);

        String header = vapid.authorization(URI.create("https://fcm.googleapis.com/fcm/send/abc:def"));
        assertThat(header).startsWith("vapid t=").endsWith(", k=" + keys[0]);
        String jwt = header.substring("vapid t=".length(), header.indexOf(", k="));
        String[] parts = jwt.split("\\.");
        assertThat(new String(b64(parts[0]), StandardCharsets.UTF_8)).isEqualTo("{\"typ\":\"JWT\",\"alg\":\"ES256\"}");
        assertThat(new String(b64(parts[1]), StandardCharsets.UTF_8)).isEqualTo(
                "{\"aud\":\"https://fcm.googleapis.com\",\"exp\":" + (clock.instant().getEpochSecond() + 12 * 3600)
                        + ",\"sub\":\"mailto:alerts@example.com\"}");

        var verify = Signature.getInstance("SHA256withECDSAinP1363Format");
        verify.initVerify(WebPushCrypto.publicKey(b64(keys[0])));
        verify.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(b64(parts[2])).hasSize(64);
        assertThat(verify.verify(b64(parts[2]))).isTrue();

        // reused for the same origin, a new one for another
        assertThat(vapid.authorization(URI.create("https://fcm.googleapis.com/fcm/send/other"))).isEqualTo(header);
        assertThat(vapid.authorization(URI.create("https://updates.push.services.mozilla.com/wpush/v2/x")))
                .isNotEqualTo(header);
    }

    @Test
    void vapidNeedsAContactSubject() throws Exception {
        String[] keys = Vapid.generateKeys();
        assertThatThrownBy(() -> new Vapid(keys[0], keys[1], "alerts@example.com", Clock.systemUTC()))
                .hasMessageContaining("mailto:");
    }
}
