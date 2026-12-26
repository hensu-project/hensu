package io.hensu.server.mcp;

import io.hensu.server.execution.RunRegistry;
import io.hensu.server.mcp.ToolIntents.Offer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/// Answers a relay's long poll: the calls to offer it and the held calls to cancel.
///
/// A poll asking for no offer – `max` 0, from a relay running as many calls as it may – is
/// offered nothing and waits for a cancellation alone; it still names the catalog version,
/// which keeps that version live, and that is what such a poll is for.
///
/// A poll answers as soon as it has an offer or a cancellation, when its wait runs out, or
/// when this node starts draining. Nothing is written to answer it: offers are made by
/// {@link ToolIntents#offer} and cancellations are derived from the rows each time by
/// {@link ToolIntents#unwanted}, so a lost answer is repeated on the next poll.
///
/// ### Waiting
/// - The waiter registers before every read of the store, so a signal that lands between
///   the read and the wait ends the wait at once instead of being missed.
/// - No wait is longer than {@link #RECHECK}. A signal only says "look again" and may be
///   lost – a `NOTIFY` sent while this node's listening connection was down – so a call
///   that becomes offerable is seen within that bound whether or not its signal arrives
///   (Rule 11: wake-ups, never data).
/// - A draining node answers at once, so a shutdown does not wait out the relays' polls.
///
/// @implNote **Immutable after construction.** Thread-safe: a poll's state lives on the
///     calling thread's stack; no `synchronized`, no `ThreadLocal`.
@ApplicationScoped
public class RelayDispatch {

    /// The longest a poll waits before it reads the store again.
    static final Duration RECHECK = Duration.ofSeconds(1);

    /// The outcome of a poll.
    ///
    /// ### Permitted Subtypes
    /// - {@link NotLive} – the relay must republish before it is offered anything
    /// - {@link Answer} – the offers and cancellations, possibly both empty
    public sealed interface Poll {

        /// The relay holds no live catalog version under the name it polled with; it
        /// republishes before it is offered anything.
        record NotLive() implements Poll {}

        /// What to tell the relay.
        ///
        /// @param offers the calls offered under fresh tokens, possibly empty, not null
        /// @param cancel the held offer tokens the server no longer wants run, possibly
        ///     empty, not null
        record Answer(List<Offer> offers, Set<String> cancel) implements Poll {}
    }

    private final ToolIntents intents;
    private final McpCatalogs catalogs;
    private final ClusterSignals signals;
    private final BooleanSupplier draining;

    @Inject
    public RelayDispatch(
            ToolIntents intents,
            McpCatalogs catalogs,
            ClusterSignals signals,
            RunRegistry registry) {
        this(intents, catalogs, signals, registry::isDraining);
    }

    /// @param intents the tool intents, not null
    /// @param catalogs the relay catalogs, not null
    /// @param signals the wake-ups of this node, not null
    /// @param draining whether this node is shutting down, not null
    RelayDispatch(
            ToolIntents intents,
            McpCatalogs catalogs,
            ClusterSignals signals,
            BooleanSupplier draining) {
        this.intents = Objects.requireNonNull(intents, "intents must not be null");
        this.catalogs = Objects.requireNonNull(catalogs, "catalogs must not be null");
        this.signals = Objects.requireNonNull(signals, "signals must not be null");
        this.draining = Objects.requireNonNull(draining, "draining must not be null");
    }

    /// Polls for a relay: offers its pending calls and names the held calls to cancel,
    /// waiting up to `wait` for either.
    ///
    /// @param tenantId the caller's tenant, not null
    /// @param relay the caller's relay, not null
    /// @param version the catalog version the relay serves, not null
    /// @param holding the offer tokens of the calls the relay runs, not null
    /// @param max the most offers to make, not negative; 0 offers nothing
    /// @param wait the longest to wait for an offer or a cancellation, not negative, not null
    /// @return {@link Poll.NotLive} when the relay does not hold `version` live, else the
    ///     answer, never null; an interrupted poll answers empty and leaves the thread's
    ///     interrupt status set
    public Poll poll(
            String tenantId,
            String relay,
            String version,
            Set<String> holding,
            int max,
            Duration wait) {
        if (!catalogs.holds(tenantId, relay, version)) {
            return new Poll.NotLive();
        }
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            ClusterSignals.Waiter waiter = signals.intentWaiter(tenantId, relay);
            List<Offer> offers =
                    max == 0 ? List.of() : intents.offer(tenantId, relay, version, max);
            Set<String> cancel =
                    holding.isEmpty() ? Set.of() : intents.unwanted(tenantId, relay, holding);
            long remaining = deadline - System.nanoTime();
            if (!offers.isEmpty()
                    || !cancel.isEmpty()
                    || remaining <= 0
                    || draining.getAsBoolean()) {
                return new Poll.Answer(offers, cancel);
            }
            try {
                waiter.await(Duration.ofNanos(Math.min(remaining, RECHECK.toNanos())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Poll.Answer(List.of(), Set.of());
            }
        }
    }
}
