package io.hensu.relay;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.McpErrorResponseException;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.relay.ScriptedServer.Kind;
import io.hensu.relay.ScriptedServer.Reply;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class TaskRunnerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ByteArrayOutputStream audit = new ByteArrayOutputStream();
    private final List<String> upgrades = new CopyOnWriteArrayList<>();
    private final AtomicInteger transportFailures = new AtomicInteger();
    private final AtomicReference<RelayCatalog.Snapshot> current = new AtomicReference<>();
    private ScriptedServer server;
    private FakeConnection mcp;
    private RelayCatalog.Snapshot offered;
    private TaskRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        server = ScriptedServer.start();
        mcp = new FakeConnection(List.of("lookup"), FakeConnection.answering("done"));
        RelaySettings settings =
                new RelaySettings(
                        server.uri(),
                        "0.1.0",
                        "instance-1",
                        1,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(2),
                        8,
                        Duration.ofMinutes(5),
                        Duration.ofDays(7),
                        false);
        RelayClient client =
                new RelayClient(settings, RelayToken.none(), HttpClient.newHttpClient(), mapper);
        offered = catalog(new RelayRoute(McpServerSpec.Stdio.of("crm", List.of("unused")), mcp));
        current.set(offered);
        runner =
                new TaskRunner(
                        client,
                        current::get,
                        new AuditLine(
                                new PrintStream(audit, true, StandardCharsets.UTF_8),
                                "instance-1",
                                mapper),
                        RelayObserver.NONE,
                        upgrades::add,
                        transportFailures::incrementAndGet,
                        mapper,
                        8);
    }

    @AfterEach
    void tearDown() {
        runner.stop();
        server.close();
    }

    @Test
    void shouldCallTheToolOnceWithItsKeyWhileRetryingAckAndComplete() throws Exception {
        server.script(Kind.ACK, Reply.status(502));
        server.script(Kind.COMPLETE, Reply.status(503), Reply.status(502));
        Task task = task("lookup", Map.of("id", 7));

        runner.submit(task, offered);

        awaitAudits();
        assertThat(server.requests(Kind.ACK)).hasSize(2);
        assertThat(server.requests(Kind.COMPLETE)).hasSize(3);
        assertThat(mcp.calls())
                .singleElement()
                .satisfies(
                        call -> {
                            assertThat(call.tool()).isEqualTo("lookup");
                            assertThat(call.arguments()).containsEntry("id", 7);
                            assertThat(call.meta())
                                    .containsExactly(
                                            Map.entry(RelayProtocol.CALL_KEY_META, task.key()));
                        });
        assertThat(lastCompletion().path("result").path("content").get(0).path("text").asText())
                .isEqualTo("done");
    }

    @Test
    void shouldNotCallTheToolWhenTheOfferIsNotCurrent() {
        server.script(Kind.ACK, Reply.status(409));

        runner.submit(task("lookup", Map.of()), offered);

        assertThat(runner.awaitIdle(Duration.ofSeconds(5))).isTrue();
        assertThat(mcp.calls()).isEmpty();
        assertThat(server.requests(Kind.COMPLETE)).isEmpty();
        assertThat(auditLines()).isEmpty();
    }

    @Test
    void shouldLeaveAReofferOfACallInFlightToLapse() throws Exception {
        mcp.behave(mcp.blockingUntilCancelled());
        Task first = task("lookup", Map.of());
        Task again = new Task(UUID.randomUUID().toString(), first.key(), "lookup", Map.of(), 0);

        runner.submit(first, offered);
        await(() -> runner.holding().contains(first.token()));
        runner.submit(again, offered);
        await(() -> runner.capacity() == 7);
        runner.cancel(first.token());

        awaitAudits();
        assertThat(server.requests(Kind.ACK))
                .extracting(ScriptedServer.Request::token)
                .containsExactly(first.token());
        assertThat(mcp.calls()).hasSize(1);
    }

    @Test
    void shouldAnswerAToolTheCatalogNoLongerPublishesAsUnknown() throws Exception {
        runner.submit(task("removed_tool", Map.of()), offered);

        awaitAudits();
        assertThat(mcp.calls()).isEmpty();
        assertThat(lastCompletion().path("error").path("code").asInt())
                .isEqualTo(TaskRunner.UNKNOWN_TOOL);
        assertThat(auditLines().getFirst().path("status").asText()).isEqualTo("FAILURE");
    }

    @Test
    void shouldMarkARequestThatMayHaveRunAsOutcomeUnknown() throws Exception {
        mcp.behave(
                (_, _, _) -> {
                    throw new McpException(
                            "connection reset after the request was sent",
                            McpException.Delivery.MAYBE_DELIVERED);
                });

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        JsonNode completion = lastCompletion();
        assertThat(completion.path(RelayProtocol.OUTCOME).asText())
                .isEqualTo(RelayProtocol.OUTCOME_UNKNOWN);
        assertThat(completion.path("error").path("message").asText()).contains("reset");
        assertThat(mcp.calls()).hasSize(1);
        assertThat(auditLines().getFirst().path("status").asText()).isEqualTo("TIMEOUT");
    }

    @Test
    void shouldReportARequestThatNeverLeftAsAPlainFailure() throws Exception {
        mcp.behave(
                (_, _, _) -> {
                    throw new McpException("connection refused", McpException.Delivery.NOT_SENT);
                });

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(lastCompletion().has(RelayProtocol.OUTCOME)).isFalse();
        assertThat(lastCompletion().path("error").path("code").asInt())
                .isEqualTo(TaskRunner.INTERNAL_ERROR);
    }

    @Test
    void shouldPassAJsonRpcErrorThroughAsTheServerSentIt() throws Exception {
        mcp.behave(
                (_, _, _) -> {
                    throw new McpErrorResponseException(
                            "denied",
                            Map.of(
                                    "code",
                                    -32001,
                                    "message",
                                    "denied",
                                    "data",
                                    Map.of("why", "acl")));
                });

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(lastCompletion().path("error"))
                .isEqualTo(
                        mapper.readTree(
                                "{\"code\":-32001,\"message\":\"denied\",\"data\":{\"why\":\"acl\"}}"));
    }

    @Test
    void shouldReplaceAResultTheServerRefusesAsTooLargeWithAnErrorStatingItsSize()
            throws Exception {
        server.script(Kind.COMPLETE, Reply.json(413, "{\"maxBytes\":64}"));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        List<ScriptedServer.Request> completions = server.requests(Kind.COMPLETE);
        assertThat(completions).hasSize(2);
        assertThat(mapper.readTree(completions.getFirst().body()).has("result")).isTrue();
        assertThat(lastCompletion().path("error").path("message").asText())
                .contains("bytes is larger than the server records (64 bytes)");
        assertThat(mcp.calls()).hasSize(1);
        JsonNode line = auditLines().getFirst();
        assertThat(line.path("status").asText()).isEqualTo("FAILURE");
        assertThat(line.path("delivered").asText()).isEqualTo("yes");
    }

    @Test
    void shouldCancelACallTheServerNoLongerWantsAndStopListingIt() throws Exception {
        mcp.behave(mcp.blockingUntilCancelled());
        Task task = task("lookup", Map.of());

        runner.submit(task, offered);
        await(() -> runner.holding().contains(task.token()));
        runner.cancel(task.token());

        awaitAudits();
        assertThat(runner.holding()).isEmpty();
        assertThat(mcp.cancellationsSeen()).isEqualTo(1);
        assertThat(lastCompletion().path("error").path("code").asInt())
                .isEqualTo(TaskRunner.CANCELLED);
        assertThat(auditLines().getFirst().path("status").asText()).isEqualTo("CANCELLED");
    }

    @Test
    void shouldStopACallAtItsLocalDeadlineAndSendNothingWhenTheServerIsGone() throws Exception {
        server.script(Kind.ACK, Reply.status(204).header(RelayProtocol.CALL_BUDGET_HEADER, "300"));
        server.otherwise(Kind.COMPLETE, Reply.status(503));
        mcp.behave(mcp.blockingUntilCancelled());
        long started = System.nanoTime();

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertThat(mcp.cancellationsSeen()).isEqualTo(1);
        assertThat(elapsed).isBetween(Duration.ofMillis(300), Duration.ofSeconds(3));
        assertThat(server.requests(Kind.COMPLETE)).isEmpty();
        JsonNode line = auditLines().getFirst();
        assertThat(line.path("status").asText()).isEqualTo("TIMEOUT");
        assertThat(line.path("delivered").asText()).isEqualTo("no");
    }

    @Test
    void shouldReportTheOldestServedVersionWhenTheServerRefusesThisOne() {
        server.script(Kind.ACK, Reply.json(426, "{\"oldestSupported\":\"0.3\"}"));

        runner.submit(task("lookup", Map.of()), offered);

        assertThat(runner.awaitIdle(Duration.ofSeconds(5))).isTrue();
        assertThat(upgrades).containsExactly("0.3");
        assertThat(mcp.calls()).isEmpty();
    }

    @Test
    void shouldWriteOneAuditLinePerCallWithoutArgumentsOrResults() throws Exception {
        mcp.behave(FakeConnection.answering("secret-result"));
        Task task = task("lookup", Map.of("query", "secret-argument"));

        runner.submit(task, offered);

        awaitAudits();
        assertThat(runner.awaitIdle(Duration.ofSeconds(5))).isTrue();
        String output = audit.toString(StandardCharsets.UTF_8);
        assertThat(output).doesNotContain("secret-");
        assertThat(auditLines())
                .singleElement()
                .satisfies(
                        line -> {
                            assertThat(line.path("event").asText()).isEqualTo(AuditLine.EVENT);
                            assertThat(line.path("key").asText()).isEqualTo(task.key());
                            assertThat(line.path("tool").asText()).isEqualTo("lookup");
                            assertThat(line.path("server").asText()).isEqualTo("crm");
                            assertThat(line.path("status").asText()).isEqualTo("SUCCESS");
                            assertThat(line.path("delivered").asText()).isEqualTo("yes");
                            assertThat(line.path("instance").asText()).isEqualTo("instance-1");
                        });
    }

    @Test
    void shouldRunNothingWhenAcknowledgedPastItsDeadline() throws Exception {
        // A repeated ack answered after the deadline: the server settles TIMEOUT itself,
        // and a tool started now would run after the call was given up.
        server.script(Kind.ACK, Reply.status(204).header(RelayProtocol.CALL_BUDGET_HEADER, "0"));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(mcp.calls()).isEmpty();
        assertThat(server.requests(Kind.COMPLETE)).isEmpty();
        JsonNode line = auditLines().getFirst();
        assertThat(line.path("status").asText()).isEqualTo("TIMEOUT");
        assertThat(line.path("delivered").asText()).isEqualTo("no");
    }

    @Test
    void shouldRunWithinTheOffersDeadlineWhenTheAckLostItsBudgetHeader() throws Exception {
        // The 204 started the call on the server; refusing to run it would only leave it
        // to time out.
        server.script(Kind.ACK, Reply.status(204));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(mcp.calls()).hasSize(1);
        assertThat(lastCompletion().has("result")).isTrue();
        assertThat(auditLines().getFirst().path("delivered").asText()).isEqualTo("yes");
    }

    @Test
    void shouldReportDeliveryUnknownWhenARetriedCompletionFindsTheCallSettled() throws Exception {
        // The first completion's 204 was lost; the retry is refused as already settled,
        // which is what the lost one may have done.
        server.script(Kind.COMPLETE, Reply.status(503), Reply.status(409));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(server.requests(Kind.COMPLETE)).hasSize(2);
        JsonNode line = auditLines().getFirst();
        assertThat(line.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(line.path("delivered").asText()).isEqualTo("unknown");
    }

    @Test
    void shouldReportDeliveryNoWhenTheOnlyCompletionIsRefusedAsSettled() throws Exception {
        server.script(Kind.COMPLETE, Reply.status(409));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(auditLines().getFirst().path("delivered").asText()).isEqualTo("no");
    }

    @Test
    void shouldRefuseAToolThatMovedToAnotherServerSinceItWasOffered() throws Exception {
        // The server that won the name went away and another server that lists it took
        // it: a call offered for the first must not run on the second.
        FakeConnection billing =
                new FakeConnection(List.of("lookup"), FakeConnection.answering("billing"));
        current.set(
                catalog(new RelayRoute(McpServerSpec.Stdio.of("billing", List.of("x")), billing)));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(mcp.calls()).isEmpty();
        assertThat(billing.calls()).isEmpty();
        JsonNode error = lastCompletion().path("error");
        assertThat(error.path("code").asInt()).isEqualTo(TaskRunner.UNKNOWN_TOOL);
        assertThat(error.path("message").asText()).contains("'crm'", "'billing'");
    }

    @Test
    void shouldReachAServerThatReconnectedThroughItsNewConnection() throws Exception {
        FakeConnection reconnected =
                new FakeConnection(List.of("lookup"), FakeConnection.answering("again"));
        current.set(
                catalog(new RelayRoute(McpServerSpec.Stdio.of("crm", List.of("x")), reconnected)));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(mcp.calls()).isEmpty();
        assertThat(reconnected.calls()).hasSize(1);
    }

    @Test
    void shouldCompleteACallOnceAsUnknownWhenStopped() throws Exception {
        // A forced stop must not leave the run waiting out the call deadline for a call
        // this relay has abandoned.
        server.otherwise(Kind.COMPLETE, Reply.status(503));
        mcp.behave(mcp.blockingUntilCancelled());
        Task task = task("lookup", Map.of());

        runner.submit(task, offered);
        await(() -> runner.holding().contains(task.token()));
        runner.stop();

        awaitAudits();
        assertThat(server.requests(Kind.COMPLETE)).hasSize(1);
        assertThat(lastCompletion().path(RelayProtocol.OUTCOME).asText())
                .isEqualTo(RelayProtocol.OUTCOME_UNKNOWN);
        JsonNode line = auditLines().getFirst();
        assertThat(line.path("status").asText()).isEqualTo("TIMEOUT");
        assertThat(line.path("delivered").asText()).isEqualTo("unknown");
        assertThat(transportFailures).hasValue(0);
    }

    @Test
    void shouldForwardAnInputRequiredResultUnchangedAndAuditItAsAFailure() throws Exception {
        mcp.behave((_, _, _) -> Map.of("resultType", "input_required", "requestState", "state"));

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(lastCompletion().path("result").path("resultType").asText())
                .isEqualTo("input_required");
        assertThat(auditLines().getFirst().path("status").asText()).isEqualTo("FAILURE");
    }

    @Test
    void shouldAskForARebuildWhenARequestFailsInTransit() throws Exception {
        mcp.behave(
                (_, _, _) -> {
                    throw new McpException("connection refused", McpException.Delivery.NOT_SENT);
                });

        runner.submit(task("lookup", Map.of()), offered);

        awaitAudits();
        assertThat(transportFailures).hasValue(1);
    }

    @Test
    void shouldKeepRetryingAnUnansweredAcknowledgementThroughADrainAndRunTheCall()
            throws Exception {
        // The lost answer may have started the call: abandoning the retry would leave it
        // to time out without having run.
        server.script(Kind.ACK, Reply.status(502).after(Duration.ofMillis(300)));

        runner.submit(task("lookup", Map.of()), offered);
        await(() -> !server.requests(Kind.ACK).isEmpty());
        runner.drain();

        awaitAudits();
        assertThat(server.requests(Kind.ACK)).hasSize(2);
        assertThat(mcp.calls()).hasSize(1);
        assertThat(auditLines().getFirst().path("delivered").asText()).isEqualTo("yes");
    }

    @Test
    void shouldNotAcknowledgeAnOfferOnceDraining() {
        runner.drain();

        runner.submit(task("lookup", Map.of()), offered);

        assertThat(runner.awaitIdle(Duration.ofSeconds(5))).isTrue();
        assertThat(server.requests(Kind.ACK)).isEmpty();
        assertThat(mcp.calls()).isEmpty();
    }

    // ---------------------------------------------------------------- support

    private static Task task(String tool, Map<String, Object> arguments) {
        return new Task(
                UUID.randomUUID().toString(),
                "exec-" + UUID.randomUUID() + "/n1#0",
                tool,
                arguments,
                10_000);
    }

    private RelayCatalog.Snapshot catalog(RelayRoute route) {
        return new RelayCatalog(mapper).build(List.of(route), (_, _) -> {});
    }

    private JsonNode lastCompletion() throws Exception {
        return mapper.readTree(server.requests(Kind.COMPLETE).getLast().body());
    }

    private List<JsonNode> auditLines() {
        return audit.toString(StandardCharsets.UTF_8)
                .lines()
                .filter(line -> !line.isBlank())
                .map(
                        line -> {
                            try {
                                return mapper.readTree(line);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        })
                .toList();
    }

    private void awaitAudits() throws InterruptedException {
        await(() -> !auditLines().isEmpty());
    }

    /// Re-checks `condition` every 20 ms, failing after 10 s. The states waited on – audit
    /// lines, recorded requests, readiness snapshots, fleet routes – cannot signal a change,
    /// so re-reading them is the wait.
    @SuppressWarnings("BusyWait")
    static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("condition not met within 10 s");
            }
            Thread.sleep(20);
        }
    }
}
