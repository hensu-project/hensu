package io.hensu.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.hensu.mcp.relay.RelayProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RelayTokenTest {

    @TempDir Path dir;

    @Test
    void shouldReadTheRelayNameAndExpiryFromTheClaims() {
        Instant expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);

        RelayToken token = RelayToken.of(jwt("onprem", expiry));

        assertThat(token.relay()).isEqualTo("onprem");
        assertThat(token.expiresAt()).contains(expiry);
        assertThat(token.unusable(Instant.now())).isEmpty();
    }

    @Test
    void shouldBeTheDefaultRelayWithoutAClaim() {
        assertThat(RelayToken.of(jwt(null, Instant.now().plusSeconds(60))).relay())
                .isEqualTo(RelayProtocol.DEFAULT_RELAY);
        assertThat(RelayToken.none().relay()).isEqualTo(RelayProtocol.DEFAULT_RELAY);
    }

    @Test
    void shouldReportAnExpiredTokenUnusable() {
        RelayToken token = RelayToken.of(jwt("onprem", Instant.now().minusSeconds(5)));

        assertThat(token.unusable(Instant.now()))
                .hasValueSatisfying(r -> assertThat(r).contains("expired"));
    }

    @Test
    void shouldUseAReplacedTokenFileWithoutARestart() throws Exception {
        Path file = dir.resolve("relay-token");
        String expired = jwt("onprem", Instant.now().minusSeconds(5));
        Files.writeString(file, expired + "\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(60)));
        RelayToken token = RelayToken.file(file);
        assertThat(token.current()).contains(expired);
        assertThat(token.unusable(Instant.now())).isPresent();

        String fresh = jwt("onprem", Instant.now().plusSeconds(3600));
        Files.writeString(file, fresh);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now()));

        assertThat(token.current()).contains(fresh);
        assertThat(token.unusable(Instant.now())).isEmpty();
    }

    @Test
    void shouldReportAMissingTokenFileUntilItAppears() throws Exception {
        Path file = dir.resolve("relay-token");
        RelayToken token = RelayToken.file(file);

        assertThat(token.current()).isEmpty();
        assertThat(token.unusable(Instant.now()))
                .hasValueSatisfying(r -> assertThat(r).contains("no relay token"));

        Files.writeString(file, jwt("late", Instant.now().plusSeconds(60)));

        assertThat(token.relay()).isEqualTo("late");
        assertThat(token.unusable(Instant.now())).isEmpty();
    }

    @Test
    void shouldYieldNoTokenFromAFileAHeaderCannotCarryAndSayWhy() throws Exception {
        // Sent as it was, a second line in the file made every request throw before it
        // left, and stopped the relay's loops for good.
        Path file = dir.resolve("relay-token");
        String good = jwt("onprem", Instant.now().plusSeconds(3600));
        Files.writeString(file, good + "\n" + good + "\n");
        RelayToken token = RelayToken.file(file);

        assertThat(token.current()).isEmpty();
        assertThat(token.unusable(Instant.now()))
                .hasValueSatisfying(r -> assertThat(r).contains("one line"));

        Files.writeString(file, good);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(5)));

        assertThat(token.current()).contains(good);
    }

    @Test
    void shouldRefuseAGivenTokenAHeaderCannotCarry() {
        assertThatThrownBy(() -> RelayToken.of("abc def"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("one line")
                .hasMessageNotContaining("abc");
    }

    @Test
    void shouldReadTheFileAgainAfterARefusalEvenIfItsTimestampDidNotMove() throws Exception {
        Path file = dir.resolve("relay-token");
        FileTime stamp = FileTime.from(Instant.now().minusSeconds(60));
        String old = jwt("onprem", Instant.now().plusSeconds(60));
        Files.writeString(file, old);
        Files.setLastModifiedTime(file, stamp);
        RelayToken token = RelayToken.file(file);

        String fresh = jwt("onprem", Instant.now().plusSeconds(3600));
        Files.writeString(file, fresh);
        Files.setLastModifiedTime(file, stamp);
        assertThat(token.current()).contains(old);

        token.rejected();

        assertThat(token.current()).contains(fresh);
    }

    @Test
    void shouldNeverShowTheTokenInItsDescription() {
        String value = jwt("onprem", Instant.now().plusSeconds(60));

        assertThat(RelayToken.of(value).toString()).doesNotContain(value).contains("redacted");
    }

    /// An unsigned token: the relay never verifies, the server does.
    static String jwt(String relay, Instant expiry) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String claims =
                "{\"tenant_id\":\"t1\""
                        + (relay == null ? "" : ",\"hensu_relay\":\"" + relay + "\"")
                        + ",\"exp\":"
                        + expiry.getEpochSecond()
                        + "}";
        return encoder.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8))
                + "."
                + encoder.encodeToString(claims.getBytes(StandardCharsets.UTF_8))
                + ".c2lnbmF0dXJl";
    }
}
