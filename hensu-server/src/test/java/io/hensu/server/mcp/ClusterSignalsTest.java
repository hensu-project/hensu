package io.hensu.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/// How a resync wakes the waiters of a node.
class ClusterSignalsTest {

    private static final Duration LONG_WAIT = Duration.ofSeconds(10);

    @Test
    void resyncSpreadsTheWakeUpsInsteadOfDeliveringThemAtOnce() throws Exception {
        ClusterSignals signals = new ClusterSignals();
        int waiters = 50;
        List<Long> wokeAt = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch registered = new CountDownLatch(waiters);
        CountDownLatch woke = new CountDownLatch(waiters);
        for (int i = 0; i < waiters; i++) {
            ClusterSignals.Waiter waiter = signals.outcomeWaiter(i);
            Thread.ofVirtual()
                    .start(
                            () -> {
                                registered.countDown();
                                try {
                                    waiter.await(LONG_WAIT);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                wokeAt.add(System.nanoTime());
                                woke.countDown();
                            });
        }
        assertThat(registered.await(5, TimeUnit.SECONDS)).isTrue();
        long resyncAt = System.nanoTime();

        signals.resync();

        // Every waiter re-reads well before its own bound, but not all in the same instant:
        // fifty uniform draws over 500 ms all landing within 100 ms of each other does not
        // happen by chance.
        assertThat(woke.await(5, TimeUnit.SECONDS)).isTrue();
        long first = Collections.min(wokeAt);
        long last = Collections.max(wokeAt);
        assertThat(TimeUnit.NANOSECONDS.toMillis(last - resyncAt))
                .isLessThan(ClusterSignals.RESYNC_SPREAD_MILLIS + 1_000);
        assertThat(TimeUnit.NANOSECONDS.toMillis(last - first)).isGreaterThan(100);
    }

    @Test
    void aSignalDuringTheSpreadStillWakesItsWaiterAtOnce() throws Exception {
        ClusterSignals signals = new ClusterSignals();
        int waiters = 20;
        List<ClusterSignals.Waiter> registered = new ArrayList<>();
        for (long id = 0; id < waiters; id++) {
            registered.add(signals.outcomeWaiter(id));
        }
        signals.resync();
        long signalledAt = System.nanoTime();

        // The resync's own wakes are still pending, each at a random moment within the
        // spread, and no settlement may queue behind one. A single waiter whose pending wake
        // happened to fall early would pass one run in five even if it did; twenty all
        // falling early does not happen by chance.
        for (long id = 0; id < waiters; id++) {
            signals.outcome(id);
        }
        for (ClusterSignals.Waiter waiter : registered) {
            waiter.await(LONG_WAIT);
        }

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - signalledAt)).isLessThan(100);
    }
}
