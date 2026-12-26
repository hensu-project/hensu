package io.hensu.relay;

import io.hensu.mcp.config.McpConfig;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/// How one relay process talks to its Hensu server.
///
/// The relay's name is not a setting: it is the `hensu_relay` claim of the token the relay
/// holds ({@link RelayToken#relay()}), so no setting can disagree with the identity the
/// server enforces.
///
/// @param server the Hensu server's base URL, behind whatever load balancer fronts its
///     nodes, not null
/// @param version this relay's release, sent as `Hensu-Relay-Version` on every request,
///     not null
/// @param instance a random id for this process, sent as `Hensu-Relay-Instance` on every
///     request and written on every audit line, not null
/// @param pollers how many long polls run at once, at least 1
/// @param pollWait how long one poll may wait for work, positive; the server caps it
/// @param requestTimeout how long any request other than a poll may take before it is
///     abandoned and retried, positive
/// @param maxCalls how many calls may run at once; polls ask for no more offers than
///     there is room for, so it is a soft limit, at least 1
/// @param catalogRefresh how often the catalog is rebuilt from the MCP servers even when
///     none announced a change, positive
/// @param tokenWarning how long before the relay token expires a warning is logged,
///     not negative
/// @param allowPlaintext whether `server` may be a plaintext `http:` URL to a host other
///     than loopback; off, such a URL is refused, because the relay token and every
///     call's arguments and result would cross the network in the clear
public record RelaySettings(
        URI server,
        String version,
        String instance,
        int pollers,
        Duration pollWait,
        Duration requestTimeout,
        int maxCalls,
        Duration catalogRefresh,
        Duration tokenWarning,
        boolean allowPlaintext) {

    /// Validates the settings.
    ///
    /// @throws NullPointerException if a reference is null
    /// @throws IllegalArgumentException if a count or duration is out of range, or the
    ///     server URL is not `https:` – or `http:` to loopback, unless plaintext is allowed
    public RelaySettings {
        Objects.requireNonNull(server, "server must not be null");
        Objects.requireNonNull(version, "version must not be null");
        Objects.requireNonNull(instance, "instance must not be null");
        Objects.requireNonNull(pollWait, "pollWait must not be null");
        Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        Objects.requireNonNull(catalogRefresh, "catalogRefresh must not be null");
        Objects.requireNonNull(tokenWarning, "tokenWarning must not be null");
        if (!server.isAbsolute() || server.getHost() == null) {
            throw new IllegalArgumentException("server must be an absolute URL: " + server);
        }
        String scheme = server.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new IllegalArgumentException("server must be an http: or https: URL: " + server);
        }
        if (scheme.equals("http") && !allowPlaintext && !McpConfig.isLoopback(server.getHost())) {
            throw new IllegalArgumentException(
                    "server "
                            + server
                            + " is plaintext http: to a host other than loopback, so the relay"
                            + " token and every call's arguments and result would cross the"
                            + " network in the clear; use https:, or set"
                            + " hensu.relay.allow-plaintext=true on a network you trust");
        }
        if (pollers < 1 || maxCalls < 1) {
            throw new IllegalArgumentException("pollers and maxCalls must be at least 1");
        }
        if (!pollWait.isPositive()
                || !requestTimeout.isPositive()
                || !catalogRefresh.isPositive()
                || tokenWarning.isNegative()) {
            throw new IllegalArgumentException(
                    "pollWait, requestTimeout and catalogRefresh must be positive, tokenWarning"
                            + " not negative");
        }
    }
}
