package io.hensu.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.JsonRpc;
import io.hensu.mcp.McpServerSpec;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

/// A tenant's relay: an MCP client that publishes the tools of its MCP servers to a Hensu
/// server and runs the calls the server's workflows make to them.
///
/// The server never connects to the relay. The relay builds its catalog from its servers'
/// `tools/list`, publishes it as a version, and long-polls any server node for offers;
/// every poll keeps the version live, so there is no heartbeat and no periodic republish.
/// It publishes at startup, after a rebuild that changes the catalog's digest, and after a
/// poll refused for a catalog version the server no longer holds.
///
/// ### Threads
/// - one supervisor per MCP server ({@link ServerFleet});
/// - one publisher, which keeps the server holding the catalog last built
///   ({@link CatalogPublisher});
/// - `pollers` long polls;
/// - one virtual thread per offer ({@link TaskRunner}).
///
/// ### Polling while full
/// A relay running as many calls as it may still polls, asking for no offer (`max` 0) and
/// waiting briefly. The poll is what keeps its catalog version live and what tells it
/// which of its calls the server no longer wants, and both matter most while it is full:
/// a relay that stopped polling would see its tools leave the catalog after the server's
/// liveness window, and could not be told to cancel the calls that fill it.
///
/// ### Lifecycle
/// {@link #start()} returns at once; the relay becomes ready once its catalog is
/// published and a poll has succeeded, whatever order the server and the MCP servers
/// come up in. An MCP server that is down leaves the catalog and is reported, but does
/// not make the relay unready: the relay serves the others, and a replacement process
/// could do no better. {@link #drain(Duration)} stops polling, lets acknowledged calls
/// run to their deadlines and complete, then closes every MCP server. A `426` stops
/// nothing on its own: the relay keeps polling once a minute and reports not-ready, so a
/// server that is corrected recovers it without a restart. Every loop survives an
/// unexpected failure of one turn; {@link #stalled()} names any that did not, for a
/// liveness probe.
///
/// @implNote **Thread-safe.** State the threads share is held in volatile references to
///     immutable values; the catalog's is {@link CatalogPublisher}'s, which the pollers
///     reach only through its methods.
public final class Relay implements AutoCloseable {

    /// How long a relay the server no longer serves waits before it polls, or publishes,
    /// again.
    static final Duration UPGRADE_RETRY = Duration.ofMinutes(1);

    private static final Logger logger = Logger.getLogger(Relay.class.getName());
    private static final int MAX_OFFERS_PER_POLL = 8;
    private static final Duration POLL_GRACE = Duration.ofSeconds(5);
    private static final Duration SATURATED_WAIT = Duration.ofSeconds(1);
    private static final Duration STOP_GRACE = Duration.ofSeconds(5);
    private static final String POLLER = "relay-poller-";

    private final RelaySettings settings;
    private final RelayToken token;
    private final RelayClient client;
    private final ServerFleet fleet;
    private final CatalogPublisher publisher;
    private final TaskRunner runner;
    private final RelayObserver observer;

    private volatile String pollProblem;
    private volatile String upgradeTo;
    private volatile long lastPollSucceeded;
    private volatile boolean tokenWarned;
    private volatile boolean tokenExpiredLogged;
    private volatile boolean draining;
    private volatile boolean closed;
    private final List<Thread> threads = new CopyOnWriteArrayList<>();

    /// Creates a relay over the standard MCP connector.
    ///
    /// @param settings how to reach the server and pace the work, not null
    /// @param servers the MCP servers `relay.yaml` declares, in order, not null
    /// @param connector opens each server, not null
    /// @param token the relay token, not null
    /// @param observer told what happens, for metrics, not null
    /// @param audit the stream audit lines go to, not null
    /// @param http the client requests to the server go out on, not null
    public Relay(
            RelaySettings settings,
            List<McpServerSpec> servers,
            ServerConnector connector,
            RelayToken token,
            RelayObserver observer,
            PrintStream audit,
            HttpClient http) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.token = Objects.requireNonNull(token, "token must not be null");
        this.observer = Objects.requireNonNull(observer, "observer must not be null");
        // The arguments the relay forwards and the results it returns keep their digits.
        ObjectMapper mapper = JsonRpc.newMapper();
        this.client = new RelayClient(settings, token, http, mapper);
        this.fleet = new ServerFleet(servers, connector, this::requestRebuild, observer);
        this.publisher =
                new CatalogPublisher(
                        client,
                        new RelayCatalog(mapper),
                        fleet,
                        servers,
                        settings.catalogRefresh(),
                        observer,
                        this::upgradeRequired);
        this.runner =
                new TaskRunner(
                        client,
                        publisher::built,
                        new AuditLine(audit, settings.instance(), mapper),
                        observer,
                        this::upgradeRequired,
                        publisher::requestRebuild,
                        mapper,
                        settings.maxCalls());
    }

    /// Starts the MCP servers, the publisher and the pollers, and returns at once.
    public void start() {
        logger.info(
                "Relay '"
                        + token.relay()
                        + "' (instance "
                        + settings.instance()
                        + ", version "
                        + settings.version()
                        + ") serving "
                        + settings.server());
        if (!token.configured()) {
            logger.warning(
                    "No relay token is configured: the relay sends none and is the default"
                            + " relay, which only a server with authentication off accepts");
        }
        fleet.start();
        threads.add(Thread.ofVirtual().name("relay-catalog").start(publisher::run));
        for (int i = 0; i < settings.pollers(); i++) {
            threads.add(Thread.ofVirtual().name(POLLER + i).start(this::pollLoop));
        }
    }

    /// Returns whether the relay is serving calls, and why not.
    ///
    /// Ready means the catalog is published, a poll has succeeded recently, the relay
    /// is not draining, the server serves its version and its token is usable. An MCP
    /// server that is down is not a reason: see {@link #disconnectedServers()}.
    ///
    /// @return the readiness, never null
    public Readiness readiness() {
        List<String> reasons = new ArrayList<>();
        if (draining) {
            reasons.add("draining");
        }
        String oldest = upgradeTo;
        if (oldest != null) {
            reasons.add(
                    "the server serves relay versions from "
                            + oldest
                            + " on; this relay is "
                            + settings.version());
        }
        token.unusable(Instant.now()).ifPresent(reasons::add);
        publisher.unpublished().ifPresent(reasons::add);
        long last = lastPollSucceeded;
        Duration window = settings.pollWait().plus(settings.requestTimeout()).plus(POLL_GRACE);
        if (last == 0 || System.nanoTime() - last > window.toNanos()) {
            String problem = pollProblem;
            reasons.add(
                    "no poll has succeeded within "
                            + window.toSeconds()
                            + " s"
                            + (problem != null ? ": " + problem : ""));
        }
        return Readiness.of(reasons);
    }

    /// Returns the loops that have stopped although the relay was not told to stop – a
    /// relay a liveness probe should restart.
    ///
    /// @return a description of each, never null (empty while every loop runs)
    public List<String> stalled() {
        if (closed) {
            return List.of();
        }
        List<String> stopped = new ArrayList<>();
        for (Thread thread : threads) {
            boolean drained = draining && thread.getName().startsWith(POLLER);
            if (!thread.isAlive() && !drained) {
                stopped.add("the relay's " + thread.getName() + " loop stopped");
            }
        }
        stopped.addAll(fleet.stalled());
        return stopped;
    }

    /// Returns the declared MCP servers' names.
    ///
    /// @return the names, in `relay.yaml` order, never null
    public List<String> serverNames() {
        return fleet.names();
    }

    /// Returns the declared MCP servers that are not connected, with the reason; their
    /// tools are not in the catalog.
    ///
    /// @return server name to its last failure, in declaration order, never null
    public Map<String, String> disconnectedServers() {
        return fleet.disconnected();
    }

    /// Returns the catalog version the relay serves.
    ///
    /// @return the published version, or empty before the first publish, never null
    public Optional<String> publishedVersion() {
        return publisher.published().map(RelayCatalog.Snapshot::version);
    }

    /// Returns the relay token, for a runtime that reports its expiry.
    ///
    /// @return the token, never null
    public RelayToken token() {
        return token;
    }

    /// Stops polling, lets acknowledged calls run to their deadlines and complete, then
    /// closes every MCP server.
    ///
    /// Offers taken by a poll that is cut short lapse and are offered again to another
    /// replica, so nothing is lost by stopping mid-poll. Calls still running when
    /// `timeout` passes are stopped as {@link #close()} stops them.
    ///
    /// @param timeout how long acknowledged calls may take to finish, not null
    public void drain(Duration timeout) {
        if (closed) {
            return;
        }
        logger.info("Relay draining: no new calls are taken");
        draining = true;
        runner.drain();
        threads.stream().filter(t -> t.getName().startsWith(POLLER)).forEach(Thread::interrupt);
        if (!runner.awaitIdle(timeout)) {
            logger.warning(
                    "Calls still running after " + timeout.toSeconds() + " s; stopping them");
        }
        close();
    }

    /// Stops everything at once: running calls are cancelled and every MCP server closed.
    ///
    /// Each cancelled call then makes one attempt to complete with its outcome – unknown,
    /// unless the tool answered first – so its run settles now instead of at the call
    /// deadline; this waits a few seconds for those attempts.
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        draining = true;
        publisher.stop();
        runner.stop();
        threads.forEach(Thread::interrupt);
        // Closing the servers ends any call that ignored its cancellation.
        fleet.close();
        if (!runner.awaitIdle(STOP_GRACE)) {
            logger.warning("Calls still completing after " + STOP_GRACE.toSeconds() + " s");
        }
        logger.info("Relay stopped");
    }

    /// Hands a fleet change to the publisher: the fleet is built before the publisher that
    /// reads it, and reports changes only once it is started.
    private void requestRebuild() {
        publisher.requestRebuild();
    }

    // ---------------------------------------------------------------- polling

    private void pollLoop() {
        Backoff backoff = new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(30));
        while (!draining && !Thread.currentThread().isInterrupted()) {
            Duration wait;
            try {
                RelayCatalog.Snapshot serving = publisher.awaitPublished();
                if (serving == null) {
                    return;
                }
                if (upgradeTo != null && !Backoff.sleep(UPGRADE_RETRY)) {
                    return;
                }
                wait = pollOnce(serving, backoff);
                if (wait == null) {
                    return;
                }
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "A poll failed in the relay itself; polling again", e);
                pollProblem = "the relay failed a poll: " + e;
                wait = backoff.next();
            }
            if (wait.isPositive() && !Backoff.sleep(wait)) {
                return;
            }
        }
    }

    /// Polls once naming `serving`; returns how long to wait before the next poll, or
    /// null when the relay began draining meanwhile.
    private Duration pollOnce(RelayCatalog.Snapshot serving, Backoff backoff) {
        int max = Math.min(MAX_OFFERS_PER_POLL, runner.capacity());
        Duration pollWait = max == 0 ? SATURATED_WAIT : settings.pollWait();
        long started = System.nanoTime();
        RelayAnswer.Poll answer = client.poll(serving.version(), max, pollWait, runner.holding());
        Duration latency = Duration.ofNanos(System.nanoTime() - started);
        checkToken();
        if (draining) {
            // Offers a draining relay took lapse and go to another replica.
            return null;
        }
        return switch (answer) {
            case RelayAnswer.Work(List<Task> tasks, List<String> cancel) -> {
                lastPollSucceeded = System.nanoTime();
                pollProblem = null;
                upgradeTo = null;
                backoff.reset();
                observer.polled(true, latency);
                cancel.forEach(runner::cancel);
                if (tasks.size() > max) {
                    // A server that offers more than was asked for; the rest lapse.
                    logger.warning(
                            "The server offered "
                                    + tasks.size()
                                    + " calls to a poll that asked for "
                                    + max
                                    + "; the rest are left to lapse");
                }
                tasks.stream().limit(max).forEach(task -> runner.submit(task, serving));
                yield Duration.ZERO;
            }
            case RelayAnswer.Stale() -> {
                observer.polled(true, latency);
                logger.info(
                        "Catalog "
                                + serving.version()
                                + " is not live on the server; republishing");
                publisher.requestRepublish(serving);
                yield Duration.ZERO;
            }
            case RelayAnswer.RateLimited(Duration retryAfter) -> {
                observer.polled(false, latency);
                pollProblem = "rate-limited by the server";
                yield retryAfter;
            }
            case RelayAnswer.Upgrade(String oldest) -> {
                observer.polled(false, latency);
                upgradeRequired(oldest);
                yield Duration.ZERO;
            }
            case RelayAnswer.Unauthorized(int status) -> {
                observer.polled(false, latency);
                pollProblem = "the server refused the relay token (" + status + ")";
                logger.warning("Poll refused: " + pollProblem);
                yield backoff.next();
            }
            case RelayAnswer.Unreachable(String reason) -> {
                observer.polled(false, latency);
                pollProblem = "the server is unreachable: " + reason;
                yield backoff.next();
            }
            case RelayAnswer.Rejected(int status, String detail) -> {
                observer.polled(false, latency);
                pollProblem = "the server refused the poll (" + status + "): " + detail;
                logger.warning("Poll refused: " + pollProblem);
                yield backoff.next();
            }
        };
    }

    private void upgradeRequired(String oldest) {
        if (!oldest.equals(upgradeTo)) {
            logger.severe(
                    "The server no longer serves relay version "
                            + settings.version()
                            + "; it serves "
                            + oldest
                            + " and later. Upgrade the relay.");
        }
        upgradeTo = oldest;
    }

    /// Warns once when the token enters its warning window, and once when it expires.
    private void checkToken() {
        Optional<Instant> expiry = token.expiresAt();
        if (expiry.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        if (!now.isBefore(expiry.get())) {
            if (!tokenExpiredLogged) {
                tokenExpiredLogged = true;
                logger.severe(
                        "The relay token expired at "
                                + expiry.get()
                                + "; replace it – the relay reads a new token file without a"
                                + " restart");
            }
            return;
        }
        tokenExpiredLogged = false;
        boolean inWindow =
                Duration.between(now, expiry.get()).compareTo(settings.tokenWarning()) < 0;
        if (inWindow && !tokenWarned) {
            tokenWarned = true;
            logger.warning(
                    "The relay token expires at "
                            + expiry.get()
                            + "; replace it before then – the relay reads a new token file"
                            + " without a restart");
        } else if (!inWindow) {
            tokenWarned = false;
        }
    }
}
