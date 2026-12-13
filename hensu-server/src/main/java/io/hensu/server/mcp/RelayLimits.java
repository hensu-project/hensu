package io.hensu.server.mcp;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/// Per-node limits on each `(tenant, relay)`: waiting polls and request rate.
///
/// The relay runs under the tenant's control and its code is public, so `/mcp/v1` is an
/// internet-facing API whose client anyone can rewrite, and every waiting poll re-reads
/// the database each second. One tenant's relay must not exhaust that. The limits are a
/// protection, not a correctness property, so they are node-local (Rule 11 allows it): a
/// relay reaches at most N times its limit across N nodes, a bound the operator controls.
///
/// ### Rate
/// A generic cell-rate algorithm – a token bucket held as one theoretical arrival time in
/// an {@link AtomicLong}, advanced by compare-and-set – admits `rate` requests a second
/// with bursts of `burst`. A refused request learns how long until one more would pass.
///
/// ### Idle relays
/// An entry with no waiting poll and a full bucket is dropped by a sweep at most once a
/// minute, run by whichever request comes next. A request racing the sweep may count
/// against an entry just dropped; the limit is then briefly loose by that request.
///
/// | Property                     | Default | Description                                   |
/// |------------------------------|---------|-----------------------------------------------|
/// | `hensu.mcp.relay.max-polls`  | `16`    | Waiting polls per relay on this node          |
/// | `hensu.mcp.relay.rate`       | `200`   | Requests per second per relay on this node    |
/// | `hensu.mcp.relay.burst`      | `400`   | Requests a relay may send at once             |
///
/// @implNote Thread-safe and lock-free: counters are atomics, no `synchronized`, no
///     `ThreadLocal`.
@ApplicationScoped
public class RelayLimits {

    private static final long SWEEP_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    /// A waiting poll's place under the limit; closing it frees the place.
    public interface PollPermit extends AutoCloseable {
        @Override
        void close();
    }

    private static final class Entry {
        final AtomicInteger polls = new AtomicInteger();
        /// Theoretical arrival time of the next request, `System.nanoTime` scale.
        final AtomicLong tat = new AtomicLong(Long.MIN_VALUE);
    }

    private record Key(String tenantId, String relay) {}

    private final int maxPolls;
    private final long intervalNanos;
    private final long toleranceNanos;
    private final LongSupplier clock;
    private final Map<Key, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong lastSweep;

    @Inject
    public RelayLimits(
            @ConfigProperty(name = "hensu.mcp.relay.max-polls", defaultValue = "16") int maxPolls,
            @ConfigProperty(name = "hensu.mcp.relay.rate", defaultValue = "200") int rate,
            @ConfigProperty(name = "hensu.mcp.relay.burst", defaultValue = "400") int burst) {
        this(maxPolls, rate, burst, System::nanoTime);
    }

    /// @param maxPolls waiting polls allowed per relay, positive
    /// @param rate requests per second allowed per relay, positive
    /// @param burst requests a relay may send at once, at least 1
    /// @param clock monotonic nanoseconds, not null
    RelayLimits(int maxPolls, int rate, int burst, LongSupplier clock) {
        if (maxPolls < 1 || rate < 1 || burst < 1) {
            throw new IllegalArgumentException("Relay limits must be positive");
        }
        this.maxPolls = maxPolls;
        this.intervalNanos = Math.max(1, 1_000_000_000L / rate);
        this.toleranceNanos = intervalNanos * (burst - 1);
        this.clock = clock;
        this.lastSweep = new AtomicLong(clock.getAsLong());
    }

    /// Counts one request of a relay against its rate.
    ///
    /// @param tenantId the tenant, not null
    /// @param relay the relay, not null
    /// @return empty when admitted, else how long until a request would be
    public Optional<Duration> admit(String tenantId, String relay) {
        long now = clock.getAsLong();
        sweep(now);
        AtomicLong tat = entry(tenantId, relay).tat;
        while (true) {
            long current = tat.get();
            long start = Math.max(current, now);
            long ahead = start - now;
            if (ahead > toleranceNanos) {
                return Optional.of(Duration.ofNanos(ahead - toleranceNanos));
            }
            if (tat.compareAndSet(current, start + intervalNanos)) {
                return Optional.empty();
            }
        }
    }

    /// Takes a waiting-poll place of a relay.
    ///
    /// @param tenantId the tenant, not null
    /// @param relay the relay, not null
    /// @return the permit to close when the poll answers, or empty when the relay already
    ///     has the most waiting polls allowed
    public Optional<PollPermit> poll(String tenantId, String relay) {
        AtomicInteger polls = entry(tenantId, relay).polls;
        if (polls.incrementAndGet() > maxPolls) {
            polls.decrementAndGet();
            return Optional.empty();
        }
        AtomicInteger released = new AtomicInteger();
        return Optional.of(
                () -> {
                    if (released.compareAndSet(0, 1)) {
                        polls.decrementAndGet();
                    }
                });
    }

    private Entry entry(String tenantId, String relay) {
        return entries.computeIfAbsent(new Key(tenantId, relay), _ -> new Entry());
    }

    private void sweep(long now) {
        long last = lastSweep.get();
        if (now - last < SWEEP_EVERY_NANOS || !lastSweep.compareAndSet(last, now)) {
            return;
        }
        entries.forEach(
                (key, entry) -> {
                    long tat = entry.tat.get();
                    if (entry.polls.get() == 0 && (tat == Long.MIN_VALUE || tat - now <= 0)) {
                        entries.remove(key, entry);
                    }
                });
    }
}
