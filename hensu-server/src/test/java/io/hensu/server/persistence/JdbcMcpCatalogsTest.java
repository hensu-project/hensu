package io.hensu.server.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.core.tool.ToolDefinition;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.server.mcp.McpCatalogs.Publication;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// Relay catalogs: ownership of tool names across a tenant's relays, judged by liveness
/// on the database clock, with no version "newest".
class JdbcMcpCatalogsTest extends JdbcRepositoryTestBase {

    private JdbcMcpCatalogs catalogs;

    @BeforeEach
    void setUp() {
        deleteCatalogs(TENANT);
        deleteCatalogs(OTHER_TENANT);
        catalogs = catalogs();
    }

    @Test
    void aNameAnotherRelayPublishesIsRefusedWithTheCollidingNames() {
        publish(TENANT, "alpha", "a1", "search", "fetch");

        assertThat(publish(TENANT, "beta", "b1", "fetch", "store", "search"))
                .isEqualTo(new Publication.Collision(List.of("fetch", "search")));
        // Another tenant's relays do not collide with this tenant's.
        assertThat(publish(OTHER_TENANT, "beta", "b1", "fetch"))
                .isInstanceOf(Publication.Published.class);
        assertThat(names()).containsExactlyInAnyOrder("search", "fetch");
    }

    @Test
    void concurrentCollidingPublishesLetExactlyOneWin() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            for (int r = 0; r < 25; r++) {
                int round = r;
                deleteCatalogs(TENANT);
                CyclicBarrier together = new CyclicBarrier(2);
                List<Future<Publication>> racing = new ArrayList<>();
                for (String relay : List.of("alpha", "beta")) {
                    racing.add(
                            pool.submit(
                                    () -> {
                                        together.await();
                                        return publish(TENANT, relay, relay + round, "shared");
                                    }));
                }
                long won = 0;
                for (Future<Publication> publication : racing) {
                    won += publication.get() instanceof Publication.Published ? 1 : 0;
                }
                assertThat(won).as("round %d", round).isEqualTo(1);
            }
        }
    }

    @Test
    void aRollingUpdateKeepsBothVersionsLiveAndOwned() {
        publish(TENANT, "alpha", "v1", "search", "retired");

        assertThat(publish(TENANT, "alpha", "v2", "search", "added"))
                .isInstanceOf(Publication.Published.class);

        assertThat(catalogs.holds(TENANT, "alpha", "v1")).isTrue();
        assertThat(catalogs.holds(TENANT, "alpha", "v2")).isTrue();
        assertThat(names()).containsExactlyInAnyOrder("search", "retired", "added");
        // Both versions' names stay owned: no other relay can take one mid-update.
        assertThat(publish(TENANT, "beta", "b1", "retired"))
                .isInstanceOf(Publication.Collision.class);
    }

    @Test
    void aRollbackToAnOlderVersionKeepsItsToolsOwned() {
        publish(TENANT, "alpha", "v1", "search", "retired");
        publish(TENANT, "alpha", "v2", "search");

        // The replicas roll back: v1 is republished and polled while v2 is still live.
        assertThat(publish(TENANT, "alpha", "v1", "search", "retired"))
                .isInstanceOf(Publication.Published.class);

        assertThat(catalogs.holds(TENANT, "alpha", "v1")).isTrue();
        assertThat(names()).contains("retired");
        assertThat(publish(TENANT, "beta", "b1", "retired"))
                .isInstanceOf(Publication.Collision.class);
    }

    @Test
    void aVersionUnpolledPastTheWindowOwnsNothingBeforeAnyPurge() {
        publish(TENANT, "alpha", "a1", "search");
        sql("UPDATE runtime.mcp_catalogs SET last_polled_at = now() - interval '121 seconds'");

        assertThat(catalogs.holds(TENANT, "alpha", "a1")).isFalse();
        assertThat(names()).isEmpty();
        assertThat(publish(TENANT, "beta", "b1", "search"))
                .isInstanceOf(Publication.Published.class);
        // Coming back, the expired relay is refused the name the other relay now owns.
        assertThat(publish(TENANT, "alpha", "a1", "search"))
                .isInstanceOf(Publication.Collision.class);
    }

    @Test
    void pollsKeepAVersionLivePastTheWindowCountedFromItsPublish() {
        publish(TENANT, "alpha", "a1", "search");

        // Two polls 100 s apart: each lands inside the window and refreshes it.
        sql("UPDATE runtime.mcp_catalogs SET last_polled_at = now() - interval '100 seconds'");
        assertThat(catalogs.holds(TENANT, "alpha", "a1")).isTrue();
        sql(
                "UPDATE runtime.mcp_catalogs SET last_polled_at = last_polled_at - interval '100 seconds'");

        assertThat(catalogs.holds(TENANT, "alpha", "a1")).isTrue();
        assertThat(names()).containsExactly("search");
    }

    @Test
    void aRelayHasAtMostFourLiveVersions() {
        for (int v = 1; v <= RelayProtocol.MAX_LIVE_VERSIONS; v++) {
            assertThat(publish(TENANT, "alpha", "v" + v, "search"))
                    .isInstanceOf(Publication.Published.class);
        }

        assertThat(publish(TENANT, "alpha", "v5", "search"))
                .isEqualTo(new Publication.TooManyVersions(RelayProtocol.MAX_LIVE_VERSIONS));
        // A version already held is refreshed, not counted again.
        assertThat(publish(TENANT, "alpha", "v4", "search"))
                .isInstanceOf(Publication.Published.class);
    }

    @Test
    void purgeDeletesOnlyExpiredVersionsWithTheirToolRows() {
        publish(TENANT, "alpha", "a1", "search");
        publish(TENANT, "beta", "b1", "fetch");
        sql(
                "UPDATE runtime.mcp_catalogs SET last_polled_at = now() - interval '121 seconds'"
                        + " WHERE relay = 'alpha'");

        catalogs.purge();

        assertThat(count("runtime.mcp_catalogs")).isEqualTo(1);
        assertThat(count("runtime.mcp_catalog_tools")).isEqualTo(1);
        assertThat(catalogs.holds(TENANT, "beta", "b1")).isTrue();
    }

    private List<String> names() {
        return catalogs.tools(TENANT).stream().map(ToolDefinition::name).toList();
    }

    private static long count(String table) {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement();
                var rs = s.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sql(String statement) {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate(statement);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
