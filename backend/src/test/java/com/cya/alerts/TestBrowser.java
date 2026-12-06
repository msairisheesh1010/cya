package com.cya.alerts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;

/** What a browser holds for a push subscription, and decrypts with: for tests. */
final class TestBrowser {

    final KeyPair keys;
    final byte[] auth = new byte[16];
    final String endpoint;

    TestBrowser(String endpoint) throws Exception {
        this.keys = WebPushCrypto.newKeyPair();
        new SecureRandom().nextBytes(auth);
        this.endpoint = endpoint;
    }

    String p256dh() {
        return WebPushCrypto.b64(WebPushCrypto.encodePoint((ECPublicKey) keys.getPublic()));
    }

    String authB64() {
        return WebPushCrypto.b64(auth);
    }

    /** Decrypts a push message body (aes128gcm) addressed to this browser. */
    JsonNode decrypt(byte[] body) throws Exception {
        byte[] salt = Arrays.copyOfRange(body, 0, 16);
        int idlen = body[20];
        byte[] asPublic = Arrays.copyOfRange(body, 21, 21 + idlen);
        byte[] uaPublic = WebPushCrypto.encodePoint((ECPublicKey) keys.getPublic());
        var ka = KeyAgreement.getInstance("ECDH");
        ka.init(keys.getPrivate());
        ka.doPhase(WebPushCrypto.publicKey(asPublic), true);
        byte[] ikm = WebPushCrypto.hkdf(auth, ka.generateSecret(), WebPushCrypto.concat(
                "WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uaPublic, asPublic), 32);
        byte[] cek = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        byte[] nonce = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);
        var c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] plain = c.doFinal(Arrays.copyOfRange(body, 21 + idlen, body.length));
        return new ObjectMapper().readTree(Arrays.copyOf(plain, plain.length - 1));
    }
}
