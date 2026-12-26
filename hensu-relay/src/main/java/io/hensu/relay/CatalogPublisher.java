package io.hensu.relay;

import io.hensu.mcp.McpServerSpec;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/// The relay's catalog loop: builds the catalog from the MCP servers that are up, and
/// publishes it whenever the server does not hold the version last built.
///
/// It rebuilds when a server connects, disconnects or announces a changed tool list,
/// when a call fails in transit, and every `catalogRefresh`, coalescing a burst of such
/// changes into one build; the first build waits for every server's first connection
/// attempt. It publishes when the server does not hold the version last built – after a
/// build that changes the catalog's digest, and after a poll finds the published version
/// no longer live. A refused publish is retried after a fixed wait for a collision or a
/// `426`, after the server's window for a `429`, after a backoff for any other failure,
/// and not before the next build for a catalog too large; a requested rebuild cuts every
/// wait short but the `429`'s.
///
/// The pollers wait on it for the first published version and report a stale one back
/// to it; {@link TaskRunner} routes each call through the catalog last built.
///
/// @implNote **Mutable.** One instance per relay; {@link #run()} is the publisher thread,
///     every other method may be called from any thread. The built and published
///     snapshots are immutable values in volatile references: the publisher thread
///     installs each, and {@link #requestRepublish} clears the published one under the
///     same lock.
final class CatalogPublisher {

    private static final Logger logger = Logger.getLogger(CatalogPublisher.class.getName());
    private static final Duration COLLISION_RETRY = Duration.ofSeconds(30);
    private static final Duration DEBOUNCE = Duration.ofMillis(250);

    private final RelayClient client;
    private final RelayCatalog builder;
    private final ServerFleet fleet;
    private final RelayObserver observer;
    private final Consumer<String> upgradeRequired;
    private final Duration refresh;
    private final Duration firstBuildWait;

    private final Object signal = new Object();
    private boolean rebuildRequested = true;
    private boolean republishRequested;
    private volatile boolean stopped;

    private volatile RelayCatalog.Snapshot built;
    private volatile RelayCatalog.Snapshot published;
    private volatile String problem;

    /// When the catalog was last built; the publisher thread's alone.
    private long lastBuild;

    /// The earliest a publish may be sent, after a `429`; the publisher thread's alone.
    private long publishNotBefore = System.nanoTime();

    /// Creates a publisher; nothing is built until {@link #run()}.
    ///
    /// @param client the protocol client catalogs are published through, not null
    /// @param builder builds a catalog from the routes that are up, not null
    /// @param fleet the MCP servers the catalog is built from, not null
    /// @param servers the declared servers, whose startup budgets bound the wait for the
    ///     first build, not null
    /// @param refresh how long a catalog stands before it is rebuilt with no other
    ///     reason, positive, not null
    /// @param observer told of every published version, not null
    /// @param upgradeRequired told the oldest version the server serves when it answers
    ///     `426`, not null
    CatalogPublisher(
            RelayClient client,
            RelayCatalog builder,
            ServerFleet fleet,
            List<McpServerSpec> servers,
            Duration refresh,
            RelayObserver observer,
            Consumer<String> upgradeRequired) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.builder = Objects.requireNonNull(builder, "builder must not be null");
        this.fleet = Objects.requireNonNull(fleet, "fleet must not be null");
        this.refresh = Objects.requireNonNull(refresh, "refresh must not be null");
        this.observer = Objects.requireNonNull(observer, "observer must not be null");
        this.upgradeRequired =
                Objects.requireNonNull(upgradeRequired, "upgradeRequired must not be null");
        // The first catalog waits for every server's first connection attempt, so a relay
        // with several servers does not publish a version per server as each comes up.
        this.firstBuildWait =
                servers.stream()
                        .map(spec -> Duration.ofMillis(spec.startupTimeoutMs()))
                        .max(Duration::compareTo)
                        .orElse(Duration.ZERO)
                        .plusSeconds(1);
    }

    /// Runs the catalog loop on the calling thread until {@link #stop()} or an interrupt.
    ///
    /// A turn that fails unexpectedly is logged and the loop goes on after a backoff,
    /// with a rebuild.
    void run() {
        awaitFirstAttempts();
        Backoff failures = new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(30));
        while (!stopped) {
            boolean go;
            try {
                go = cycle();
                failures.reset();
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "The catalog loop failed; it runs again", e);
                synchronized (signal) {
                    rebuildRequested = true;
                }
                go = Backoff.sleep(failures.next());
            }
            if (!go) {
                return;
            }
        }
    }

    /// Asks for the catalog to be rebuilt, ending any wait between publish attempts.
    ///
    /// @apiNote Returns at once, so {@link ServerFleet} and {@link TaskRunner} may call it
    ///     from their own threads.
    void requestRebuild() {
        synchronized (signal) {
            rebuildRequested = true;
            signal.notifyAll();
        }
    }

    /// Asks for `stale` to be published again, unless something newer already was.
    ///
    /// Until it is, {@link #awaitPublished()} waits and {@link #unpublished()} reports
    /// the catalog unpublished.
    ///
    /// @param stale the version a poll found no longer live, not null
    void requestRepublish(RelayCatalog.Snapshot stale) {
        synchronized (signal) {
            if (published == stale) {
                published = null;
                republishRequested = true;
                signal.notifyAll();
            }
        }
    }

    /// Waits until a catalog version is published.
    ///
    /// @return the published version, or null when the publisher stops or the calling
    ///     thread is interrupted first, with its interrupt flag set again
    RelayCatalog.Snapshot awaitPublished() {
        synchronized (signal) {
            while (published == null) {
                if (stopped) {
                    return null;
                }
                try {
                    signal.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return published;
        }
    }

    /// Returns the catalog last built, which calls are routed through whether or not the
    /// server holds it yet.
    ///
    /// @return the snapshot, or null before the first build
    RelayCatalog.Snapshot built() {
        return built;
    }

    /// Returns the catalog version the server holds.
    ///
    /// @return the published snapshot, or empty before the first publish and while a
    ///     republish is pending, never null
    Optional<RelayCatalog.Snapshot> published() {
        return Optional.ofNullable(published);
    }

    /// Returns why no catalog version is published, for readiness.
    ///
    /// @return the server's last refusal, or that none was sent yet; empty once a version
    ///     is published, never null
    Optional<String> unpublished() {
        if (published != null) {
            return Optional.empty();
        }
        String last = problem;
        return Optional.of(last != null ? last : "the catalog is not published yet");
    }

    /// Ends {@link #run()} and every wait on the publisher.
    ///
    /// @apiNote Idempotent; a publish in flight is not cut short, only not retried.
    void stop() {
        synchronized (signal) {
            stopped = true;
            signal.notifyAll();
        }
    }

    /// One turn of the loop: waits for a reason, rebuilds when one is due, and publishes
    /// when the server does not hold what was built. False once the relay stops.
    private boolean cycle() {
        boolean rebuild;
        boolean republish;
        synchronized (signal) {
            long refreshNanos = refresh.toNanos();
            long wait = lastBuild == 0 ? 0 : lastBuild + refreshNanos - System.nanoTime();
            if (!rebuildRequested && !republishRequested && wait > 0) {
                try {
                    signal.wait(Math.max(1, wait / 1_000_000));
                } catch (InterruptedException e) {
                    return false;
                }
            }
            rebuild =
                    rebuildRequested
                            || lastBuild == 0
                            || System.nanoTime() - lastBuild >= refreshNanos;
            republish = republishRequested;
            rebuildRequested = false;
            republishRequested = false;
        }
        if (rebuild) {
            // Coalesce a burst of changes – several servers reconnecting – into one build.
            if (!Backoff.sleep(DEBOUNCE)) {
                return false;
            }
            synchronized (signal) {
                rebuildRequested = false;
            }
            RelayCatalog.Snapshot previous = built;
            lastBuild = System.nanoTime();
            built = builder.build(fleet.routes(), fleet::markFailed);
            if (previous == null || !previous.version().equals(built.version())) {
                built.refusals().forEach(logger::warning);
            }
        }
        RelayCatalog.Snapshot current = built;
        RelayCatalog.Snapshot live = published;
        if (current != null
                && (live == null || republish || !live.version().equals(current.version()))) {
            publish(current);
        }
        return true;
    }

    /// Waits for every MCP server's first connection attempt, at most as long as the
    /// slowest declared startup budget.
    private void awaitFirstAttempts() {
        long end = System.nanoTime() + firstBuildWait.toNanos();
        while (System.nanoTime() < end && !stopped) {
            if (!fleet.disconnected().containsValue(ServerFleet.NOT_ATTEMPTED)
                    || !Backoff.sleep(Duration.ofMillis(100))) {
                return;
            }
        }
    }

    private void publish(RelayCatalog.Snapshot snapshot) {
        Backoff backoff = new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(30));
        while (!stopped && built == snapshot) {
            if (!awaitPublishWindow()) {
                return;
            }
            switch (client.publish(snapshot.body())) {
                case RelayAnswer.Published() -> {
                    synchronized (signal) {
                        published = snapshot;
                        problem = null;
                        signal.notifyAll();
                    }
                    logger.info(
                            "Published catalog "
                                    + snapshot.version()
                                    + " with "
                                    + snapshot.tools()
                                    + " tools");
                    observer.catalogPublished(snapshot.version(), snapshot.tools());
                    return;
                }
                case RelayAnswer.Collision(List<String> names) -> {
                    problem =
                            "another relay of this tenant publishes "
                                    + names
                                    + "; declare a prefix: to tell them apart";
                    logger.severe("Catalog refused: " + problem);
                    if (!awaitSignal(COLLISION_RETRY)) {
                        return;
                    }
                }
                case RelayAnswer.CatalogTooLarge(int maxTools, int maxBytes) -> {
                    problem =
                            "the catalog of "
                                    + snapshot.tools()
                                    + " tools is larger than the server accepts ("
                                    + maxTools
                                    + " tools, "
                                    + maxBytes
                                    + " bytes); narrow it with tools: allow or deny";
                    logger.severe("Catalog refused: " + problem);
                    return; // only a different catalog can fit
                }
                case RelayAnswer.RateLimited(Duration retryAfter) -> {
                    problem = "the server limits this relay's catalog versions";
                    // Even a rebuilt catalog waits this out before it is sent.
                    publishNotBefore = System.nanoTime() + retryAfter.toNanos();
                    if (!awaitSignal(retryAfter)) {
                        return;
                    }
                }
                case RelayAnswer.Upgrade(String oldest) -> {
                    upgradeRequired.accept(oldest);
                    if (!awaitSignal(Relay.UPGRADE_RETRY)) {
                        return;
                    }
                }
                case RelayAnswer.Unauthorized(int status) -> {
                    problem = "the server refused the relay token (" + status + ")";
                    logger.warning("Catalog not published: " + problem);
                    if (!awaitSignal(backoff.next())) {
                        return;
                    }
                }
                case RelayAnswer.Unreachable(String reason) -> {
                    problem = "the server is unreachable: " + reason;
                    if (!awaitSignal(backoff.next())) {
                        return;
                    }
                }
                case RelayAnswer.Rejected(int status, String detail) -> {
                    problem = "the server refused the catalog (" + status + "): " + detail;
                    logger.warning("Catalog not published: " + problem);
                    if (!awaitSignal(backoff.next())) {
                        return;
                    }
                }
            }
        }
    }

    /// Waits the whole of `wait`, ending early only for a rebuild or a stop; true when the
    /// same snapshot is worth sending again – the wait ran out.
    private boolean awaitSignal(Duration wait) {
        long end = System.nanoTime() + wait.toNanos();
        synchronized (signal) {
            while (!stopped && !rebuildRequested) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    return true;
                }
                try {
                    signal.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
    }

    /// Waits until a publish may be sent after a `429`; false once the relay stops.
    private boolean awaitPublishWindow() {
        synchronized (signal) {
            while (!stopped) {
                long left = publishNotBefore - System.nanoTime();
                if (left <= 0) {
                    return true;
                }
                try {
                    signal.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
    }
}
