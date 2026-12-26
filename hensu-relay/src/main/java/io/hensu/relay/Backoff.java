package io.hensu.relay;

import java.time.Duration;

/// A doubling wait between retries, capped, reset after a success.
///
/// @implNote **Mutable.** One instance per retry loop, used by one thread.
final class Backoff {

    private final long initialMillis;
    private final long maxMillis;
    private long nextMillis;

    Backoff(Duration initial, Duration max) {
        this.initialMillis = initial.toMillis();
        this.maxMillis = max.toMillis();
        this.nextMillis = initialMillis;
    }

    /// Returns the wait before the next attempt and doubles the one after it.
    Duration next() {
        long current = nextMillis;
        nextMillis = Math.min(maxMillis, nextMillis * 2);
        return Duration.ofMillis(current);
    }

    /// Starts over from the initial wait.
    void reset() {
        nextMillis = initialMillis;
    }

    /// Sleeps for a duration, returning early when the thread is interrupted.
    ///
    /// @return false when interrupted, with the interrupt flag set again
    static boolean sleep(Duration duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
