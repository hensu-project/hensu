package io.hensu.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/// Per-relay limits: one relay over its limits is refused while every other relay of the
/// tenant, and every other tenant, is not.
class RelayLimitsTest {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

    @Test
    void aRelaysSeventeenthWaitingPollIsRefusedWhileAnotherRelayStillPolls() {
        RelayLimits limits = new RelayLimits(16, 200, 400, nanos::get);
        List<RelayLimits.PollPermit> waiting = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            waiting.add(limits.poll("t", "alpha").orElseThrow());
        }

        assertThat(limits.poll("t", "alpha")).isEmpty();
        assertThat(limits.poll("t", "beta")).isPresent();
        assertThat(limits.poll("other", "alpha")).isPresent();

        // A poll that answers frees its place once, however often it is closed.
        waiting.getFirst().close();
        waiting.getFirst().close();
        assertThat(limits.poll("t", "alpha")).isPresent();
        assertThat(limits.poll("t", "alpha")).isEmpty();
    }

    @Test
    void aBurstPassesAndTheNextRequestIsToldHowLongToWait() {
        // 10 requests a second, bursts of 3: one request every 100 ms after the burst.
        RelayLimits limits = new RelayLimits(16, 10, 3, nanos::get);

        for (int i = 0; i < 3; i++) {
            assertThat(limits.admit("t", "alpha")).isEmpty();
        }
        Optional<Duration> refused = limits.admit("t", "alpha");

        assertThat(refused).contains(Duration.ofMillis(100));
        assertThat(limits.admit("t", "beta")).as("another relay").isEmpty();
        nanos.addAndGet(Duration.ofMillis(100).toNanos());
        assertThat(limits.admit("t", "alpha")).isEmpty();
        assertThat(limits.admit("t", "alpha")).isPresent();
    }
}
