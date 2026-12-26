package io.hensu.relay;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.hensu.mcp.relay.RelayProtocol;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/// A Hensu server's relay endpoints with scripted answers, for testing the relay against
/// what actually crosses the wire.
///
/// Each endpoint answers from its script in order, then with its default: publish `204`,
/// poll `200` with nothing after a short wait, ack `204` with a 10 s budget, complete
/// `204`. Every request is recorded.
final class ScriptedServer implements AutoCloseable {

    enum Kind {
        PUBLISH,
        POLL,
        ACK,
        COMPLETE
    }

    record Request(Kind kind, String path, Map<String, String> headers, String body, long atNanos) {

        String authorization() {
            return headers.get("authorization");
        }

        String token() {
            String[] parts = path.split("/");
            return parts[parts.length - 2];
        }
    }

    record Reply(int status, Map<String, String> headers, String body, Duration delay) {

        static Reply status(int status) {
            return new Reply(status, Map.of(), "", Duration.ZERO);
        }

        static Reply json(int status, String body) {
            return new Reply(status, Map.of(), body, Duration.ZERO);
        }

        Reply header(String name, String value) {
            Map<String, String> next = new LinkedHashMap<>(headers);
            next.put(name, value);
            return new Reply(status, next, body, delay);
        }

        Reply after(Duration wait) {
            return new Reply(status, headers, body, wait);
        }
    }

    static final String NOTHING = "{\"tasks\":[],\"cancel\":[]}";

    private final HttpServer server;
    private final Map<Kind, Deque<Reply>> scripts = new EnumMap<>(Kind.class);
    private final Map<Kind, Reply> defaults = new EnumMap<>(Kind.class);
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    private ScriptedServer(HttpServer server) {
        this.server = server;
        for (Kind kind : Kind.values()) {
            scripts.put(kind, new ArrayDeque<>());
        }
        defaults.put(Kind.PUBLISH, Reply.status(204));
        defaults.put(Kind.POLL, Reply.json(200, NOTHING).after(Duration.ofMillis(50)));
        defaults.put(Kind.ACK, Reply.status(204).header(RelayProtocol.CALL_BUDGET_HEADER, "10000"));
        defaults.put(Kind.COMPLETE, Reply.status(204));
    }

    static ScriptedServer start() throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ScriptedServer scripted = new ScriptedServer(http);
        http.createContext("/", scripted::handle);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.start();
        return scripted;
    }

    URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /// Queues answers, used in order before the default.
    void script(Kind kind, Reply... replies) {
        synchronized (scripts) {
            scripts.get(kind).addAll(List.of(replies));
        }
    }

    /// Replaces the answer given once the script is used up.
    void otherwise(Kind kind, Reply reply) {
        synchronized (scripts) {
            defaults.put(kind, reply);
        }
    }

    List<Request> requests(Kind kind) {
        return requests.stream().filter(r -> r.kind() == kind).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            Kind kind =
                    path.equals(RelayProtocol.CATALOG_PATH)
                            ? Kind.PUBLISH
                            : path.equals(RelayProtocol.POLL_PATH)
                                    ? Kind.POLL
                                    : path.endsWith("/ack") ? Kind.ACK : Kind.COMPLETE;
            Map<String, String> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders()
                    .forEach(
                            (name, values) ->
                                    headers.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
            String body =
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new Request(kind, path, Map.copyOf(headers), body, System.nanoTime()));
            Reply reply;
            synchronized (scripts) {
                Reply scripted = scripts.get(kind).poll();
                reply = scripted != null ? scripted : defaults.get(kind);
            }
            if (reply.delay().isPositive()) {
                try {
                    Thread.sleep(reply.delay());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            reply.headers()
                    .forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 0) {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
