package io.hensu.relay;

import io.hensu.mcp.BearerCredential;
import io.hensu.mcp.McpConnection;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.StdioMcpConnection;
import io.hensu.mcp.StreamableHttpMcpConnection;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/// Opens a connection to one declared MCP server.
///
/// A seam so the fleet can be exercised against connections a test controls; production
/// uses {@link #standard}.
@FunctionalInterface
public interface ServerConnector {

    /// Opens a connection and completes the MCP handshake.
    ///
    /// @param spec the declaration, not null
    /// @return the connected server, never null
    /// @throws McpException if the server cannot be started, reached or handshaken
    McpConnection open(McpServerSpec spec);

    /// The connector a relay runs with.
    ///
    /// A stdio server is launched with no containment – the relay's container is the
    /// boundary – from a hermetic environment: only `PATH`, `LANG`, `LC_ALL`, `TZ`,
    /// `TMPDIR` and its own `env:` entries, never the relay's token or secrets. A
    /// Streamable HTTP server is dialled with its `auth: {bearer: NAME}` credential
    /// resolved through `secrets` on every request; a declared credential that cannot be
    /// resolved stops the server from being dialled, rather than sending the request
    /// without it.
    ///
    /// @param workingDirectory where stdio servers start and what `{workdir}` expanded to,
    ///     not null
    /// @param environment the relay's environment the hermetic base is drawn from, not
    ///     null
    /// @param secrets resolves `auth: {bearer: NAME}`, not null
    /// @param allowedHosts the hosts a remote server may redirect a call to – every host
    ///     `relay.yaml` declares – not null
    /// @param client the outbound client shared by every remote server, not null
    /// @return the connector, never null
    static ServerConnector standard(
            Path workingDirectory,
            Map<String, String> environment,
            SecretResolver secrets,
            Set<String> allowedHosts,
            HttpClient client) {
        Objects.requireNonNull(workingDirectory, "workingDirectory must not be null");
        Objects.requireNonNull(environment, "environment must not be null");
        Objects.requireNonNull(secrets, "secrets must not be null");
        Set<String> hosts = Set.copyOf(allowedHosts);
        Objects.requireNonNull(client, "client must not be null");
        return spec ->
                switch (spec) {
                    case McpServerSpec.Stdio stdio ->
                            StdioMcpConnection.open(
                                    stdio, workingDirectory, UnaryOperator.identity(), environment);
                    case McpServerSpec.Http http -> {
                        BearerCredential credential = BearerCredential.NONE;
                        if (http.bearerKey() != null) {
                            if (secrets.resolve(http.bearerKey()).isEmpty()) {
                                throw new McpException(
                                        "auth.bearer '"
                                                + http.bearerKey()
                                                + "' is neither in the relay's environment nor a"
                                                + " file in its secrets directory",
                                        McpException.Delivery.NOT_SENT);
                            }
                            credential = secrets.credential(http.bearerKey());
                        }
                        yield StreamableHttpMcpConnection.open(http, credential, hosts, client);
                    }
                };
    }
}
