package io.hensu.server.multinode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.hensu.mcp.relay.RelayProtocol;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;

/// The MCP server behind a relay image: a Streamable HTTP endpoint in the test's JVM that
/// records every effect, so the checker counts executions where they happen rather than
/// in the relay under test.
///
/// Each relay reaches its own path, `/mcp/{tenant}/{relay}`, which lists only that relay's
/// tools – disjoint catalogs, as the server's routing (S9) needs – and tells the recorder
/// which relay ran a call. A call takes 200 to 1,500 ms, like the test's own relay's: its
/// answer is an SSE stream that carries keep-alive comments until then, so a relay that
/// cancels the request – or dies – closes the stream and the call takes no effect. The
/// effect is recorded as an `executed` event, keyed by the `io.hensu/callKey` the relay
/// must pass in `_meta`; a call without it carries no key and the checker reports it.
///
/// Answers `initialize` as well as the 2026-07-28 revision's sessionless requests, so a
/// relay of either era qualifies.
final class RecordingMcpServer implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LATENCY_MIN_MILLIS = 200;
    private static final int LATENCY_SPREAD_MILLIS = 1300;
    private static final int BEAT_MILLIS = 50;

    private final History history;
    private final Random random;
    private final Map<String, List<String>> tools;
    private final HttpServer server;

    /// @param tools `{tenant}/{relay}` to the tools that relay publishes
    RecordingMcpServer(History history, long seed, Map<String, List<String>> tools)
            throws IOException {
        this.history = history;
        this.random = new Random(seed * 40_503L);
        this.tools = Map.copyOf(tools);
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        server.createContext("/mcp/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String[] path = exchange.getRequestURI().getPath().split("/");
            String relayPath = path.length >= 4 ? path[2] + "/" + path[3] : "";
            List<String> published = tools.get(relayPath);
            if (published == null || !"POST".equals(exchange.getRequestMethod())) {
                respond(exchange, 404, "text/plain", "");
                return;
            }
            JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            String method = request.path("method").asText("");
            JsonNode id = request.get("id");
            switch (method) {
                case "initialize" -> {
                    ObjectNode result = JSON.createObjectNode();
                    result.put(
                            "protocolVersion",
                            request.path("params").path("protocolVersion").asText("2025-06-18"));
                    result.putObject("capabilities").putObject("tools");
                    result.putObject("serverInfo").put("name", "fault-test-recorder");
                    respond(exchange, 200, "application/json", answer(id, result));
                }
                case "tools/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    ArrayNode list = result.putArray("tools");
                    published.forEach(name -> list.add(descriptor(name)));
                    result.putObject("_meta")
                            .putObject("io.modelcontextprotocol/serverInfo")
                            .put("name", "fault-test-recorder");
                    respond(exchange, 200, "application/json", answer(id, result));
                }
                case "tools/call" -> call(exchange, path[2], path[3], id, request.path("params"));
                default -> {
                    if (id == null) {
                        // notifications/initialized, notifications/cancelled: nothing to say
                        respond(exchange, 202, "text/plain", "");
                    } else {
                        ObjectNode error = JSON.createObjectNode().put("jsonrpc", "2.0");
                        error.set("id", id);
                        error.putObject("error").put("code", -32601).put("message", "no " + method);
                        respond(exchange, 200, "application/json", error.toString());
                    }
                }
            }
        }
    }

    /// Runs one call: the effect happens only if the stream is still open when the call's
    /// time is up.
    private void call(
            HttpExchange exchange, String tenant, String relay, JsonNode id, JsonNode params)
            throws IOException {
        Map<String, Object> arguments = new LinkedHashMap<>();
        params.path("arguments")
                .properties()
                .forEach(f -> arguments.put(f.getKey(), f.getValue().asText()));
        JsonNode key = params.path("_meta").path(RelayProtocol.CALL_KEY_META);
        String callKey = key.isTextual() ? key.asText() : null;
        String tool = params.path("name").asText();
        String execution = String.valueOf(arguments.get("exec"));
        long latency;
        synchronized (random) {
            latency = LATENCY_MIN_MILLIS + random.nextInt(LATENCY_SPREAD_MILLIS);
        }

        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        long end = System.nanoTime() + latency * 1_000_000;
        try {
            while (System.nanoTime() < end) {
                out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                // The pause paces the beats: a failed write is the only sign HttpServer gives
                // that the relay closed the stream, so there is no condition to wait on.
                //noinspection BusyWait
                Thread.sleep(Math.clamp((end - System.nanoTime()) / 1_000_000, 1, BEAT_MILLIS));
            }
        } catch (IOException e) {
            history.connect(
                    tenant, null, 0, "cancelled at the MCP server before effect " + callKey);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        history.add(
                new History.Event(
                        History.now(),
                        "executed",
                        tenant,
                        null,
                        execution,
                        null,
                        callKey,
                        tool,
                        arguments,
                        0,
                        relay));
        ObjectNode result = JSON.createObjectNode().put("isError", false);
        result.putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "recorded " + arguments.get("node"));
        try {
            out.write(
                    ("event: message\ndata: " + answer(id, result) + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (IOException e) {
            history.connect(tenant, null, 0, "answer lost after effect " + callKey);
        }
    }

    private static ObjectNode descriptor(String name) {
        ObjectNode tool =
                JSON.createObjectNode()
                        .put("name", name)
                        .put("description", "Records one workflow step");
        ObjectNode schema = tool.putObject("inputSchema").put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("exec").put("type", "string");
        properties.putObject("node").put("type", "string");
        schema.putArray("required").add("exec").add("node");
        return tool;
    }

    private static String answer(JsonNode id, JsonNode result) {
        ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0");
        message.set("id", id);
        message.set("result", result);
        return message.toString();
    }

    private static void respond(HttpExchange exchange, int status, String type, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
