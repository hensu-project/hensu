package io.hensu.server.multinode.brokenrelay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/// A relay that breaks the pull protocol's one rule: it runs a call *before* acknowledging
/// it, and drops the result when the acknowledgement is refused.
///
/// Everything else it does correctly – it publishes, polls, completes – so the only reason
/// it can fail the fault-injection test's clean expectation is the broken rule: an offer
/// whose response was lost, or whose acknowledgement came too late, is offered again and
/// runs twice. It exists to show the conformance check has teeth, and never ships.
///
/// It reads what every relay image is given – `HENSU_SERVER_URL`, `HENSU_RELAY_TOKEN`,
/// `HENSU_FAULT_TEST_MCP_URL` – and is compiled against the JDK and Jackson alone, in a
/// source set of its own, so nothing a supported relay is built from can reach it.
// Every sleep in a loop here is a retry delay against a process outside this JVM – the
// recording MCP server, or a server node behind the fault proxy – which has no way to signal
// readiness, so there is no condition to wait on instead.
@SuppressWarnings("BusyWait")
public final class BrokenRelay {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
    private static final String INSTANCE = UUID.randomUUID().toString();
    private static final String CATALOG_VERSION = "broken-relay-v1";
    private static final String POLL =
            JSON.createObjectNode()
                    .put("catalogVersion", CATALOG_VERSION)
                    .put("max", 4)
                    .put("waitMs", 1500)
                    .set("holding", JSON.createArrayNode())
                    .toString();
    private static final AtomicLong IDS = new AtomicLong();

    private static String server;
    private static String token;
    private static String mcp;
    private static String version;
    private static JsonNode tools;

    private BrokenRelay() {}

    static void main() throws Exception {
        server = System.getenv("HENSU_SERVER_URL");
        token = System.getenv("HENSU_RELAY_TOKEN");
        mcp = System.getenv("HENSU_FAULT_TEST_MCP_URL");
        version = System.getenv().getOrDefault("FAULT_TEST_RELAY_VERSION", "0.1.0");
        while (tools == null) {
            try {
                JsonNode listed =
                        mcpRequest("tools/list", null, JSON.createObjectNode())
                                .path("result")
                                .path("tools");
                if (listed.isArray()) {
                    tools = listed;
                    continue;
                }
            } catch (IOException | RuntimeException e) {
                // the recording MCP server is not up yet
            }
            Thread.sleep(500);
        }
        publish();
        List<Thread> pollers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            pollers.add(Thread.ofVirtual().start(BrokenRelay::poll));
        }
        for (Thread poller : pollers) {
            poller.join();
        }
    }

    private static void publish() throws InterruptedException {
        ObjectNode catalog = JSON.createObjectNode().put("version", CATALOG_VERSION);
        catalog.set("tools", tools);
        while (relayRequest("PUT", "/mcp/v1/catalog", catalog.toString()).status() != 204) {
            Thread.sleep(200);
        }
    }

    private static void poll() {
        while (true) {
            try {
                Answer answer = relayRequest("POST", "/mcp/v1/poll", POLL);
                if (answer.status() == 409) {
                    publish();
                    continue;
                }
                if (answer.status() != 200) {
                    Thread.sleep(200);
                    continue;
                }
                for (JsonNode task : JSON.readTree(answer.body()).path("tasks")) {
                    Thread.ofVirtual().start(() -> handle(task));
                }
            } catch (InterruptedException e) {
                return;
            } catch (IOException | RuntimeException e) {
                // keep polling
            }
        }
    }

    private static void handle(JsonNode task) {
        String offer = task.path("token").asText();
        String tool = task.path("tool").asText();
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.set("arguments", task.get("arguments"));
        params.putObject("_meta").set("io.hensu/callKey", task.get("key"));
        try {
            // The defect: the call runs before the server has said this offer is current.
            mcpRequest("tools/call", tool, params);
            int ack = untilAnswered("/mcp/v1/tasks/" + offer + "/ack", "");
            if (ack == 204) {
                untilAnswered(
                        "/mcp/v1/tasks/" + offer + "/complete",
                        "{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"done\"}],"
                                + "\"isError\":false}}");
            }
        } catch (IOException | InterruptedException | RuntimeException e) {
            // the offer lapses
        }
    }

    private static int untilAnswered(String path, String body) throws InterruptedException {
        for (int attempt = 0; attempt < 20; attempt++) {
            int status = relayRequest("POST", path, body).status();
            if (status > 0 && status < 500) {
                return status;
            }
            Thread.sleep(200);
        }
        return -1;
    }

    private static Answer relayRequest(String method, String path, String body)
            throws InterruptedException {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(server + path))
                        .timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .header("Hensu-Relay-Version", version)
                        .header("Hensu-Relay-Instance", INSTANCE)
                        .method(method, HttpRequest.BodyPublishers.ofString(body))
                        .build();
        try {
            HttpResponse<String> response =
                    HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.body());
        } catch (IOException e) {
            return new Answer(-1, "");
        }
    }

    /// Sends one MCP request of the 2026-07-28 revision and returns its JSON-RPC answer,
    /// read from a plain JSON body or from the last SSE `data:` line.
    private static JsonNode mcpRequest(String method, String name, ObjectNode params)
            throws IOException, InterruptedException {
        ObjectNode message =
                JSON.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("id", String.valueOf(IDS.incrementAndGet()))
                        .put("method", method);
        message.set("params", params);
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(mcp))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .header("MCP-Protocol-Version", "2026-07-28")
                        .header("Mcp-Method", method)
                        .POST(HttpRequest.BodyPublishers.ofString(message.toString()));
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        String body = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
        String json = body;
        for (String line : body.split("\n")) {
            if (line.startsWith("data:")) {
                json = line.substring("data:".length()).strip();
            }
        }
        return JSON.readTree(json);
    }

    /// A relay endpoint's answer; status `-1` when no node answered.
    private record Answer(int status, String body) {}
}
