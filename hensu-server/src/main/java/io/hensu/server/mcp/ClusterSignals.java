package io.hensu.server.mcp;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/// Wake-ups for the threads on this node that wait on the store.
///
/// A signal says only "look again": every waiter re-reads the store after waking, and
/// every wait is bounded, so a signal that is lost – a notification that arrived while
/// the listening connection was down – costs latency and never correctness. Waiters
/// register before they read, so a signal that lands between the read and the wait is
/// not missed.
///
/// Signals reach this node from PostgreSQL `NOTIFY` in a clustered deployment and
/// directly from the in-memory stores in a single-node one.
///
/// @implNote Thread-safe. One generation per key: a signal wakes every waiter registered
///     before it, and later waiters start a new generation.
@ApplicationScoped
public class ClusterSignals {

    /// How widely a resync spreads the wake-ups it delivers.
    static final long RESYNC_SPREAD_MILLIS = 500;

    private final Map<Long, CompletableFuture<Void>> outcomes = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> intents = new ConcurrentHashMap<>();
    private final List<Runnable> runnableListeners = new CopyOnWriteArrayList<>();

    /// A registration to wait on.
    public static final class Waiter {
        private final CompletableFuture<Void> signal;

        private Waiter(CompletableFuture<Void> signal) {
            this.signal = signal;
        }

        /// Waits until signalled or `max` elapses.
        ///
        /// @param max the longest wait, not null
        /// @throws InterruptedException if the waiting thread is interrupted
        public void await(Duration max) throws InterruptedException {
            try {
                signal.get(Math.max(1, max.toMillis()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException ignored) {
                // the caller re-reads the store either way
            }
        }
    }

    /// Registers for the settlement of an intent.
    public Waiter outcomeWaiter(long intentId) {
        return new Waiter(outcomes.computeIfAbsent(intentId, _ -> new CompletableFuture<>()));
    }

    /// Registers for new intents of a tenant's relay.
    public Waiter intentWaiter(String tenantId, String relay) {
        return new Waiter(
                intents.computeIfAbsent(relayKey(tenantId, relay), _ -> new CompletableFuture<>()));
    }

    /// An intent settled.
    public void outcome(long intentId) {
        CompletableFuture<Void> signal = outcomes.remove(intentId);
        if (signal != null) {
            signal.complete(null);
        }
    }

    /// A tenant's relay has an intent waiting to be offered.
    public void intent(String tenantId, String relay) {
        intent(relayKey(tenantId, relay));
    }

    /// A relay has an intent waiting to be offered, named as the `hensu_intent`
    /// notification names it: `tenant/relay`.
    ///
    /// @param key the tenant and relay joined by `/`, not null
    public void intent(String key) {
        CompletableFuture<Void> signal = intents.remove(key);
        if (signal != null) {
            signal.complete(null);
        }
    }

    /// Joins a tenant and a relay as the `hensu_intent` payload does. A relay name never
    /// contains `/`, so the key is unambiguous whatever the tenant id holds.
    ///
    /// @param tenantId the tenant, not null
    /// @param relay the relay, not null
    /// @return `tenantId/relay`, never null
    public static String relayKey(String tenantId, String relay) {
        return tenantId + "/" + relay;
    }

    /// An execution was released and can be picked up.
    public void runnable() {
        runnableListeners.forEach(Runnable::run);
    }

    /// Registers what to do when an execution is released.
    public void onRunnable(Runnable listener) {
        runnableListeners.add(listener);
    }

    /// Wakes every waiter: signals may have been lost, so everyone re-reads.
    ///
    /// Each waiter wakes at its own moment within 500 ms, so the re-reads of every run and
    /// poll on the node do not all ask the connection pool at once; a read that cannot get a
    /// connection in time would end its run as preempted. A signal that arrives in the
    /// meantime still wakes its waiters at once.
    public void resync() {
        outcomes.forEach((id, signal) -> later(() -> wake(outcomes, id, signal)));
        intents.forEach((key, signal) -> later(() -> wake(intents, key, signal)));
        runnable();
    }

    /// Ends one generation, unless a signal ended it first and a later one began.
    private static <K> void wake(
            Map<K, CompletableFuture<Void>> waiters, K key, CompletableFuture<Void> signal) {
        waiters.remove(key, signal);
        signal.complete(null);
    }

    private static void later(Runnable wake) {
        long delay = ThreadLocalRandom.current().nextLong(RESYNC_SPREAD_MILLIS);
        CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(wake);
    }
}
