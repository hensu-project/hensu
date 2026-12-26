package io.hensu.relay;

import static io.hensu.relay.TaskRunnerTest.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.hensu.core.execution.action.SandboxPolicy;
import io.hensu.mcp.CallControl;
import io.hensu.mcp.FakeMcpServer;
import io.hensu.mcp.McpConnection;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.StdioMcpConnection;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/// Runs the fleet against real stdio server processes, because what it supervises is a
/// process: one that exits, one that announces a change, one that must die with the relay.
@Timeout(90)
class ServerFleetTest {

    @TempDir Path workdir;

    private final AtomicInteger changes = new AtomicInteger();
    private ServerFleet fleet;

    @AfterEach
    void tearDown() {
        if (fleet != null) {
            fleet.close();
        }
    }

    private void start(McpServerSpec spec) {
        fleet =
                new ServerFleet(
                        List.of(spec),
                        s ->
                                StdioMcpConnection.open(
                                        (McpServerSpec.Stdio) s,
                                        workdir,
                                        UnaryOperator.identity(),
                                        System.getenv()),
                        changes::incrementAndGet,
                        RelayObserver.NONE,
                        Duration.ofMillis(100));
        fleet.start();
    }

    @Test
    void shouldRestartAStdioServerThatExits() throws Exception {
        start(fixture("--exit-on", "tools/call"));
        await(() -> fleet.routes().size() == 1);
        McpConnection first = fleet.routes().getFirst().connection();

        assertThatThrownBy(() -> first.callTool("echo", Map.of("message", "x"), CallControl.none()))
                .isInstanceOf(McpException.class);

        await(() -> fleet.routes().size() == 1 && fleet.routes().getFirst().connection() != first);
        assertThat(fleet.routes().getFirst().connection().listTools()).isNotEmpty();
        // connected, lost, connected again
        assertThat(changes.get()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void shouldReportAServerAnnouncingAChangedToolList() throws Exception {
        start(fixture());
        await(() -> fleet.routes().size() == 1);
        McpConnection connection = fleet.routes().getFirst().connection();
        int before = changes.get();

        connection.callTool("announce", Map.of("message", "x"), CallControl.none());

        await(() -> changes.get() > before);
        // Losing the server runs the same listener; only an unchanged, live route shows
        // the change came from the announcement.
        assertThat(fleet.routes())
                .singleElement()
                .extracting(RelayRoute::connection)
                .isSameAs(connection);
        assertThat(connection.isConnected()).isTrue();
    }

    @Test
    void shouldStopEveryServerWhenClosed() throws Exception {
        start(fixture());
        await(() -> fleet.routes().size() == 1);
        McpConnection connection = fleet.routes().getFirst().connection();

        fleet.close();

        assertThat(connection.isConnected()).isFalse();
        assertThat(fleet.routes()).isEmpty();
    }

    @Test
    void shouldReconnectARouteTheCatalogReportsFailed() throws Exception {
        start(fixture());
        await(() -> fleet.routes().size() == 1);
        RelayRoute route = fleet.routes().getFirst();

        fleet.markFailed(route, "tools/list timed out");

        await(
                () ->
                        fleet.routes().size() == 1
                                && fleet.routes().getFirst().connection() != route.connection());
        assertThat(route.connection().isConnected()).isFalse();
    }

    private static McpServerSpec.Stdio fixture(String... args) {
        List<String> argv = new ArrayList<>();
        argv.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        argv.add("-cp");
        argv.add(System.getProperty("java.class.path"));
        argv.add(FakeMcpServer.class.getName());
        argv.addAll(List.of(args));
        return new McpServerSpec.Stdio(
                "fixture",
                "",
                McpServerSpec.ToolFilter.ALL,
                argv,
                Map.of(),
                SandboxPolicy.restrictive(),
                30_000,
                10_000,
                false,
                false);
    }
}
