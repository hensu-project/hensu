package io.hensu.relay;

import static io.hensu.relay.RelayTokenTest.jwt;
import static io.hensu.relay.TaskRunnerTest.await;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.relay.ScriptedServer.Kind;
import io.hensu.relay.ScriptedServer.Reply;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class RelayTest {

    private static final McpServerSpec CRM = McpServerSpec.Stdio.of("crm", List.of("unused"));

    @TempDir Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ByteArrayOutputStream audit = new ByteArrayOutputStream();
    private ScriptedServer server;
    private RelayToken token = RelayToken.none();
    private Relay relay;

    @BeforeEach
    void setUp() throws Exception {
        server = ScriptedServer.start();
    }

    @AfterEach
    void tearDown() {
        if (relay != null) {
            relay.close();
        }
        server.close();
    }

    /// Starts the relay under test into {@link #relay}, which {@link #tearDown()} closes.
    private void startRelay(ServerConnector connector, McpServerSpec... servers) {
        startRelay(8, connector, servers);
    }

    private void startRelay(int maxCalls, ServerConnector connector, McpServerSpec... servers) {
        RelaySettings settings =
                new RelaySettings(
                        server.uri(),
                        "0.1.0",
                        "instance-" + UUID.randomUUID(),
                        1,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(2),
                        maxCalls,
                        Duration.ofMinutes(5),
                        Duration.ofDays(7),
                        false);
        relay =
                new Relay(
                        settings,
                        List.of(servers),
                        connector,
                        token,
                        RelayObserver.NONE,
                        new PrintStream(audit, true, StandardCharsets.UTF_8),
                        HttpClient.newHttpClient());
        relay.start();
    }

    @Test
    void shouldPublishItsCatalogThenPollNamingThatVersionAndBecomeReady() throws Exception {
        FakeConnection crm = new FakeConnection(List.of("lookup"), FakeConnection.answering("x"));

        startRelay(_ -> crm, CRM);

        await(() -> relay.readiness().ready());
        JsonNode published = body(server.requests(Kind.PUBLISH).getFirst());
        assertThat(published.path(RelayProtocol.TOOLS).get(0).path("name").asText())
                .isEqualTo("lookup");
        String version = published.path(RelayProtocol.VERSION).asText();
        assertThat(
                        body(server.requests(Kind.POLL).getFirst())
                                .path(RelayProtocol.CATALOG_VERSION)
                                .asText())
                .isEqualTo(version);
        assertThat(relay.publishedVersion()).contains(version);
    }

    @Test
    void shouldRepublishTheVersionAPollFindsStaleAndKeepPolling() throws Exception {
        FakeConnection crm = new FakeConnection(List.of("lookup"), FakeConnection.answering("x"));
        server.script(Kind.POLL, Reply.status(409));

        startRelay(_ -> crm, CRM);

        await(
                () ->
                        server.requests(Kind.PUBLISH).size() == 2
                                && server.requests(Kind.POLL).size() >= 2);
        List<ScriptedServer.Request> publishes = server.requests(Kind.PUBLISH);
        assertThat(body(publishes.get(1)).path(RelayProtocol.VERSION))
                .isEqualTo(body(publishes.get(0)).path(RelayProtocol.VERSION));
        assertThat(publishes.get(1).atNanos())
                .isLessThan(server.requests(Kind.POLL).get(1).atNanos());
    }

    @Test
    void shouldWaitAtLeastRetryAfterBeforePollingAgainWhenRateLimited() throws Exception {
        server.script(Kind.POLL, Reply.status(429).header("Retry-After", "2"));

        startRelay(_ -> new FakeConnection(List.of(), FakeConnection.answering("x")), CRM);

        await(() -> server.requests(Kind.POLL).size() >= 2);
        List<ScriptedServer.Request> polls = server.requests(Kind.POLL);
        assertThat(Duration.ofNanos(polls.get(1).atNanos() - polls.get(0).atNanos()))
                .isGreaterThanOrEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void shouldReportNotReadyNamingTheOldestVersionTheServerServes() throws Exception {
        server.otherwise(Kind.POLL, Reply.json(426, "{\"oldestSupported\":\"0.3\"}"));

        startRelay(_ -> new FakeConnection(List.of(), FakeConnection.answering("x")), CRM);

        await(() -> !server.requests(Kind.POLL).isEmpty());
        await(() -> relay.readiness().reasons().stream().anyMatch(r -> r.contains("0.3")));
        assertThat(relay.readiness().ready()).isFalse();
    }

    @Test
    void shouldSendItsTokenAndReadTheFileAgainOnceTheServerRefusesIt() throws Exception {
        Path file = dir.resolve("relay-token");
        FileTime stamp = FileTime.from(Instant.now().minusSeconds(60));
        String old = jwt("onprem", Instant.now().plusSeconds(60));
        Files.writeString(file, old);
        Files.setLastModifiedTime(file, stamp);
        token = RelayToken.file(file);
        // A replacement copied with its old timestamp: only the refusal makes the relay
        // read the file again.
        String fresh = jwt("onprem", Instant.now().plusSeconds(3600));
        Files.writeString(file, fresh);
        Files.setLastModifiedTime(file, stamp);
        server.script(Kind.PUBLISH, Reply.status(401));

        startRelay(_ -> new FakeConnection(List.of("lookup"), FakeConnection.answering("x")), CRM);

        await(() -> server.requests(Kind.PUBLISH).size() >= 2);
        List<ScriptedServer.Request> publishes = server.requests(Kind.PUBLISH);
        assertThat(publishes.get(0).authorization()).isEqualTo("Bearer " + old);
        assertThat(publishes.get(1).authorization()).isEqualTo("Bearer " + fresh);
    }

    @Test
    void shouldServeOtherServersAndStayReadyWhileOneCannotBeReached() throws Exception {
        McpServerSpec broken = McpServerSpec.Stdio.of("billing", List.of("unused"));
        FakeConnection crm = new FakeConnection(List.of("lookup"), FakeConnection.answering("x"));

        startRelay(
                spec -> {
                    if (spec.name().equals("billing")) {
                        throw new McpException("no such binary", McpException.Delivery.NOT_SENT);
                    }
                    return crm;
                },
                CRM,
                broken);

        // A server that is down is reported, not a reason to be replaced: a new replica
        // would reach it no better, and a rollout waiting on it would never finish.
        await(() -> relay.readiness().ready());
        assertThat(body(server.requests(Kind.PUBLISH).getLast()).path(RelayProtocol.TOOLS))
                .hasSize(1);
        assertThat(relay.disconnectedServers()).containsOnlyKeys("billing");
        assertThat(relay.disconnectedServers().get("billing")).contains("no such binary");
    }

    @Test
    void shouldKeepPollingAskingForNothingWhileFullSoItsCallsCanBeCancelled() throws Exception {
        // A full relay that stopped polling would lose its catalog version after the
        // server's liveness window and could never be told to cancel the calls filling it.
        FakeConnection crm = new FakeConnection(List.of("lookup"), FakeConnection.answering("x"));
        crm.behave(crm.blockingUntilCancelled());
        String token = UUID.randomUUID().toString();
        server.script(Kind.POLL, Reply.json(200, offer(token, "{}")));

        startRelay(1, _ -> crm, CRM);
        await(() -> crm.calls().size() == 1);
        await(
                () ->
                        server.requests(Kind.POLL).stream()
                                .map(this::body)
                                .anyMatch(
                                        poll ->
                                                poll.path(RelayProtocol.MAX).asInt() == 0
                                                        && poll.path(RelayProtocol.HOLDING)
                                                                .toString()
                                                                .contains(token)));
        server.script(Kind.POLL, Reply.json(200, "{\"tasks\":[],\"cancel\":[\"" + token + "\"]}"));

        await(() -> !server.requests(Kind.COMPLETE).isEmpty());
        assertThat(crm.cancellationsSeen()).isEqualTo(1);
        assertThat(
                        body(server.requests(Kind.COMPLETE).getFirst())
                                .path("error")
                                .path("code")
                                .asInt())
                .isEqualTo(TaskRunner.CANCELLED);
        assertThat(relay.readiness().ready()).isTrue();
    }

    @Test
    void shouldHandOnEveryDigitOfTheArgumentsAndTheResult() throws Exception {
        FakeConnection crm =
                new FakeConnection(
                        List.of("lookup"),
                        (_, _, _) ->
                                Map.of(
                                        "content",
                                        List.of(Map.of("type", "text", "text", "ok")),
                                        "structuredContent",
                                        Map.of("total", new BigDecimal("0.30"))));
        server.script(
                Kind.POLL,
                Reply.json(
                        200,
                        offer(
                                UUID.randomUUID().toString(),
                                "{\"amount\":12345678901234567.89,\"rate\":0.10}")));

        startRelay(_ -> crm, CRM);

        await(() -> !server.requests(Kind.COMPLETE).isEmpty());
        assertThat(crm.calls().getFirst().arguments())
                .containsEntry("amount", new BigDecimal("12345678901234567.89"))
                .containsEntry("rate", new BigDecimal("0.10"));
        assertThat(server.requests(Kind.COMPLETE).getFirst().body()).contains("\"total\":0.30");
    }

    @Test
    void shouldWaitOutRetryAfterBeforePublishingEvenACatalogThatChanged() throws Exception {
        FakeConnection crm = new FakeConnection(List.of("lookup"), FakeConnection.answering("x"));
        server.script(Kind.PUBLISH, Reply.status(429).header("Retry-After", "2"));

        startRelay(_ -> crm, CRM);
        await(() -> server.requests(Kind.PUBLISH).size() == 1);
        crm.announce(List.of("lookup", "update"));

        await(() -> server.requests(Kind.PUBLISH).size() == 2);
        List<ScriptedServer.Request> publishes = server.requests(Kind.PUBLISH);
        assertThat(Duration.ofNanos(publishes.get(1).atNanos() - publishes.get(0).atNanos()))
                .isGreaterThanOrEqualTo(Duration.ofSeconds(2));
        assertThat(body(publishes.get(1)).path(RelayProtocol.TOOLS)).hasSize(2);
    }

    @Test
    void shouldKeepItsCatalogLoopRunningPastAnUnexpectedFailure() throws Exception {
        FakeConnection crm =
                new FakeConnection(List.of("lookup"), FakeConnection.answering("x"))
                        .throwingOnceOnList(new IllegalStateException("a bug in a transport"));

        startRelay(_ -> crm, CRM);

        await(() -> relay.readiness().ready());
        assertThat(relay.stalled()).isEmpty();
    }

    @Test
    void shouldPublishANewVersionWhenAServerAnnouncesAChangedToolList() throws Exception {
        FakeConnection crm = new FakeConnection(List.of("lookup"), FakeConnection.answering("x"));
        startRelay(_ -> crm, CRM);
        await(() -> !server.requests(Kind.POLL).isEmpty());

        crm.announce(List.of("lookup", "update"));

        await(() -> server.requests(Kind.PUBLISH).size() == 2);
        JsonNode second = body(server.requests(Kind.PUBLISH).get(1));
        assertThat(second.path(RelayProtocol.TOOLS)).hasSize(2);
        await(
                () ->
                        body(server.requests(Kind.POLL).getLast())
                                .path(RelayProtocol.CATALOG_VERSION)
                                .equals(second.path(RelayProtocol.VERSION)));
    }

    @Test
    void shouldLetAnAcknowledgedCallFinishAndCompleteWhenDrainedThenCloseItsServers()
            throws Exception {
        FakeConnection crm =
                new FakeConnection(
                        List.of("lookup"),
                        (_, _, _) -> {
                            try {
                                Thread.sleep(500);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return Map.of("content", List.of(Map.of("type", "text", "text", "ok")));
                        });
        String token = UUID.randomUUID().toString();
        server.script(
                Kind.POLL,
                Reply.json(
                        200,
                        "{\"tasks\":[{\"token\":\""
                                + token
                                + "\",\"key\":\"e1/n1#0\",\"tool\":\"lookup\",\"arguments\":{},"
                                + "\"deadlineMs\":10000}],\"cancel\":[]}"));
        startRelay(_ -> crm, CRM);
        await(() -> !crm.calls().isEmpty());

        relay.drain(Duration.ofSeconds(10));

        assertThat(server.requests(Kind.COMPLETE))
                .singleElement()
                .satisfies(
                        request -> {
                            assertThat(request.token()).isEqualTo(token);
                            assertThat(body(request).has("result")).isTrue();
                        });
        assertThat(crm.closed()).isTrue();
        assertThat(relay.readiness().reasons()).contains("draining");
    }

    private static String offer(String token, String arguments) {
        return "{\"tasks\":[{\"token\":\""
                + token
                + "\",\"key\":\"e1/n1#0\",\"tool\":\"lookup\",\"arguments\":"
                + arguments
                + ",\"deadlineMs\":10000}],\"cancel\":[]}";
    }

    private JsonNode body(ScriptedServer.Request request) {
        try {
            return mapper.readTree(request.body());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
