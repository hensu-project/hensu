package io.hensu.relay.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.StreamableHttpMcpConnection;
import io.hensu.mcp.config.McpConfig;
import io.hensu.relay.AuditLine;
import io.hensu.relay.Relay;
import io.hensu.relay.RelayObserver;
import io.hensu.relay.RelaySettings;
import io.hensu.relay.RelayToken;
import io.hensu.relay.SecretResolver;
import io.hensu.relay.ServerConnector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/// A workflow on a real server calls a stock MCP server through the relay, with
/// configuration only: the reference `everything` server once over Streamable HTTP, in its
/// own container, and once over stdio, launched by the relay.
///
/// The server is this build's, run as a process in the `inmem` profile, which needs no
/// database. The packaged server keeps JWT verification on, so the test signs its own
/// tokens: the API calls carry an API token and the relay a relay token naming it `e2e`.
/// The agent is a stub that calls one tool per node; the run completes only if both calls
/// are offered to the relay, executed against `everything` and completed.
@Timeout(value = 10, unit = java.util.concurrent.TimeUnit.MINUTES)
class RelayEndToEndTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REVISION = "2026-07-28";

    @TempDir Path dir;

    private final List<AutoCloseable> cleanup = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private Tokens tokens;
    private String apiToken;

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable closeable : cleanup.reversed()) {
            closeable.close();
        }
    }

    @Test
    void shouldRunAWorkflowWhoseToolsAreAStockServerOverHttpAndOverStdio() throws Exception {
        tokens = new Tokens();
        apiToken = tokens.api();
        String image = everythingImage();
        GenericContainer<?> everything =
                owned(new GenericContainer<>(image))
                        .withCommand("streamableHttp")
                        .withExposedPorts(3001)
                        .waitingFor(Wait.forListeningPort());
        everything.start();
        URI server = startServer();
        String stdioName = "hensu-relay-e2e-" + UUID.randomUUID();
        cleanup.add(() -> new ProcessBuilder("docker", "rm", "-f", stdioName).start().waitFor());

        List<McpServerSpec> servers =
                McpConfig.parse(
                        """
                        servers:
                          everything:
                            url: "http://localhost:%d/mcp"
                            prefix: "everything_"
                            tools:
                              allow: [echo]
                          stdio:
                            command: ["docker", "run", "--rm", "-i", "--name", "%s", "%s", "stdio"]
                            prefix: "stdio_"
                            startup: 120000
                            env:
                        %s
                        """
                                .formatted(
                                        everything.getMappedPort(3001),
                                        stdioName,
                                        image,
                                        dockerEnvironment()),
                        dir,
                        McpConfig.Dialect.RELAY);
        ByteArrayOutputStream audit = new ByteArrayOutputStream();
        Relay relay =
                new Relay(
                        new RelaySettings(
                                server,
                                System.getProperty("relayEndToEnd.version"),
                                "e2e-" + UUID.randomUUID(),
                                2,
                                Duration.ofSeconds(5),
                                Duration.ofSeconds(10),
                                8,
                                Duration.ofMinutes(5),
                                Duration.ofDays(7),
                                false),
                        servers,
                        ServerConnector.standard(
                                dir,
                                System.getenv(),
                                new SecretResolver(System.getenv(), null),
                                Set.of("localhost"),
                                StreamableHttpMcpConnection.defaultClient()),
                        RelayToken.of(tokens.relay()),
                        RelayObserver.NONE,
                        new PrintStream(audit, true, StandardCharsets.UTF_8),
                        http);
        cleanup.add(relay);
        relay.start();
        poll(
                Duration.ofMinutes(3),
                () -> relay.readiness().ready(),
                () -> "Relay not ready: " + relay.readiness().reasons());

        String execution;
        try {
            execution = run(server);
        } finally {
            Files.write(reports().resolve("relay-audit.jsonl"), audit.toByteArray());
        }

        List<JsonNode> calls =
                audit.toString(StandardCharsets.UTF_8)
                        .lines()
                        .filter(line -> line.contains(AuditLine.EVENT))
                        .map(RelayEndToEndTest::json)
                        .toList();
        assertThat(calls)
                .extracting(c -> c.path("tool").asText() + "@" + c.path("server").asText())
                .containsExactlyInAnyOrder("everything_echo@everything", "stdio_echo@stdio");
        assertThat(calls)
                .allSatisfy(
                        c -> {
                            assertThat(c.path("status").asText()).isEqualTo("SUCCESS");
                            assertThat(c.path("delivered").asText()).isEqualTo("yes");
                            assertThat(c.path("key").asText()).startsWith(execution + "/");
                        });
    }

    // ---------------------------------------------------------------- server

    private URI startServer() throws Exception {
        Path stubs = Files.createDirectories(dir.resolve("stubs/relay-e2e"));
        Files.writeString(
                stubs.resolve("n1.txt"),
                "[TOOL_CALL] everything_echo message=over-http\n---TURN---\nn1 done\n");
        Files.writeString(
                stubs.resolve("n2.txt"),
                "[TOOL_CALL] stdio_echo message=over-stdio\n---TURN---\nn2 done\n");
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Path log = reports().resolve("server.log");
        Path serverDir = Path.of(System.getProperty("relayEndToEnd.serverDir"));
        ProcessBuilder builder =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "--enable-preview",
                                "--enable-native-access=ALL-UNNAMED",
                                "--add-opens",
                                "java.base/java.lang=ALL-UNNAMED",
                                "-jar",
                                serverDir.resolve("quarkus-run.jar").toString())
                        .redirectErrorStream(true)
                        .redirectOutput(log.toFile());
        builder.environment().put("QUARKUS_PROFILE", "inmem");
        builder.environment().put("QUARKUS_HTTP_PORT", String.valueOf(port));
        builder.environment().put("HENSU_STUB_ENABLED", "true");
        builder.environment().put("HENSU_STUB_DIRECTORY", dir.resolve("stubs").toString());
        builder.environment().put("HENSU_JWT_PUBLIC_KEY", tokens.writePublicKey(dir).toString());
        Process process = builder.start();
        cleanup.add(
                () -> {
                    process.destroy();
                    process.waitFor();
                });
        URI base = URI.create("http://localhost:" + port);
        poll(
                Duration.ofSeconds(90),
                () -> !process.isAlive() || ready(base),
                () -> "The server did not start within 90 s:\n" + Files.readString(log));
        if (!process.isAlive()) {
            throw new IllegalStateException("The server exited:\n" + Files.readString(log));
        }
        return base;
    }

    private boolean ready(URI base) {
        try {
            return http.send(
                                    HttpRequest.newBuilder(base.resolve("/q/health/ready")).build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode()
                    == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private String run(URI server) throws Exception {
        String workflow =
                """
                {"id":"relay-e2e","version":"1.0.0","startNode":"n1",
                 "agents":{"worker":{"id":"worker","role":"worker","model":"stub",
                   "tools":["everything_echo","stdio_echo"]}},
                 "nodes":{
                   "n1":{"id":"n1","nodeType":"STANDARD","agentId":"worker","prompt":"Echo over HTTP",
                     "transitionRules":[{"type":"success","targetNode":"n2"}]},
                   "n2":{"id":"n2","nodeType":"STANDARD","agentId":"worker","prompt":"Echo over stdio",
                     "transitionRules":[{"type":"success","targetNode":"done"}]},
                   "done":{"id":"done","nodeType":"END","status":"SUCCESS"}}}
                """;
        HttpResponse<String> pushed = post(server, "/api/v1/workflows", workflow);
        assertThat(pushed.statusCode()).as(pushed.body()).isBetween(200, 299);
        HttpResponse<String> started =
                post(
                        server,
                        "/api/v1/executions",
                        "{\"workflowId\":\"relay-e2e\",\"context\":{\"stub_scenario\":\"relay-e2e\"}}");
        assertThat(started.statusCode()).as(started.body()).isEqualTo(202);
        String execution = json(started.body()).path("executionId").asText();
        // The status endpoint reports every execution that has not completed as PAUSED,
        // a running one included, so only COMPLETED ends the wait early.
        poll(
                Duration.ofMinutes(3),
                () -> "COMPLETED".equals(status(server, execution)),
                () ->
                        "Execution "
                                + execution
                                + " not COMPLETED within 3 min, last status "
                                + status(server, execution));
        return execution;
    }

    private String status(URI server, String execution) throws Exception {
        HttpResponse<String> response =
                http.send(
                        HttpRequest.newBuilder(server.resolve("/api/v1/executions/" + execution))
                                .header("Authorization", "Bearer " + apiToken)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        return json(response.body()).path("status").asText();
    }

    private HttpResponse<String> post(URI server, String path, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder(server.resolve(path))
                        .header("Authorization", "Bearer " + apiToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // ---------------------------------------------------------------- support

    /// Where the server's log and the relay's audit lines are kept after the run.
    private static Path reports() throws IOException {
        return Files.createDirectories(Path.of(System.getProperty("relayEndToEnd.reportDir")));
    }

    /// Re-checks `condition` every 250 ms until it holds, and fails with `failure`'s text
    /// once `timeout` has passed.
    ///
    /// Every state waited on here belongs to something that cannot signal a change – the
    /// server process's health endpoint, an execution's status over the API, the relay's
    /// readiness snapshot – so re-reading it is the wait.
    @SuppressWarnings("BusyWait")
    private static void poll(Duration timeout, Check condition, Callable<String> failure)
            throws Exception {
        long end = System.nanoTime() + timeout.toNanos();
        while (!condition.holds()) {
            if (System.nanoTime() > end) {
                throw new IllegalStateException(failure.call());
            }
            Thread.sleep(250);
        }
    }

    @FunctionalInterface
    private interface Check {
        boolean holds() throws Exception;
    }

    /// The reference server at the release that speaks {@value #REVISION}, built from the
    /// pinned package lock the hensu-mcp revision suite uses.
    private static String everythingImage() {
        Path context = Path.of(System.getProperty("relayEndToEnd.everythingContext"));
        Path versions = context.resolve(REVISION);
        return new ImageFromDockerfile("hensu-mcp-revision/everything:" + REVISION, false)
                .withFileFromPath("Dockerfile", context.resolve("Dockerfile"))
                .withFileFromPath("package.json", versions.resolve("package.json"))
                .withFileFromPath("package-lock.json", versions.resolve("package-lock.json"))
                .get();
    }

    /// The `env:` block the stdio server needs to run the Docker CLI, which the hermetic
    /// environment would otherwise leave out.
    private static String dockerEnvironment() {
        return Stream.of("HOME", "DOCKER_HOST", "DOCKER_CONFIG")
                .filter(key -> System.getenv(key) != null)
                .map(key -> "      " + key + ": \"" + System.getenv(key) + "\"")
                .collect(Collectors.joining("\n"));
    }

    private <T extends AutoCloseable> T owned(T closeable) {
        cleanup.add(closeable);
        return closeable;
    }

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (IOException e) {
            throw new IllegalStateException(text, e);
        }
    }
}
