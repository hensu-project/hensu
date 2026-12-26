package io.hensu.relay.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.mcp.FakeMcpServer;
import io.hensu.relay.ScriptedServerAccess;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/// Boots the relay application against a scripted server and a stdio MCP server
/// declared in a real `relay.yaml`, and reads its probe and metrics as an orchestrator
/// and a scraper would.
@QuarkusTest
@QuarkusTestResource(RelayRuntimeTest.Environment.class)
@Timeout(60)
class RelayRuntimeTest {

    /// Starts the scripted server and writes `relay.yaml` before the application boots.
    public static class Environment implements QuarkusTestResourceLifecycleManager {

        private ScriptedServerAccess server;

        @Override
        public Map<String, String> start() {
            try {
                server = ScriptedServerAccess.start();
                Path dir = Files.createTempDirectory("hensu-relay-runtime-test");
                Path java = Path.of(System.getProperty("java.home"), "bin", "java");
                Files.writeString(
                        dir.resolve("relay.yaml"),
                        """
                        servers:
                          fixture:
                            command: ["%s", "-cp", "%s", "%s"]
                            prefix: "fx_"
                        """
                                .formatted(
                                        java,
                                        System.getProperty("java.class.path"),
                                        FakeMcpServer.class.getName()));
                return Map.of(
                        "hensu.relay.server-url", server.uri().toString(),
                        "hensu.relay.config", dir.resolve("relay.yaml").toString(),
                        "hensu.relay.workdir", dir.toString(),
                        "hensu.relay.poll-wait", "1s");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void stop() {
            if (server != null) {
                server.close();
            }
        }
    }

    @TestHTTPResource("/")
    URI base;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void shouldReportReadyAndPublishMetricsOnceItsCatalogIsLiveAndPolled() throws Exception {
        HttpResponse<String> ready = awaitReady();

        assertThat(ready.body()).contains("\"hensu-relay\"", "\"UP\"");
        String metrics = get("/q/metrics").body();
        assertThat(metrics).contains("hensu_relay_catalog_tools 1.0");
        assertThat(metrics).contains("hensu_relay_polls_seconds_count{result=\"success\"}");
        assertThat(metrics).containsPattern("hensu_relay_catalog_info\\{version=\"[0-9a-f]{64}\"}");
        assertThat(metrics).contains("hensu_relay_server_connected{server=\"fixture\"} 1.0");
        HttpResponse<String> live = get("/q/health/live");
        assertThat(live.statusCode()).as(live.body()).isEqualTo(200);
        assertThat(live.body()).contains("\"hensu-relay\"", "\"UP\"");
    }

    // The readiness endpoint cannot signal a change, so re-reading it is the wait.
    @SuppressWarnings("BusyWait")
    private HttpResponse<String> awaitReady() throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        HttpResponse<String> response = get("/q/health/ready");
        while (response.statusCode() != 200 && System.nanoTime() < end) {
            Thread.sleep(200);
            response = get("/q/health/ready");
        }
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder(base.resolve(path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
