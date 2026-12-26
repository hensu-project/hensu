package io.hensu.relay;

import io.hensu.mcp.McpConnection;
import io.hensu.mcp.McpServerSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/// Keeps one connection to every MCP server `relay.yaml` declares.
///
/// Each server has a supervisor on its own virtual thread, so a server that is slow to
/// start holds up no other. A server that cannot be started or reached is tried again
/// after 1 s, doubling to 60 s; a stdio server that exits is restarted on the same
/// schedule, and the wait starts over once a connection has stayed up for a minute. A
/// remote server has no process to watch, so it is reconnected when the catalog reports
/// that it stopped answering ({@link #markFailed}) – at the next rebuild, which a call that
/// failed in transit brings forward. Every connection and every loss of one
/// runs the change listener, which rebuilds the catalog; so does a server's own
/// `notifications/tools/list_changed`.
///
/// Closing the fleet closes every connection, which stops each stdio server together with
/// its descendants.
///
/// @implNote **Thread-safe.** Each member's route is a volatile reference its supervisor
///     alone replaces; readers take the routes that are up at that moment.
public final class ServerFleet implements AutoCloseable {

    private static final Logger logger = Logger.getLogger(ServerFleet.class.getName());
    private static final Duration INITIAL_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(60);
    private static final Duration STABLE = Duration.ofMinutes(1);
    private static final long CHECK_MILLIS = 1000;

    /// The reason {@link #disconnected()} gives for a server not tried yet.
    static final String NOT_ATTEMPTED = "not tried yet";

    private final List<Member> members;
    private final ServerConnector connector;
    private final Runnable onChange;
    private final RelayObserver observer;
    private final Duration initialBackoff;
    private volatile boolean closed;

    /// One declared server and its supervisor's state.
    private static final class Member {
        final McpServerSpec spec;
        volatile RelayRoute route;
        volatile String failure = NOT_ATTEMPTED;
        volatile boolean failed;
        volatile Thread supervisor;

        Member(McpServerSpec spec) {
            this.spec = spec;
        }

        /// Records that the connection stopped answering and wakes the supervisor, so the
        /// server is reconnected now rather than at its next check.
        synchronized void fail(String reason) {
            failure = reason;
            failed = true;
            notifyAll();
        }

        /// Waits until the next check for {@link #fail}, returning at once when it already
        /// happened: the check and the wait share the lock `fail` signals under, so a
        /// failure reported between them is not missed.
        synchronized void awaitFailure() throws InterruptedException {
            if (!failed) {
                wait(CHECK_MILLIS);
            }
        }
    }

    /// Creates a fleet; nothing is started until {@link #start()}.
    ///
    /// @param specs the declared servers, in `relay.yaml` order, not null
    /// @param connector opens one server, not null
    /// @param onChange run whenever a server connects, disconnects or announces a changed
    ///     tool list; must return quickly, not null
    /// @param observer told about every failure, not null
    public ServerFleet(
            List<McpServerSpec> specs,
            ServerConnector connector,
            Runnable onChange,
            RelayObserver observer) {
        this(specs, connector, onChange, observer, INITIAL_BACKOFF);
    }

    ServerFleet(
            List<McpServerSpec> specs,
            ServerConnector connector,
            Runnable onChange,
            RelayObserver observer,
            Duration initialBackoff) {
        this.members = specs.stream().map(Member::new).toList();
        this.connector = Objects.requireNonNull(connector, "connector must not be null");
        this.onChange = Objects.requireNonNull(onChange, "onChange must not be null");
        this.observer = Objects.requireNonNull(observer, "observer must not be null");
        this.initialBackoff = initialBackoff;
    }

    /// Starts every server's supervisor.
    public void start() {
        for (Member member : members) {
            member.supervisor =
                    Thread.ofVirtual()
                            .name("relay-server-" + member.spec.name())
                            .start(() -> supervise(member));
        }
    }

    /// Returns the routes to the servers connected now, in declaration order.
    ///
    /// @return the routes, never null (may be empty)
    public List<RelayRoute> routes() {
        List<RelayRoute> routes = new ArrayList<>();
        for (Member member : members) {
            RelayRoute route = member.route;
            if (route != null) {
                routes.add(route);
            }
        }
        return routes;
    }

    /// Returns the declared servers' names.
    ///
    /// @return the names, in declaration order, never null
    public List<String> names() {
        return members.stream().map(member -> member.spec.name()).toList();
    }

    /// Returns the supervisors that have stopped while the fleet is open – which only an
    /// error the supervisor could not survive brings about.
    ///
    /// @return a description of each, never null (empty while all run)
    public List<String> stalled() {
        if (closed) {
            return List.of();
        }
        List<String> stopped = new ArrayList<>();
        for (Member member : members) {
            Thread supervisor = member.supervisor;
            if (supervisor != null && !supervisor.isAlive()) {
                stopped.add("the supervisor of MCP server '" + member.spec.name() + "' stopped");
            }
        }
        return stopped;
    }

    /// Returns the declared servers that are not connected, with the reason.
    ///
    /// @return server name to its last failure, in declaration order, never null
    public Map<String, String> disconnected() {
        Map<String, String> down = new LinkedHashMap<>();
        for (Member member : members) {
            if (member.route == null) {
                down.put(member.spec.name(), member.failure);
            }
        }
        return down;
    }

    /// Reports that a connected server stopped answering, so it is reconnected.
    ///
    /// @param route the route that failed, not null; a route this fleet no longer holds
    ///     is ignored
    /// @param reason why, for the operator, not null
    public void markFailed(RelayRoute route, String reason) {
        for (Member member : members) {
            if (member.route == route) {
                member.fail(reason);
            }
        }
    }

    /// Stops every supervisor and closes every connection.
    @Override
    public void close() {
        closed = true;
        for (Member member : members) {
            Thread supervisor = member.supervisor;
            if (supervisor != null) {
                supervisor.interrupt();
            }
        }
        for (Member member : members) {
            Thread supervisor = member.supervisor;
            if (supervisor != null) {
                try {
                    supervisor.join(Duration.ofSeconds(5));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            RelayRoute route = member.route;
            member.route = null;
            if (route != null) {
                route.connection().close();
            }
        }
    }

    private void supervise(Member member) {
        Backoff backoff = new Backoff(initialBackoff, MAX_BACKOFF);
        long connectedAt = 0;
        while (!closed) {
            try {
                Long connected = superviseOnce(member, backoff, connectedAt);
                if (connected == null) {
                    return;
                }
                connectedAt = connected;
            } catch (RuntimeException e) {
                // A connection that throws where it should answer must not end the
                // supervision of its server: the server would never be reconnected.
                logger.log(
                        Level.SEVERE,
                        "Supervising MCP server '" + member.spec.name() + "' failed; continuing",
                        e);
                if (!Backoff.sleep(backoff.next())) {
                    return;
                }
            }
        }
    }

    /// One turn of a supervisor; returns when the server last connected, or null when the
    /// fleet is closing.
    private Long superviseOnce(Member member, Backoff backoff, long connectedAt) {
        RelayRoute route = member.route;
        if (route == null) {
            if (connect(member)) {
                return System.nanoTime();
            }
            return Backoff.sleep(backoff.next()) ? connectedAt : null;
        }
        if (member.failed || !route.connection().isConnected()) {
            if (!member.failed) {
                member.failure = "its connection closed";
            }
            member.route = null;
            member.failed = false;
            route.connection().close();
            if (System.nanoTime() - connectedAt >= STABLE.toNanos()) {
                backoff.reset();
            }
            Duration wait = backoff.next();
            logger.warning(
                    "MCP server '"
                            + member.spec.name()
                            + "' is down ("
                            + member.failure
                            + "); its tools leave the catalog, reconnecting in "
                            + wait.toMillis()
                            + " ms");
            observer.serverFailed(member.spec.name());
            onChange.run();
            return Backoff.sleep(wait) ? connectedAt : null;
        }
        try {
            member.awaitFailure();
        } catch (InterruptedException e) {
            return null;
        }
        return connectedAt;
    }

    private boolean connect(Member member) {
        McpConnection connection;
        try {
            connection = connector.open(member.spec);
        } catch (RuntimeException e) {
            member.failure = e.getMessage() == null ? e.toString() : e.getMessage();
            logger.log(
                    Level.WARNING,
                    "MCP server '"
                            + member.spec.name()
                            + "' is not reachable, its tools are not published: "
                            + member.failure);
            observer.serverFailed(member.spec.name());
            return false;
        }
        if (closed) {
            connection.close();
            return false;
        }
        connection.onToolsChanged(onChange);
        member.route = new RelayRoute(member.spec, connection);
        logger.info("MCP server '" + member.spec.name() + "' is connected");
        onChange.run();
        return true;
    }
}
