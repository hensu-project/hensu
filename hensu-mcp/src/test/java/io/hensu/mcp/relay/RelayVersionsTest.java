package io.hensu.mcp.relay;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.mcp.relay.RelayVersions.Release;
import org.junit.jupiter.api.Test;

class RelayVersionsTest {

    private static final Release SERVER = new Release(1, 4);

    @Test
    void servesItsOwnMinorAndTheOneBeforeButNotTwoBefore() {
        assertThat(RelayVersions.serves(SERVER, "1.4.0")).isTrue();
        assertThat(RelayVersions.serves(SERVER, "1.3.9")).isTrue();
        assertThat(RelayVersions.serves(SERVER, "1.2.7")).isFalse();
    }

    @Test
    void aNewerMinorOfTheSameMajorIsServedAndAnotherMajorIsNot() {
        assertThat(RelayVersions.serves(SERVER, "1.5.0")).isTrue();
        assertThat(RelayVersions.serves(SERVER, "2.4.0")).isFalse();
        assertThat(RelayVersions.serves(SERVER, "0.4.0")).isFalse();
    }

    @Test
    void qualifiersArePartOfNoComparison() {
        // A snapshot server must serve the release relays it was built beside.
        Release snapshot = RelayVersions.parse("0.2.0-SNAPSHOT").orElseThrow();

        assertThat(snapshot).isEqualTo(new Release(0, 2));
        assertThat(RelayVersions.serves(snapshot, "0.1.0-beta.1")).isTrue();
        assertThat(RelayVersions.serves(snapshot, "0.2")).isTrue();
    }

    @Test
    void aMissingOrMalformedVersionIsNotServed() {
        assertThat(RelayVersions.serves(SERVER, null)).isFalse();
        assertThat(RelayVersions.serves(SERVER, "")).isFalse();
        assertThat(RelayVersions.serves(SERVER, "latest")).isFalse();
        assertThat(RelayVersions.serves(SERVER, "1")).isFalse();
    }

    @Test
    void theOldestServedReleaseIsOneMinorBackAndNeverBelowZero() {
        assertThat(RelayVersions.oldestServed(SERVER)).hasToString("1.3");
        assertThat(RelayVersions.oldestServed(new Release(2, 0))).hasToString("2.0");
    }
}
