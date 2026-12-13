package io.hensu.server.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.server.streaming.ClusterEventBus;
import io.hensu.server.streaming.ExecutionEvent;
import io.hensu.server.streaming.ExecutionEventBroadcaster;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/// Carries execution events between nodes on the `hensu_events` channel.
///
/// The payload is `executionId TAB type TAB json`, or `executionId TAB complete`. A
/// notification payload must stay under 8000 bytes, so an event that does not fit has its
/// longest strings cut – the same policy tool output already follows – and is marked
/// `"truncated": true`; the full state is always available from the execution resource.
///
/// ### One notifying commit per flush, not per event
/// PostgreSQL serializes every commit that notifies, cluster-wide, so a notification of
/// its own per event would cost the protocol's lock two more commits for every tool call.
/// Events are queued instead, and one flusher thread sends everything queued in a single
/// commit, at most once per flush interval: an event after a quiet spell goes out at once,
/// and under load the node adds at most one notifying commit per interval however many
/// calls it runs. Per-execution order is kept, since one thread sends in queue order and
/// PostgreSQL delivers a commit's notifications in the order they were issued.
///
/// An event the bus cannot carry – the bus is stopped, its backlog is full, or a flush
/// fails – reaches this node's subscribers only, as an event did before there was a bus.
/// Events are a progress view a client may miss, never the record.
///
/// @implNote Thread-safe. {@link #start()} starts the flusher, a virtual thread;
///     {@link #stop()} sends what is queued and ends it.
public final class PgEventBus implements ClusterEventBus {

    private static final Logger LOG = Logger.getLogger(PgEventBus.class);
    private static final int MAX_PAYLOAD_BYTES = 7500;
    private static final String MARKER = "… [truncated]";

    /// The most events one commit carries; the rest wait for the next flush.
    private static final int MAX_BATCH = 256;

    /// The most events waiting at once; beyond it an event stays on this node.
    private static final int MAX_QUEUED = 10_000;

    /// How long {@link #stop()} waits for the last sends.
    private static final Duration STOP_WAIT = Duration.ofSeconds(5);

    private static final String SQL_NOTIFY =
            """
            SELECT count(*) AS sent
              FROM unnest(?::text[]) AS e(payload), pg_notify('hensu_events', e.payload) AS n
            """;

    private final JdbcSupport jdbc;
    private final ObjectMapper mapper;
    private final ExecutionEventBroadcaster broadcaster;
    private final long flushNanos;
    private final BlockingQueue<Outgoing> queue = new LinkedBlockingQueue<>(MAX_QUEUED);
    private volatile boolean running;
    private Thread flusher;

    /// A queued notification, and what stands in for it when it cannot be sent.
    private record Outgoing(String payload, Runnable locally) {}

    /// @param dataSource the pool flushes take a connection from, not null
    /// @param mapper the server's configured mapper, not null
    /// @param broadcaster this node's subscribers, not null
    /// @param flushInterval the shortest time between two flushes, not null
    public PgEventBus(
            DataSource dataSource,
            ObjectMapper mapper,
            ExecutionEventBroadcaster broadcaster,
            Duration flushInterval) {
        this.jdbc =
                new JdbcSupport(Objects.requireNonNull(dataSource, "dataSource must not be null"));
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.broadcaster = Objects.requireNonNull(broadcaster, "broadcaster must not be null");
        this.flushNanos =
                Objects.requireNonNull(flushInterval, "flushInterval must not be null").toNanos();
    }

    /// Starts sending queued events.
    public void start() {
        running = true;
        flusher = Thread.ofVirtual().name("pg-events").start(this::flushLoop);
    }

    /// Sends what is queued and stops; events published afterwards stay on this node.
    ///
    /// Waits at most 5 s for the sends, so an unreachable database cannot hold up
    /// shutdown; whatever is left then goes to this node's subscribers.
    public void stop() {
        running = false;
        if (flusher == null) {
            return;
        }
        try {
            if (!flusher.join(STOP_WAIT)) {
                flusher.interrupt();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<Outgoing> late = new ArrayList<>();
        queue.drainTo(late);
        late.forEach(PgEventBus::deliverLocally);
    }

    /// Queues an event for every node's subscribers.
    ///
    /// @throws IllegalStateException if the bus is stopped or its backlog is full; the
    ///     broadcaster then delivers the event on this node
    @Override
    public void publish(String executionId, ExecutionEvent event) {
        ObjectNode json = mapper.valueToTree(event);
        String body = fit(executionId, event.getClass().getSimpleName(), json);
        enqueue(
                new Outgoing(
                        executionId + "\t" + event.getClass().getSimpleName() + "\t" + body,
                        () -> broadcaster.deliver(executionId, event)));
    }

    /// Queues the end of an execution's subscriptions on every node.
    ///
    /// @throws IllegalStateException if the bus is stopped or its backlog is full; the
    ///     broadcaster then completes this node's subscriptions
    @Override
    public void complete(String executionId) {
        enqueue(
                new Outgoing(
                        executionId + "\tcomplete",
                        () -> broadcaster.completeLocally(executionId)));
    }

    /// Delivers a notification received on `hensu_events` to this node's subscribers.
    ///
    /// Every node receives every event; one for an execution nobody here follows is
    /// dropped before it is parsed.
    ///
    /// @param payload the notification payload, not null
    public void receive(String payload) {
        String[] parts = payload.split("\t", 3);
        if (parts.length == 2 && parts[1].equals("complete")) {
            broadcaster.completeLocally(parts[0]);
            return;
        }
        if (parts.length != 3 || !broadcaster.hasSubscribers(parts[0])) {
            return;
        }
        try {
            ObjectNode json = (ObjectNode) mapper.readTree(parts[2]);
            json.remove("type");
            json.remove("truncated");
            Class<? extends ExecutionEvent> type =
                    switch (parts[1]) {
                        case "ExecutionStarted" -> ExecutionEvent.ExecutionStarted.class;
                        case "ExecutionPaused" -> ExecutionEvent.ExecutionPaused.class;
                        case "ExecutionCompleted" -> ExecutionEvent.ExecutionCompleted.class;
                        case "ExecutionError" -> ExecutionEvent.ExecutionError.class;
                        case "ToolInvoked" -> ExecutionEvent.ToolInvoked.class;
                        case "ToolSettled" -> ExecutionEvent.ToolSettled.class;
                        default -> null;
                    };
            if (type != null) {
                broadcaster.deliver(parts[0], mapper.treeToValue(json, type));
            }
        } catch (Exception e) {
            LOG.debugv("Dropped an undecodable event notification: {0}", e.getMessage());
        }
    }

    private void enqueue(Outgoing outgoing) {
        if (!running) {
            throw new IllegalStateException("Event bus is stopped");
        }
        if (!queue.offer(outgoing)) {
            throw new IllegalStateException("Event bus backlog is full");
        }
    }

    /// Sends what is queued, then waits out the rest of the interval before the next send.
    /// Ends once stopped and empty.
    ///
    /// A pass that fails is logged and the loop goes on: a flusher that ended while the bus
    /// still accepted events would lose every later event, this node's subscribers' included,
    /// without a word.
    private void flushLoop() {
        List<Outgoing> batch = new ArrayList<>(MAX_BATCH);
        while (running || !queue.isEmpty()) {
            try {
                Outgoing first = queue.poll(100, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                long started = System.nanoTime();
                batch.add(first);
                queue.drainTo(batch, MAX_BATCH - 1);
                send(batch);
                long left = flushNanos - (System.nanoTime() - started);
                if (left > 0 && running) {
                    TimeUnit.NANOSECONDS.sleep(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                LOG.warnv("Dropped {0} execution event(s): {1}", batch.size(), e.getMessage());
            } finally {
                batch.clear();
            }
        }
    }

    private void send(List<Outgoing> batch) {
        String[] payloads = batch.stream().map(Outgoing::payload).toArray(String[]::new);
        try {
            jdbc.queryOne(
                    SQL_NOTIFY,
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("text", payloads)),
                    rs -> rs.getLong("sent"),
                    "Failed to publish execution events");
        } catch (RuntimeException e) {
            LOG.debugv(
                    "Event bus unavailable, delivering {0} event(s) locally: {1}",
                    batch.size(), e.getMessage());
            batch.forEach(PgEventBus::deliverLocally);
        }
    }

    /// Delivers one event on this node; a subscriber that fails costs that event only.
    private static void deliverLocally(Outgoing outgoing) {
        try {
            outgoing.locally().run();
        } catch (RuntimeException e) {
            LOG.debugv("A subscriber on this node failed an event: {0}", e.getMessage());
        }
    }

    /// Cuts the longest strings until the payload fits a notification.
    private String fit(String executionId, String type, ObjectNode json) {
        int overhead = (executionId + type).getBytes(StandardCharsets.UTF_8).length + 2;
        String body = json.toString();
        while (body.getBytes(StandardCharsets.UTF_8).length + overhead > MAX_PAYLOAD_BYTES) {
            Longest longest = new Longest();
            find(json, longest);
            if (longest.parent == null || longest.length <= 64) {
                // Nothing left worth cutting: send the event's identity alone.
                ObjectNode bare = mapper.createObjectNode();
                bare.put("executionId", executionId);
                bare.put("truncated", true);
                return bare.toString();
            }
            String value = longest.parent.get(longest.field).asText();
            longest.parent.put(longest.field, value.substring(0, value.length() / 2) + MARKER);
            json.put("truncated", true);
            body = json.toString();
        }
        return body;
    }

    private static final class Longest {
        ObjectNode parent;
        String field;
        int length;
    }

    private static void find(JsonNode node, Longest longest) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                JsonNode value = field.getValue();
                if (value.isTextual() && value.asText().length() > longest.length) {
                    longest.parent = object;
                    longest.field = field.getKey();
                    longest.length = value.asText().length();
                } else if (value.isContainerNode()) {
                    find(value, longest);
                }
            }
        } else if (node.isArray()) {
            node.forEach(child -> find(child, longest));
        }
    }
}
