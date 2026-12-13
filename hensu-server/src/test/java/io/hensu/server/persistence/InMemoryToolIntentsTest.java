package io.hensu.server.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.tool.ToolCall;
import io.hensu.server.execution.Claim;
import io.hensu.server.mcp.ClusterSignals;
import io.hensu.server.mcp.McpCatalogs;
import io.hensu.server.mcp.ToolIntents.Intent;
import io.hensu.server.mcp.ToolIntents.Settlement;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// The in-memory intents follow a settled execution as the PostgreSQL settle statement
/// does, although the store tells them only after its lock is released.
class InMemoryToolIntentsTest {

    private final InMemoryMcpCatalogs catalogs =
            new InMemoryMcpCatalogs(new ObjectMapper(), Duration.ofMinutes(2), Clock.systemUTC());

    private final InMemoryToolIntents intents =
            new InMemoryToolIntents(
                    new InMemoryToolIntents.Executions() {
                        @Override
                        public boolean holds(Claim claim) {
                            return true;
                        }

                        @Override
                        public boolean isLive(String tenantId, String executionId) {
                            return true;
                        }
                    },
                    catalogs,
                    new ClusterSignals(),
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(60),
                    Duration.ofMinutes(5));

    @BeforeEach
    void publishTheCatalog() {
        var tools = new ObjectMapper().createArrayNode();
        tools.addObject().put("name", "t");
        catalogs.publish("t", "default", new McpCatalogs.Catalog("v1", tools));
    }

    @Test
    void aSettleThatArrivesAfterAResumeLeavesTheResumedCallsAlone() {
        Claim paused = new Claim("t", "x", 1);
        Claim resumed = new Claim("t", "x", 2);
        Intent before = settledCall(paused, "0#1");
        Intent after = settledCall(resumed, "1#1");

        intents.settled(paused);

        assertThat(intents.settlement(before))
                .contains(new Settlement(Settlement.Status.SUCCESS, null));
        assertThat(intents.settlement(after))
                .contains(new Settlement(Settlement.Status.SUCCESS, "{}"));
    }

    private Intent settledCall(Claim claim, String key) {
        Intent intent = intents.submit(claim, new ToolCall(key, "t", Map.of()));
        String token = intents.offer(claim.tenantId(), "default", "v1", 1).getFirst().token();
        intents.ack(claim.tenantId(), "default", token);
        intents.complete(
                claim.tenantId(),
                "default",
                token,
                new Settlement(Settlement.Status.SUCCESS, "{}"));
        return intent;
    }
}
