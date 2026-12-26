package io.hensu.relay.e2e;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;

/// Mints RS256 tokens the server under test verifies, with nothing but the JDK, so the run
/// crosses the same authentication a deployment does: an API token for `/api/*` and a
/// relay token whose `hensu_relay` claim names the relay.
final class Tokens {

    private final KeyPair keys;

    Tokens() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        this.keys = generator.generateKeyPair();
    }

    /// Writes the public key the server verifies with, as PEM.
    Path writePublicKey(Path dir) throws Exception {
        Path file = dir.resolve("public.pem");
        Files.writeString(
                file,
                "-----BEGIN PUBLIC KEY-----\n"
                        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                                .encodeToString(keys.getPublic().getEncoded())
                        + "\n-----END PUBLIC KEY-----\n");
        return file;
    }

    String api() throws Exception {
        return sign("hensu-api", null);
    }

    String relay() throws Exception {
        return sign("hensu-relay", "e2e");
    }

    private String sign(String group, String relay) throws Exception {
        long now = Instant.now().getEpochSecond();
        String claims =
                "{\"iss\":\"https://hensu.io\",\"sub\":\"relay-e2e\",\"upn\":\"relay-e2e\","
                        + "\"tenant_id\":\""
                        + "t-e2e"
                        + "\",\"groups\":[\""
                        + group
                        + "\"]"
                        + (relay == null ? "" : ",\"hensu_relay\":\"" + relay + "\"")
                        + ",\"iat\":"
                        + (now - 60)
                        + ",\"exp\":"
                        + (now + 3600)
                        + "}";
        String unsigned = encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "." + encode(claims);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keys.getPrivate());
        signature.update(unsigned.getBytes(StandardCharsets.US_ASCII));
        return unsigned
                + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
    }

    private static String encode(String json) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
