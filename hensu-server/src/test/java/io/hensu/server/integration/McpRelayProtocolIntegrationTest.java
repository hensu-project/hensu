package io.hensu.server.integration;

import static io.hensu.server.integration.RelayRequests.catalog;
import static io.hensu.server.integration.RelayRequests.publish;
import static io.hensu.server.integration.RelayRequests.relay;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.execution.result.ExecutionHistory;
import io.hensu.core.state.HensuSnapshot;
import io.hensu.core.tool.ToolCall;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.server.execution.Claim;
import io.hensu.server.execution.ExecutionStore;
import io.hensu.server.mcp.ToolIntents;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/// The relay contract over HTTP beyond the happy path: cancellation through `holding`,
/// the version window, the call budget, unknown outcomes, and the per-relay limits.
///
/// Calls are submitted straight into the store under a claim, which is what a run does,
/// so a test controls when the execution pauses or finishes while a relay holds a call.
/// Every test acts as its own relay with its own tools: the in-memory catalogs outlive a
/// test, and a relay's live versions and tool names are its own.
@QuarkusTest
@TestProfile(InMemoryTestProfile.class)
class McpRelayProtocolIntegrationTest extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject ExecutionStore store;
    @Inject ToolIntents intents;

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "pausing"))
    void onlyTheHolderIsToldToCancelAndUntilItStopsListingTheCall() {
        publish("p1", List.of("pausing_tool"));
        Claim claim = startExecution();
        intents.submit(claim, new ToolCall("0#1", "pausing_tool", Map.of()));
        String token = takeAndAck("p1");

        // Replica A holds the call; replica B, same relay, holds nothing.
        assertThat(poll("p1", List.of(token)).path("cancel")).isEmpty();
        store.pause(claim, snapshot(claim.executionId(), "paused"));

        assertThat(texts(poll("p1", List.of(token)).path("cancel"))).containsExactly(token);
        assertThat(poll("p1", List.of()).path("cancel")).isEmpty();
        // A's answer was lost: the next poll listing the token is answered again.
        assertThat(texts(poll("p1", List.of(token)).path("cancel"))).containsExactly(token);
        // A cancelled and stopped listing it: nothing is repeated.
        assertThat(poll("p1", List.of()).path("cancel")).isEmpty();
    }

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "finishing"))
    void aWaitingPollReturnsEarlyWhenItsHeldCallsExecutionFinishes() throws Exception {
        publish("f1", List.of("finishing_tool"));
        Claim claim = startExecution();
        intents.submit(claim, new ToolCall("0#1", "finishing_tool", Map.of()));
        String token = takeAndAck("f1");

        long started = System.nanoTime();
        CompletableFuture<JsonNode> waiting =
                CompletableFuture.supplyAsync(() -> poll("f1", List.of(token), 10_000));
        Thread.sleep(300);
        store.finish(claim, snapshot(claim.executionId(), "completed"));

        JsonNode answer = waiting.get();
        assertThat(texts(answer.path("cancel"))).containsExactly(token);
        assertThat(System.nanoTime() - started)
                .as("answered within the one-second re-read, not at the end of the wait")
                .isLessThan(5_000_000_000L);
    }

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "budget"))
    void anAckCarriesTheCallBudgetAndAnUnknownOutcomeIsRecordedAsTimeout() throws Exception {
        publish("b1", List.of("budget_tool"));
        Claim claim = startExecution();
        ToolIntents.Intent intent =
                intents.submit(claim, new ToolCall("0#1", "budget_tool", Map.of()));
        String token = poll("b1", List.of()).path("tasks").get(0).path("token").asText();

        Response ack = relay().post("/mcp/v1/tasks/" + token + "/ack");
        assertThat(ack.statusCode()).isEqualTo(204);
        assertThat(Long.parseLong(ack.header(RelayProtocol.CALL_BUDGET_HEADER)))
                .isBetween(50_000L, 60_000L);

        relay().contentType(ContentType.JSON)
                .body(
                        "{\"error\":{\"code\":-1,\"message\":\"connection reset after send\"},"
                                + "\"outcome\":\"unknown\"}")
                .post("/mcp/v1/tasks/" + token + "/complete")
                .then()
                .statusCode(204);

        ToolIntents.Settlement settlement = intents.settlement(intent).orElseThrow();
        assertThat(settlement.status()).isEqualTo(ToolIntents.Settlement.Status.TIMEOUT);
        assertThat(JSON.readTree(settlement.outcome()).path("error").path("message").asText())
                .isEqualTo("connection reset after send");
    }

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "sizes"))
    void anOversizedCatalogOrCompletionIsRefusedWithTheLimit() throws Exception {
        List<String> tools =
                IntStream.rangeClosed(0, RelayProtocol.MAX_CATALOG_TOOLS)
                        .mapToObj(i -> "sizes_" + i)
                        .toList();
        JsonNode tooMany =
                JSON.readTree(
                        relay().contentType(ContentType.JSON)
                                .body(catalog("s1", tools))
                                .put(RelayProtocol.CATALOG_PATH)
                                .then()
                                .statusCode(413)
                                .extract()
                                .asString());
        assertThat(tooMany.path("maxTools").asInt()).isEqualTo(RelayProtocol.MAX_CATALOG_TOOLS);
        assertThat(tooMany.path("maxBytes").asInt()).isEqualTo(RelayProtocol.MAX_CATALOG_BYTES);

        String huge = "x".repeat(1024 * 1024);
        JsonNode tooLarge =
                JSON.readTree(
                        relay().contentType(ContentType.JSON)
                                .body(
                                        "{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\""
                                                + huge
                                                + "\"}]}}")
                                .post("/mcp/v1/tasks/" + UUID.randomUUID() + "/complete")
                                .then()
                                .statusCode(413)
                                .extract()
                                .asString());
        assertThat(tooLarge.path("maxBytes").asInt()).isEqualTo(1024 * 1024);
    }

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "versions"))
    void aFifthLiveVersionIsRefusedUntilOneExpires() {
        for (int v = 1; v <= RelayProtocol.MAX_LIVE_VERSIONS; v++) {
            publish("versions-" + v, List.of("versions_tool"));
        }

        Response refused =
                relay().contentType(ContentType.JSON)
                        .body(catalog("versions-5", List.of("versions_tool")))
                        .put(RelayProtocol.CATALOG_PATH);

        assertThat(refused.statusCode()).isEqualTo(429);
        assertThat(Long.parseLong(refused.header("Retry-After"))).isPositive();
    }

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "crowded"))
    void aRelaysSeventeenthWaitingPollIsToldToRetryLater() throws Exception {
        publish("c1", List.of("crowded_tool"));
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        List<CompletableFuture<JsonNode>> waiting = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            waiting.add(CompletableFuture.supplyAsync(() -> poll("c1", List.of(), 3_000), threads));
        }
        Thread.sleep(700);

        Response refused =
                relay().contentType(ContentType.JSON)
                        .body("{\"catalogVersion\":\"c1\",\"waitMs\":0}")
                        .post(RelayProtocol.POLL_PATH);

        assertThat(refused.statusCode()).isEqualTo(429);
        assertThat(refused.header("Retry-After")).isEqualTo("1");
        CompletableFuture.allOf(waiting.toArray(CompletableFuture[]::new)).get();
        threads.close();
    }

    @Test
    @TestSecurity(user = "relay")
    void aRequestOutsideTheVersionWindowIsRefusedWithTheOldestVersionServed() throws Exception {
        Response missing =
                given().contentType(ContentType.JSON)
                        .body("{\"catalogVersion\":\"x\"}")
                        .post(RelayProtocol.POLL_PATH);
        Response otherMajor =
                given().header(RelayProtocol.VERSION_HEADER, "99.0.0")
                        .contentType(ContentType.JSON)
                        .body("{\"catalogVersion\":\"x\"}")
                        .post(RelayProtocol.POLL_PATH);

        for (Response refused : List.of(missing, otherMajor)) {
            assertThat(refused.statusCode()).isEqualTo(426);
            assertThat(JSON.readTree(refused.asString()).path("oldestSupported").asText())
                    .matches("\\d+\\.\\d+");
        }
    }

    @Test
    @TestSecurity(user = "relay")
    @JwtSecurity(
            claims =
                    @io.quarkus.test.security.jwt.Claim(
                            key = RelayProtocol.RELAY_CLAIM,
                            value = "Not_A_Name"))
    void aTokenNamingNoValidRelayIsForbidden() {
        Response refused =
                relay().contentType(ContentType.JSON)
                        .body("{\"catalogVersion\":\"x\",\"waitMs\":0}")
                        .post(RelayProtocol.POLL_PATH);

        assertThat(refused.statusCode()).isEqualTo(403);
    }

    private String takeAndAck(String version) {
        String token = poll(version, List.of()).path("tasks").get(0).path("token").asText();
        relay().post("/mcp/v1/tasks/" + token + "/ack").then().statusCode(204);
        return token;
    }

    private static JsonNode poll(String version, List<String> holding) {
        return poll(version, holding, 0);
    }

    private static JsonNode poll(String version, List<String> holding, long waitMs) {
        try {
            String body =
                    JSON.writeValueAsString(
                            Map.of(
                                    "catalogVersion", version,
                                    "waitMs", waitMs,
                                    "holding", holding));
            return JSON.readTree(
                    relay().contentType(ContentType.JSON)
                            .body(body)
                            .post(RelayProtocol.POLL_PATH)
                            .then()
                            .statusCode(200)
                            .extract()
                            .asString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Claim startExecution() {
        return store.start(TEST_TENANT, snapshot("relay-" + UUID.randomUUID(), "checkpoint"));
    }

    private static HensuSnapshot snapshot(String executionId, String reason) {
        return new HensuSnapshot(
                "relay-wf",
                executionId,
                "n1",
                new HashMap<>(),
                Map.of(),
                new ExecutionHistory(),
                null,
                Instant.now(),
                reason,
                0);
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.asText()));
        return texts;
    }
}
