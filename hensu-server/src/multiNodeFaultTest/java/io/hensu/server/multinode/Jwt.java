package io.hensu.server.multinode;

import io.hensu.mcp.relay.RelayProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;

/// Mints RS256 bearer tokens the servers accept, with nothing but the JDK.
///
/// The servers verify signature, issuer and expiry, read the tenant from the `tenant_id`
/// claim, the role from `groups` and a relay's name from `hensu_relay` – the same binding a
/// production deployment relies on, so the test exercises tenant and relay isolation
/// instead of switching authentication off.
final class Jwt {

    static final String ISSUER = "https://hensu.io";

    /// Name of the public key file {@link #writePublicKey} writes, as the servers look it up.
    static final String PUBLIC_KEY_FILE = "public.pem";

    private final KeyPair keys;

    Jwt() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            this.keys = generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot generate the fault-test signing key", e);
        }
    }

    /// Writes the public key where the server containers read it.
    ///
    /// @param dir directory mounted into every server container, not null
    void writePublicKey(Path dir) throws Exception {
        Files.createDirectories(dir);
        String pem =
                "-----BEGIN PUBLIC KEY-----\n"
                        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                                .encodeToString(keys.getPublic().getEncoded())
                        + "\n-----END PUBLIC KEY-----\n";
        Files.writeString(dir.resolve(PUBLIC_KEY_FILE), pem);
    }

    /// Returns an API token for `tenant` valid for six hours.
    String token(String tenant) {
        return sign(tenant);
    }

    /// Returns a relay token for `tenant` valid for six hours.
    ///
    /// @param relay the relay's name, or null for a token without the claim – the default
    ///     relay
    String relayToken(String tenant, String relay) {
        return sign(tenant, "hensu-relay", relay, "fault-test-" + tenant);
    }

    /// Returns a relay token for one relay process, valid for six hours.
    ///
    /// Replicas of one relay share its name and tenant; the subject tells their requests
    /// apart, so the test's load balancer knows which process acknowledged a call – of
    /// any relay image, without relying on what the relay reports about itself.
    ///
    /// @param relay the relay's name, or null for the default relay
    /// @param subject the process's identity, not null
    String relayToken(String tenant, String relay, String subject) {
        return sign(tenant, "hensu-relay", relay, subject);
    }

    private String sign(String tenant) {
        return sign(tenant, "hensu-api", null, "fault-test-" + tenant);
    }

    private String sign(String tenant, String group, String relay, String subject) {
        long now = Instant.now().getEpochSecond();
        String header = encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String payload =
                encode(
                        "{\"iss\":\""
                                + ISSUER
                                + "\",\"sub\":\""
                                + subject
                                + "\",\"upn\":\""
                                + subject
                                + "\",\"tenant_id\":\""
                                + tenant
                                + "\",\"groups\":[\""
                                + group
                                + "\"]"
                                + (relay == null
                                        ? ""
                                        : ",\""
                                                + RelayProtocol.RELAY_CLAIM
                                                + "\":\""
                                                + relay
                                                + "\"")
                                + ",\"iat\":"
                                + (now - 300)
                                + ",\"exp\":"
                                + (now + 6 * 3600)
                                + "}");
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(keys.getPrivate());
            signature.update((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
            return header
                    + "."
                    + payload
                    + "."
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot sign a fault-test token", e);
        }
    }

    private static String encode(String json) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
