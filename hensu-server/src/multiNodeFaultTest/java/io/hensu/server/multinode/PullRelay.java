package io.hensu.server.multinode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.mcp.relay.RelayProtocol;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/// A tenant's tool relay speaking the journaled pull protocol, following its contract exactly:
/// publish the catalog, long-poll any node, acknowledge an offer before executing it,
/// execute only on a 204, and retry `ack` and `complete` until a node answers.
///
/// Every request goes through the load balancer on its own, so consecutive requests of
/// one call routinely reach different nodes. The relay de-duplicates nothing: if the
/// protocol ever let it execute a call twice, the history would show it.
///
/// A share of responses is dropped after the server processed the request, the way a
/// load balancer that times out a forwarded request drops it: a poll's offers are lost
/// and must lapse back to the queue, and an `ack` or `complete` is retried on whichever
/// node the balancer picks next. A smaller share of offers is acknowledged only after the
/// offer has lapsed – a relay stalled between poll and ack – which the server must refuse,
/// and the call must still run exactly once under a later offer.
///
/// A tenant may run several relays, each named by its token and publishing its own tools;
/// every poll lists, as `holding`, the calls this relay is running, and a call the server
/// answers in `cancel` is stopped before its effect if it has not taken effect yet.
///
/// Every request it sends and every call it executes goes into the history with the node
/// that served it and the relay that ran it, so the checker can tell which claim issued
/// the call and whether its owner ran it (S9).
final class PullRelay implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int POLLERS = 2;
    private static final double RESPONSE_LOSS = 0.05;
    private static final double LATE_ACK = 0.03;
    /// Longer than the configured ack deadline (2 s) plus one deadline sweep (1 s).
    private static final long LATE_ACK_MILLIS = 3500;
    /// How long one `record` call takes at the tenant: long enough that a fault routinely
    /// lands while calls are in flight.
    private static final int TOOL_LATENCY_MIN_MILLIS = 200;
    private static final int TOOL_LATENCY_SPREAD_MILLIS = 1300;

    private final Cluster cluster;
    private final String tenant;
    /// The token's relay claim; null sends none, which the server reads as the default relay.
    private final String claim;
    private final String name;
    private final String version;
    private final String catalog;
    private final String instance = UUID.randomUUID().toString();
    private final History history;
    private final Random random;
    /// Offer tokens of the calls acknowledged and not yet finished or cancelled.
    private final Set<String> holding = ConcurrentHashMap.newKeySet();
    /// Offer tokens the server answered in `cancel`.
    private final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /// @param relay the relay's name, or null for a token without the claim
    /// @param tools the tools this relay publishes
    PullRelay(
            Cluster cluster,
            String tenant,
            String relay,
            List<String> tools,
            History history,
            long seed) {
        this.cluster = cluster;
        this.tenant = tenant;
        this.claim = relay;
        this.name = relay == null ? RelayProtocol.DEFAULT_RELAY : relay;
        this.version = "fault-test-" + name + "-v1";
        this.catalog = catalog(version, tools);
        this.history = history;
        this.random = new Random(seed);
    }

    private static String catalog(String version, List<String> tools) {
        ObjectNode catalog = JSON.createObjectNode().put(RelayProtocol.VERSION, version);
        ArrayNode descriptors = catalog.putArray(RelayProtocol.TOOLS);
        for (String tool : tools) {
            ObjectNode schema =
                    descriptors
                            .addObject()
                            .put("name", tool)
                            .put("description", "Records one workflow step")
                            .putObject("inputSchema")
                            .put("type", "object");
            schema.putObject("properties")
                    .<ObjectNode>set("exec", JSON.createObjectNode().put("type", "string"))
                    .set("node", JSON.createObjectNode().put("type", "string"));
            schema.putArray("required").add("exec").add("node");
        }
        return catalog.toString();
    }

    /// Publishes the catalog and starts the pollers in the background.
    void start() {
        publish();
        for (int i = 0; i < POLLERS; i++) {
            Thread.ofVirtual().name("relay-" + tenant + "-" + name + "-" + i).start(this::loop);
        }
    }

    private void publish() {
        while (!closed) {
            ServerNode node = pick();
            Cluster.Reply reply =
                    request(
                            node,
                            "PUT",
                            RelayProtocol.CATALOG_PATH,
                            catalog,
                            Duration.ofSeconds(4));
            history.connect(tenant, node.id, reply.status(), "catalog " + name);
            if (reply.status() == 204) {
                return;
            }
            sleep(200);
        }
    }

    private void loop() {
        while (!closed) {
            ServerNode node = pick();
            Cluster.Reply reply =
                    request(
                            node,
                            "POST",
                            RelayProtocol.POLL_PATH,
                            pollBody(),
                            Duration.ofSeconds(5));
            if (reply.status() == 409) {
                publish();
                continue;
            }
            if (reply.status() != 200) {
                history.connect(tenant, node.id, reply.status(), "poll failed");
                sleep(200);
                continue;
            }
            if (lose(node, "poll")) {
                continue;
            }
            try {
                JsonNode answer = JSON.readTree(reply.body());
                for (JsonNode token : answer.path(RelayProtocol.CANCEL)) {
                    if (holding.contains(token.asText()) && cancelled.add(token.asText())) {
                        history.connect(tenant, node.id, 200, "cancel " + token.asText());
                    }
                }
                for (JsonNode task : answer.path(RelayProtocol.TASKS)) {
                    Thread.ofVirtual().start(() -> handle(node, task));
                }
            } catch (Exception e) {
                history.connect(tenant, node.id, -1, "unreadable poll response");
            }
        }
    }

    private void handle(ServerNode offeredBy, JsonNode task) {
        String token = task.path("token").asText();
        String key = task.path("key").asText();
        Map<String, Object> arguments = new LinkedHashMap<>();
        task.path("arguments")
                .properties()
                .forEach(f -> arguments.put(f.getKey(), f.getValue().asText()));
        String execution = String.valueOf(arguments.get("exec"));
        history.add(
                new History.Event(
                        History.now(),
                        "received",
                        tenant,
                        offeredBy.id,
                        execution,
                        token,
                        key,
                        task.path("tool").asText(),
                        arguments,
                        0,
                        null));

        boolean late;
        synchronized (random) {
            late = random.nextDouble() < LATE_ACK;
        }
        if (late) {
            history.add(
                    new History.Event(
                            History.now(),
                            "late-ack",
                            tenant,
                            offeredBy.id,
                            execution,
                            token,
                            key,
                            null,
                            null,
                            0,
                            "ack delayed past the offer (injected)"));
            sleep(LATE_ACK_MILLIS);
        }
        int ack = untilAnswered(RelayProtocol.ackPath(token), "");
        history.add(
                new History.Event(
                        History.now(),
                        "acked",
                        tenant,
                        null,
                        execution,
                        token,
                        key,
                        late ? Checker.LATE : null,
                        null,
                        ack,
                        null));
        if (ack != 204) {
            return; // not the current offer: the contract forbids executing it
        }
        holding.add(token);
        boolean stopped = runUnlessCancelled(token, toolLatencyMillis());
        holding.remove(token);
        if (stopped) {
            // Cancelled before the effect: the call did not run, and nobody reads the answer.
            history.connect(tenant, null, 0, "cancelled before effect " + key);
            untilAnswered(
                    RelayProtocol.completePath(token),
                    "{\"error\":{\"code\":-32800,\"message\":\"cancelled\"}}");
            return;
        }
        history.add(
                new History.Event(
                        History.now(),
                        "executed",
                        tenant,
                        offeredBy.id,
                        execution,
                        token,
                        key,
                        task.path("tool").asText(),
                        arguments,
                        0,
                        name));
        int complete =
                untilAnswered(
                        RelayProtocol.completePath(token),
                        "{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"recorded "
                                + arguments.get("node")
                                + "\"}],\"isError\":false}}");
        history.add(
                new History.Event(
                        History.now(),
                        "answered",
                        tenant,
                        null,
                        execution,
                        token,
                        key,
                        null,
                        null,
                        complete,
                        "complete"));
    }

    /// Runs the call for `millis`, stopping early if the server cancels it.
    ///
    /// @return true when cancelled before the call took effect
    private boolean runUnlessCancelled(String token, long millis) {
        long end = System.nanoTime() + millis * 1_000_000;
        while (System.nanoTime() < end) {
            if (cancelled.contains(token)) {
                return true;
            }
            sleep(Math.clamp((end - System.nanoTime()) / 1_000_000, 1, 50));
        }
        return false;
    }

    private String pollBody() {
        ObjectNode body =
                JSON.createObjectNode()
                        .put(RelayProtocol.CATALOG_VERSION, version)
                        .put(RelayProtocol.MAX, 4)
                        .put(RelayProtocol.WAIT_MS, 1500);
        ArrayNode held = body.putArray(RelayProtocol.HOLDING);
        holding.stream().filter(t -> !cancelled.contains(t)).forEach(held::add);
        return body.toString();
    }

    private Cluster.Reply request(
            ServerNode node, String method, String path, String body, Duration timeout) {
        return cluster.relayCall(node, tenant, claim, instance, method, path, body, timeout);
    }

    /// Retries through the load balancer until some node gives a definite answer.
    private int untilAnswered(String path, String body) {
        long backoff = 100;
        while (!closed) {
            ServerNode node = pick();
            Cluster.Reply reply = request(node, "POST", path, body, Duration.ofSeconds(4));
            if (reply.status() > 0 && reply.status() < 500 && !lose(node, path)) {
                return reply.status();
            }
            sleep(backoff);
            backoff = Math.min(backoff * 2, 1000);
        }
        return -1;
    }

    /// Decides whether to drop a response the server already acted on, and records it.
    private boolean lose(ServerNode node, String what) {
        boolean lost;
        synchronized (random) {
            lost = random.nextDouble() < RESPONSE_LOSS;
        }
        if (lost) {
            history.connect(tenant, node.id, -2, "response lost (injected): " + what);
        }
        return lost;
    }

    private ServerNode pick() {
        synchronized (random) {
            return cluster.pick(random);
        }
    }

    private int toolLatencyMillis() {
        synchronized (random) {
            return TOOL_LATENCY_MIN_MILLIS + random.nextInt(TOOL_LATENCY_SPREAD_MILLIS);
        }
    }

    @Override
    public void close() {
        closed = true;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
