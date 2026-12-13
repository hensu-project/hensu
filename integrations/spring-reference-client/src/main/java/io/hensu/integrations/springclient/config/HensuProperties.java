package io.hensu.integrations.springclient.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// Externalized configuration for the Hensu reference client.
///
/// Bound from the `hensu.*` namespace in `application.yml`.
///
/// @param serverUrl base URL of the hensu-server instance (e.g. `http://localhost:8080`)
/// @param token     JWT bearer token; empty string disables auth header injection. Against a
///                  server with authentication on, the token's `groups` must carry both
///                  `hensu-api` (the REST calls) and `hensu-relay` (the tool relay)
/// @param tenantId  tenant identifier; must match the tenant JWT claim the server binds this
///                  relay's tool calls to
/// @param relayVersion the `Hensu-Relay-Version` the tool relay sends; the server answers 426
///                  outside its version window
/// @param demo      demo-specific settings controlling auto-start behavior
@ConfigurationProperties(prefix = "hensu")
public record HensuProperties(
        String serverUrl,
        String token,
        String tenantId,
        String relayVersion,
        Demo demo) {

    /// Demo execution settings.
    ///
    /// @param enabled    whether to auto-start a demo execution on application startup
    /// @param workflowId ID of the workflow to execute (must exist on the server)
    public record Demo(boolean enabled, String workflowId) {}
}
