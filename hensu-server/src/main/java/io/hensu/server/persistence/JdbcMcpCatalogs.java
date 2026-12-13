package io.hensu.server.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.server.mcp.McpCatalogs;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;

/// PostgreSQL storage of the catalogs tenants' relays publish.
///
/// Liveness is judged by `now()` in every statement – `last_polled_at` inside the window
/// – so a version expires on time however late {@link #purge()} runs, and no node clock
/// takes part.
///
/// ### Serialised publishes
/// A publish runs in one transaction that first takes the tenant's advisory lock
/// (`pg_advisory_xact_lock(hashtext('hensu.mcp_catalogs'), hashtext(tenant_id))`) and only
/// then reads other relays' live tools. Under `READ COMMITTED` each statement takes a new
/// snapshot, so the collision check sees every publish that held the lock before it; two
/// publishes cannot both pass it. The two-key form keeps the lock apart from any other
/// advisory lock, and a 32-bit hash collision only makes two tenants' publishes wait on
/// each other.
///
/// @implNote Thread-safe. Each call takes its own pooled connection.
public final class JdbcMcpCatalogs extends McpCatalogs {

    private static final String SQL_LOCK =
            "SELECT pg_advisory_xact_lock(hashtext('hensu.mcp_catalogs'), hashtext(?))";

    private static final String SQL_COLLISIONS =
            """
            SELECT DISTINCT t.tool_name
              FROM runtime.mcp_catalog_tools t
              JOIN runtime.mcp_catalogs c USING (tenant_id, relay, version)
             WHERE t.tenant_id = ? AND t.relay <> ?
               AND c.last_polled_at > now() - make_interval(secs => ?)
               AND t.tool_name = ANY (?)
             ORDER BY t.tool_name
            """;

    private static final String SQL_OTHER_LIVE_VERSIONS =
            """
            SELECT count(*) AS live FROM runtime.mcp_catalogs
             WHERE tenant_id = ? AND relay = ? AND version <> ?
               AND last_polled_at > now() - make_interval(secs => ?)
            """;

    /// `xmax = 0` on the returned row tells an insert from an update of a held version.
    private static final String SQL_UPSERT_VERSION =
            """
            INSERT INTO runtime.mcp_catalogs (tenant_id, relay, version, tools)
            VALUES (?, ?, ?, ?::jsonb)
            ON CONFLICT (tenant_id, relay, version) DO UPDATE SET last_polled_at = now()
            RETURNING (xmax = 0) AS inserted
            """;

    private static final String SQL_INSERT_TOOLS =
            """
            INSERT INTO runtime.mcp_catalog_tools (tenant_id, relay, version, tool_name)
            SELECT ?, ?, ?, unnest(?::text[])
            ON CONFLICT DO NOTHING
            """;

    private static final String SQL_HOLDS =
            """
            WITH live AS (
                SELECT last_polled_at FROM runtime.mcp_catalogs
                 WHERE tenant_id = ? AND relay = ? AND version = ?
                   AND last_polled_at > now() - make_interval(secs => ?)),
            refreshed AS (
                UPDATE runtime.mcp_catalogs c
                   SET last_polled_at = now()
                  FROM live
                 WHERE c.tenant_id = ? AND c.relay = ? AND c.version = ?
                   AND live.last_polled_at <= now() - make_interval(secs => ?))
            SELECT count(*) AS live FROM live
            """;

    private static final String SQL_LIVE_IDS =
            """
            SELECT relay, version FROM runtime.mcp_catalogs
             WHERE tenant_id = ? AND last_polled_at > now() - make_interval(secs => ?)
            """;

    private static final String SQL_LIVE =
            """
            SELECT relay, version, tools::text AS tools FROM runtime.mcp_catalogs
             WHERE tenant_id = ? AND last_polled_at > now() - make_interval(secs => ?)
             ORDER BY published_at DESC, relay, version
            """;

    private static final String SQL_PURGE =
            """
            DELETE FROM runtime.mcp_catalogs
             WHERE last_polled_at <= now() - make_interval(secs => ?)
            """;

    private final DataSource dataSource;
    private final JdbcSupport jdbc;
    private final ObjectMapper mapper;
    private final double livenessSeconds;
    private final double refreshSeconds;

    /// @param dataSource the connection pool, not null
    /// @param mapper the server's configured mapper, not null
    /// @param liveness how long a version stays live without a poll naming it, positive
    public JdbcMcpCatalogs(DataSource dataSource, ObjectMapper mapper, Duration liveness) {
        super(mapper, liveness);
        this.dataSource = dataSource;
        this.jdbc = new JdbcSupport(dataSource);
        this.mapper = mapper;
        this.livenessSeconds = liveness.toMillis() / 1000.0;
        this.refreshSeconds = refreshInterval().toMillis() / 1000.0;
    }

    @Override
    public Publication publish(String tenantId, String relay, Catalog catalog) {
        String[] names = catalog.names().toArray(String[]::new);
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Publication publication = publish(conn, tenantId, relay, catalog, names);
                if (publication instanceof Publication.Published) {
                    conn.commit();
                } else {
                    conn.rollback();
                }
                return publication;
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new PersistenceException(
                    "Failed to publish catalog " + catalog.version() + " of " + tenantId, e);
        }
    }

    private Publication publish(
            Connection conn, String tenantId, String relay, Catalog catalog, String[] names)
            throws SQLException {
        try (var ps = conn.prepareStatement(SQL_LOCK)) {
            ps.setString(1, tenantId);
            ps.execute();
        }
        List<String> collisions = new ArrayList<>();
        try (var ps = conn.prepareStatement(SQL_COLLISIONS)) {
            ps.setString(1, tenantId);
            ps.setString(2, relay);
            ps.setDouble(3, livenessSeconds);
            ps.setArray(4, conn.createArrayOf("text", names));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    collisions.add(rs.getString("tool_name"));
                }
            }
        }
        if (!collisions.isEmpty()) {
            return new Publication.Collision(List.copyOf(collisions));
        }
        try (var ps = conn.prepareStatement(SQL_OTHER_LIVE_VERSIONS)) {
            ps.setString(1, tenantId);
            ps.setString(2, relay);
            ps.setString(3, catalog.version());
            ps.setDouble(4, livenessSeconds);
            try (var rs = ps.executeQuery()) {
                rs.next();
                if (rs.getLong("live") >= RelayProtocol.MAX_LIVE_VERSIONS) {
                    return new Publication.TooManyVersions(RelayProtocol.MAX_LIVE_VERSIONS);
                }
            }
        }
        boolean inserted;
        try (var ps = conn.prepareStatement(SQL_UPSERT_VERSION)) {
            ps.setString(1, tenantId);
            ps.setString(2, relay);
            ps.setString(3, catalog.version());
            ps.setString(4, catalog.tools().toString());
            try (var rs = ps.executeQuery()) {
                rs.next();
                inserted = rs.getBoolean("inserted");
            }
        }
        if (inserted) {
            try (var ps = conn.prepareStatement(SQL_INSERT_TOOLS)) {
                ps.setString(1, tenantId);
                ps.setString(2, relay);
                ps.setString(3, catalog.version());
                ps.setArray(4, conn.createArrayOf("text", names));
                ps.executeUpdate();
            }
        }
        return new Publication.Published();
    }

    @Override
    public boolean holds(String tenantId, String relay, String version) {
        return jdbc.queryOne(
                                SQL_HOLDS,
                                ps -> {
                                    ps.setString(1, tenantId);
                                    ps.setString(2, relay);
                                    ps.setString(3, version);
                                    ps.setDouble(4, livenessSeconds);
                                    ps.setString(5, tenantId);
                                    ps.setString(6, relay);
                                    ps.setString(7, version);
                                    ps.setDouble(8, refreshSeconds);
                                },
                                rs -> rs.getLong("live"),
                                "Failed to check catalog " + version + " of " + tenantId)
                        .orElse(0L)
                > 0;
    }

    @Override
    public void purge() {
        jdbc.update(
                SQL_PURGE,
                ps -> ps.setDouble(1, livenessSeconds),
                "Failed to purge expired catalogs");
    }

    @Override
    protected Set<VersionId> liveIds(String tenantId) {
        return new HashSet<>(
                jdbc.queryList(
                        SQL_LIVE_IDS,
                        ps -> {
                            ps.setString(1, tenantId);
                            ps.setDouble(2, livenessSeconds);
                        },
                        rs -> new VersionId(rs.getString("relay"), rs.getString("version")),
                        "Failed to read the live catalogs of " + tenantId));
    }

    @Override
    protected List<Version> live(String tenantId) {
        return jdbc.queryList(
                SQL_LIVE,
                ps -> {
                    ps.setString(1, tenantId);
                    ps.setDouble(2, livenessSeconds);
                },
                rs -> {
                    try {
                        return new Version(
                                new VersionId(rs.getString("relay"), rs.getString("version")),
                                mapper.readTree(rs.getString("tools")));
                    } catch (Exception e) {
                        throw new PersistenceException("Unreadable catalog of " + tenantId, e);
                    }
                },
                "Failed to read the live catalogs of " + tenantId);
    }
}
