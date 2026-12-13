package io.hensu.server.integration;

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
import io.hensu.server.mcp.McpCatalogs;
import io.hensu.server.mcp.ToolIntents;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// The two token kinds under the production permission policies: an API token reaches
/// only `/api/*`, a relay token only `/mcp/*`, and a relay token acts only as the relay its
/// `hensu_relay` claim names.
@QuarkusTest
@TestProfile(RelayRolesTestProfile.class)
class McpRelayRolesIntegrationTest extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject ExecutionStore store;
    @Inject ToolIntents intents;
    @Inject McpCatalogs catalogs;

    @Test
    @TestSecurity(user = "relay", roles = "hensu-relay")
    void aRelayTokenIsRefusedOnTheApi() {
        given().get("/api/v1/workflows").then().statusCode(403);
        // The relay protocol itself admits it: the poll fails on its body, not its token.
        relay().contentType(ContentType.JSON)
                .body("{}")
                .post(RelayProtocol.POLL_PATH)
                .then()
                .statusCode(400);
    }

    @Test
    @TestSecurity(user = "operator", roles = "hensu-api")
    void anApiTokenIsRefusedOnTheRelayProtocol() {
        relay().contentType(ContentType.JSON)
                .body("{\"catalogVersion\":\"x\"}")
                .post(RelayProtocol.POLL_PATH)
                .then()
                .statusCode(403);
        given().get("/api/v1/workflows").then().statusCode(200);
    }

    @Test
    @TestSecurity(user = "relay", roles = "hensu-relay")
    @JwtSecurity(claims = @io.quarkus.test.security.jwt.Claim(key = "hensu_relay", value = "alpha"))
    void aRelayTokenPublishesPollsAndAcknowledgesOnlyAsItsClaimedRelay() throws Exception {
        publish("alpha-1", java.util.List.of("alpha_only"));
        var betaTools = JSON.createArrayNode();
        betaTools.addObject().put("name", "beta_only");
        catalogs.publish(TEST_TENANT, "beta", new McpCatalogs.Catalog("beta-1", betaTools));
        Claim claim = store.start(TEST_TENANT, snapshot());
        intents.submit(claim, new ToolCall("0#1", "alpha_only", Map.of()));
        intents.submit(claim, new ToolCall("0#2", "beta_only", Map.of()));

        assertThat(catalogs.holds(TEST_TENANT, "alpha", "alpha-1")).isTrue();
        assertThat(catalogs.holds(TEST_TENANT, RelayProtocol.DEFAULT_RELAY, "alpha-1")).isFalse();
        JsonNode tasks =
                JSON.readTree(
                                relay().contentType(ContentType.JSON)
                                        .body("{\"catalogVersion\":\"alpha-1\",\"waitMs\":0}")
                                        .post(RelayProtocol.POLL_PATH)
                                        .then()
                                        .statusCode(200)
                                        .extract()
                                        .asString())
                        .path("tasks");
        assertThat(tasks).hasSize(1);
        assertThat(tasks.get(0).path("tool").asText()).isEqualTo("alpha_only");

        String betas = intents.offer(TEST_TENANT, "beta", "beta-1", 1).getFirst().token();
        relay().post("/mcp/v1/tasks/" + betas + "/ack").then().statusCode(409);
        relay().post("/mcp/v1/tasks/" + tasks.get(0).path("token").asText() + "/ack")
                .then()
                .statusCode(204);
    }

    private static HensuSnapshot snapshot() {
        return new HensuSnapshot(
                "relay-wf",
                "roles-" + UUID.randomUUID(),
                "n1",
                new HashMap<>(),
                Map.of(),
                new ExecutionHistory(),
                null,
                Instant.now(),
                "checkpoint",
                0);
    }
}
