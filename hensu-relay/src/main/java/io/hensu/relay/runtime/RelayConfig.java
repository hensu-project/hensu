package io.hensu.relay.runtime;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/// The relay's settings, `hensu.relay.*`, each also settable as an environment variable
/// (`HENSU_RELAY_SERVER_URL`, `HENSU_RELAY_TOKEN_FILE`, …).
///
/// Which MCP servers the relay runs is not here but in `relay.yaml`, which keeps that
/// document the CLI's `mcp.yaml` grammar exactly. The relay's name is not here either: it
/// is the `hensu_relay` claim of its token.
@ConfigMapping(prefix = "hensu.relay")
public interface RelayConfig {

    /// The Hensu server's base URL, behind the load balancer of its nodes.
    ///
    /// @return the URL, never null
    URI serverUrl();

    /// Where `relay.yaml` is.
    ///
    /// @return the path, `relay.yaml` in the working directory by default, never null
    @WithDefault("relay.yaml")
    Path config();

    /// Where stdio MCP servers start, and what `{workdir}` expands to.
    ///
    /// @return the directory, the relay's working directory by default, never null
    @WithDefault(".")
    Path workdir();

    /// The directory holding one file per `auth: {bearer: NAME}` secret.
    ///
    /// @return the directory, or empty when secrets come from the environment only
    Optional<Path> secretsDir();

    /// The relay token itself – for development; production supplies {@link #tokenFile()}.
    ///
    /// @return the encoded JWT, or empty
    Optional<String> token();

    /// The file holding the relay token, read again whenever it changes.
    ///
    /// @return the path, or empty
    Optional<Path> tokenFile();

    /// How many long polls run at once.
    ///
    /// @return at least 1
    @WithDefault("2")
    int pollers();

    /// How long one poll may wait for work; the server caps it.
    ///
    /// @return a positive duration
    @WithDefault("20s")
    Duration pollWait();

    /// How long any other request may take before it is abandoned and retried.
    ///
    /// @return a positive duration
    @WithDefault("10s")
    Duration requestTimeout();

    /// How many calls may run at once; a soft limit on the offers polls ask for.
    ///
    /// @return at least 1
    @WithDefault("64")
    int maxCalls();

    /// How often the catalog is rebuilt from the MCP servers when none announced a change.
    ///
    /// @return a positive duration
    @WithDefault("5m")
    Duration catalogRefresh();

    /// How long before the relay token expires a warning is logged.
    ///
    /// @return a duration, not negative
    @WithDefault("7d")
    Duration tokenWarning();

    /// How long acknowledged calls may take to finish once the relay is told to stop.
    ///
    /// A call still running after it is cancelled and completed as unknown, which its run
    /// reads as `TIMEOUT`, so this should cover the server's call deadline. Whatever
    /// stops the relay must also wait this long and a few seconds more before it kills
    /// the process – Kubernetes' `terminationGracePeriodSeconds`, Compose's
    /// `stop_grace_period` – or the drain is cut short.
    ///
    /// @return a positive duration
    @WithDefault("60s")
    Duration drainTimeout();

    /// Whether {@link #serverUrl()} may be plaintext `http:` to a host other than
    /// loopback.
    ///
    /// Off, such a URL is refused at startup, because the relay token and every call's
    /// arguments and result would cross the network in the clear. Turn it on only where
    /// the network is trusted – a test cluster, a private link that encrypts on its own.
    ///
    /// @return false by default
    @WithDefault("false")
    boolean allowPlaintext();
}
