package io.hensu.relay;

import io.hensu.mcp.McpConnection;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.McpToolCatalog;
import java.util.Objects;

/// A connected MCP server together with the `relay.yaml` entry it was started from.
///
/// @param spec the declaration, not null
/// @param connection the open connection, not null
public record RelayRoute(McpServerSpec spec, McpConnection connection)
        implements McpToolCatalog.Route {

    /// Validates the route.
    ///
    /// @throws NullPointerException if either component is null
    public RelayRoute {
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(connection, "connection must not be null");
    }
}
