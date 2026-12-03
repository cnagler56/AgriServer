package com.home.playoffs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

class WebPushTest {

    private static final Base64.Decoder D = Base64.getUrlDecoder();

    private static PrivateKey privateFromRaw(byte[] d) throws Exception {
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        return KeyFactory.getInstance("EC").generatePrivate(
            new ECPrivateKeySpec(new BigInteger(1, d), p.getParameterSpec(ECParameterSpec.class)));
    }

    /** RFC 8291 Appendix A: the same keys and salt must give exactly the published message. */
    @Test
    void matchesRfc8291Example() throws Exception {
        byte[] plaintext = "When I grow up, I want to be a watermelon".getBytes(StandardCharsets.UTF_8);
        KeyPair as = new KeyPair(
            WebPush.publicKeyFromRaw(D.decode("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")),
            privateFromRaw(D.decode("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")));
        byte[] uaPublic = D.decode("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4");
        byte[] auth = D.decode("BTBZMqHH6r4Tts7J_aSIgg");
        byte[] salt = D.decode("DGv6ra1nlYgDCS1FRnbzlw");
        byte[] expected = D.decode("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN");
        assertArrayEquals(expected, WebPush.encrypt(plaintext, uaPublic, auth, as, salt));
    }

    /** A full send to a fake push service: the browser can decrypt it and the VAPID signature checks out. */
    @Test
    void sendIsDecryptableAndSigned() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ua = g.generateKeyPair();
        byte[] uaPublic = WebPush.raw((ECPublicKey) ua.getPublic());
        byte[] auth = new byte[16];
        new java.security.SecureRandom().nextBytes(auth);
        WebPush.Keys vapid = WebPush.generate();

        AtomicReference<byte[]> body = new AtomicReference<>();
        AtomicReference<String> authz = new AtomicReference<>();
        AtomicReference<String> encoding = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/push", ex -> {
            body.set(ex.getRequestBody().readAllBytes());
            authz.set(ex.getRequestHeaders().getFirst("Authorization"));
            encoding.set(ex.getRequestHeaders().getFirst("Content-Encoding"));
            ex.sendResponseHeaders(201, -1);
            ex.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/push/abc";
            String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(uaPublic);
            String a64 = Base64.getUrlEncoder().withoutPadding().encodeToString(auth);
            byte[] msg = "{\"title\":\"Hi\"}".getBytes(StandardCharsets.UTF_8);
            int status = WebPush.send(HttpClient.newHttpClient(), endpoint, b64, a64, msg, vapid, "https://example.test");
            assertEquals(201, status);
            assertEquals("aes128gcm", encoding.get());
            assertArrayEquals(msg, decrypt(body.get(), ua, uaPublic, auth));

            // Authorization: vapid t=<jwt>, k=<our public key>
            String h = authz.get();
            assertTrue(h.startsWith("vapid t="));
            String jwt = h.substring(8, h.indexOf(", k="));
            assertEquals(vapid.publicKey(), h.substring(h.indexOf(", k=") + 4));
            String[] parts = jwt.split("\\.");
            String claims = new String(D.decode(parts[1]), StandardCharsets.UTF_8);
            assertTrue(claims.contains("\"aud\":\"http://127.0.0.1:" + server.getAddress().getPort() + "\""), claims);
            Signature v = Signature.getInstance("SHA256withECDSAinP1363Format");
            v.initVerify(WebPush.publicKeyFromRaw(D.decode(vapid.publicKey())));
            v.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            assertTrue(v.verify(D.decode(parts[2])));
        } finally {
            server.stop(0);
        }
    }

    /** What a browser does on receipt (RFC 8291 section 3), written out separately here. */
    private static byte[] decrypt(byte[] body, KeyPair ua, byte[] uaPublic, byte[] auth) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(body);
        byte[] salt = new byte[16];
        b.get(salt);
        assertEquals(4096, b.getInt());
        byte[] asPublic = new byte[b.get()];
        b.get(asPublic);
        byte[] cipher = new byte[b.remaining()];
        b.get(cipher);

        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(ua.getPrivate());
        ka.doPhase(WebPush.publicKeyFromRaw(asPublic), true);
        byte[] shared = ka.generateSecret();
        byte[] info = ByteBuffer.allocate(14 + 65 + 65).put("WebPush: info\0".getBytes(StandardCharsets.US_ASCII))
            .put(uaPublic).put(asPublic).array();
        byte[] ikm = hkdf(auth, shared, info, 32);
        byte[] cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        byte[] nonce = hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] plain = c.doFinal(cipher);
        assertEquals(2, plain[plain.length - 1]);
        return Arrays.copyOf(plain, plain.length - 1);
    }

    private static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int len) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = m.doFinal(ikm);
        m.init(new SecretKeySpec(prk, "HmacSHA256"));
        m.update(info);
        m.update((byte) 1);
        return Arrays.copyOf(m.doFinal(), len);
    }

    @Test
    void onlyRealPushServicesAreAccepted() {
        assertTrue(PlayoffNotificationController.isPushService("https://fcm.googleapis.com/fcm/send/abc"));
        assertTrue(PlayoffNotificationController.isPushService("https://updates.push.services.mozilla.com/wpush/v2/x"));
        assertTrue(PlayoffNotificationController.isPushService("https://wns2-bn3p.notify.windows.com/w/?token=x"));
        assertTrue(PlayoffNotificationController.isPushService("https://web.push.apple.com/abc"));
        assertFalse(PlayoffNotificationController.isPushService("http://fcm.googleapis.com/fcm/send/abc"));
        assertFalse(PlayoffNotificationController.isPushService("https://evil.example/fcm.googleapis.com"));
        assertFalse(PlayoffNotificationController.isPushService("https://fcm.googleapis.com.evil.example/x"));
        assertFalse(PlayoffNotificationController.isPushService("https://localhost/x"));
        assertFalse(PlayoffNotificationController.isPushService("https://fcm.googleapis.com:8443/x"));
    }
}
