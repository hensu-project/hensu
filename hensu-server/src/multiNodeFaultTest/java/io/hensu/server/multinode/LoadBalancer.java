package io.hensu.server.multinode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.hensu.mcp.relay.RelayProtocol;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/// The load balancer a relay image reaches the server nodes through: an HTTP proxy in the
/// test's JVM, published to containers as `host.testcontainers.internal`.
///
/// It routes each request on its own, like {@link Cluster#pick}, and does to a relay image
/// what {@link PullRelay} does to itself: a share of responses is dropped after the node
/// processed the request – the relay sees a `502` – and a share of acknowledgements is
/// held past the offer's lapse before it is forwarded, which the server must refuse.
///
/// Every relay request and the node's answer go into the history, attributed to the relay
/// process by its token's subject, so the checker judges the relay by what crossed the
/// wire rather than by anything the relay reports about itself: offers as `received`,
/// acknowledgements as `acked`, completions as `answered`.
final class LoadBalancer implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double RESPONSE_LOSS = 0.05;
    private static final double LATE_ACK = 0.03;
    /// Longer than the configured ack deadline (2 s) plus one deadline sweep (1 s).
    private static final long LATE_ACK_MILLIS = 3500;
    private static final Duration FORWARD_TIMEOUT = Duration.ofSeconds(10);
    private static final List<String> FORWARDED =
            List.of(
                    "Authorization",
                    "Content-Type",
                    "Accept",
                    RelayProtocol.VERSION_HEADER,
                    RelayProtocol.INSTANCE_HEADER);
    private static final List<String> RETURNED =
            List.of("Content-Type", "Retry-After", RelayProtocol.CALL_BUDGET_HEADER);

    /// Who sent a request, from its token's claims.
    private record Caller(String tenant, String process) {}

    /// What an offer was, so later requests about its token can name the call.
    private record Offered(String execution, String key) {}

    private final Cluster cluster;
    private final History history;
    private final Random random;
    private final HttpServer server;
    private final Map<String, Offered> offers = new ConcurrentHashMap<>();
    /// Processes that have had a poll answered `200`; guarded by itself, and notified when
    /// one joins.
    private final Set<String> polling = new HashSet<>();

    LoadBalancer(Cluster cluster, History history, long seed) throws IOException {
        this.cluster = cluster;
        this.history = history;
        this.random = new Random(seed * 2_654_435_761L);
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    /// Waits until every process has had a poll answered `200`, which takes a published
    /// catalog.
    ///
    /// @return false when the timeout passed first
    boolean awaitPolling(Collection<String> processes, Duration timeout)
            throws InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        synchronized (polling) {
            while (!polling.containsAll(processes)) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(polling, left);
            }
            return true;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            byte[] body = exchange.getRequestBody().readAllBytes();
            Caller caller = caller(exchange.getRequestHeaders().getFirst("Authorization"));
            boolean ack = path.endsWith("/ack");
            String token = path.startsWith(RelayProtocol.TASKS_PATH) ? token(path) : null;

            boolean held = ack && roll(LATE_ACK);
            if (held) {
                Offered offered = offers.get(token);
                history.add(
                        new History.Event(
                                History.now(),
                                "late-ack",
                                caller.tenant(),
                                null,
                                offered == null ? null : offered.execution(),
                                token,
                                offered == null ? null : offered.key(),
                                null,
                                null,
                                0,
                                "ack held past the offer by the load balancer (injected)"));
                sleep();
            }

            ServerNode node;
            synchronized (random) {
                node = cluster.pick(random);
            }
            HttpRequest.Builder forward =
                    HttpRequest.newBuilder(node.base().resolve(path))
                            .timeout(FORWARD_TIMEOUT)
                            .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            for (String header : FORWARDED) {
                String value = exchange.getRequestHeaders().getFirst(header);
                if (value != null) {
                    forward.header(header, value);
                }
            }
            HttpResponse<byte[]> answer;
            try {
                answer =
                        cluster.http.send(forward.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (IOException e) {
                history.connect(caller.tenant(), node.id, -1, "relay request failed: " + path);
                respond(exchange, 502, Map.of(), new byte[0]);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                respond(exchange, 502, Map.of(), new byte[0]);
                return;
            }

            record(caller, node, path, token, held, answer);
            if (answer.statusCode() / 100 == 2 && roll(RESPONSE_LOSS)) {
                history.connect(caller.tenant(), node.id, -2, "response lost (injected): " + path);
                respond(exchange, 502, Map.of(), new byte[0]);
                return;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            for (String header : RETURNED) {
                answer.headers().firstValue(header).ifPresent(v -> headers.put(header, v));
            }
            respond(exchange, answer.statusCode(), headers, answer.body());
        }
    }

    /// Records the node's answer to one relay request, whether or not the relay gets it.
    private void record(
            Caller caller,
            ServerNode node,
            String path,
            String token,
            boolean held,
            HttpResponse<byte[]> answer) {
        int status = answer.statusCode();
        if (path.equals(RelayProtocol.POLL_PATH)) {
            if (status == 200) {
                synchronized (polling) {
                    if (polling.add(caller.process())) {
                        polling.notifyAll();
                    }
                }
                received(caller, node, answer.body());
            } else {
                history.connect(caller.tenant(), node.id, status, "poll " + caller.process());
            }
        } else if (path.equals(RelayProtocol.CATALOG_PATH)) {
            history.connect(caller.tenant(), node.id, status, "catalog " + caller.process());
        } else if (token != null) {
            Offered offered = offers.get(token);
            history.add(
                    new History.Event(
                            History.now(),
                            path.endsWith("/ack") ? "acked" : "answered",
                            caller.tenant(),
                            node.id,
                            offered == null ? null : offered.execution(),
                            token,
                            offered == null ? null : offered.key(),
                            held ? Checker.LATE : null,
                            null,
                            status,
                            path.endsWith("/ack") ? caller.process() : "complete"));
        }
    }

    private void received(Caller caller, ServerNode node, byte[] body) {
        JsonNode answer;
        try {
            answer = JSON.readTree(body);
        } catch (IOException e) {
            history.connect(caller.tenant(), node.id, -1, "unreadable poll response");
            return;
        }
        for (JsonNode task : answer.path(RelayProtocol.TASKS)) {
            Map<String, Object> arguments = new LinkedHashMap<>();
            task.path(RelayProtocol.ARGUMENTS)
                    .properties()
                    .forEach(f -> arguments.put(f.getKey(), f.getValue().asText()));
            String token = task.path(RelayProtocol.TOKEN).asText();
            String execution = String.valueOf(arguments.get("exec"));
            String key = task.path(RelayProtocol.KEY).asText();
            offers.put(token, new Offered(execution, key));
            history.add(
                    new History.Event(
                            History.now(),
                            "received",
                            caller.tenant(),
                            node.id,
                            execution,
                            token,
                            key,
                            task.path(RelayProtocol.TOOL).asText(),
                            arguments,
                            0,
                            caller.process()));
        }
    }

    /// Reads tenant and subject from the token without verifying it: the node verifies.
    private static Caller caller(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return new Caller(null, "anonymous");
        }
        String[] parts = authorization.substring("Bearer ".length()).split("\\.");
        try {
            JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
            return new Caller(
                    claims.path("tenant_id").asText(null), claims.path("sub").asText("anonymous"));
        } catch (IOException | RuntimeException e) {
            return new Caller(null, "anonymous");
        }
    }

    private static String token(String path) {
        String[] parts = path.split("/");
        return parts[parts.length - 2];
    }

    private boolean roll(double share) {
        synchronized (random) {
            return random.nextDouble() < share;
        }
    }

    private static void respond(
            HttpExchange exchange, int status, Map<String, String> headers, byte[] body)
            throws IOException {
        headers.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(LoadBalancer.LATE_ACK_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
