package io.hensu.relay.runtime;

import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.StreamableHttpMcpConnection;
import io.hensu.mcp.config.McpConfig;
import io.hensu.relay.Readiness;
import io.hensu.relay.Relay;
import io.hensu.relay.RelaySettings;
import io.hensu.relay.RelayToken;
import io.hensu.relay.SecretResolver;
import io.hensu.relay.ServerConnector;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/// Runs the relay engine for the life of the Quarkus application.
///
/// Builds the engine from {@link RelayConfig} and `relay.yaml` at startup and drains it at
/// shutdown, so a `SIGTERM` lets acknowledged calls finish and complete before the process
/// exits. The engine knows nothing of Quarkus; this class is the whole binding.
///
/// @implNote **Server layer only.** Depends on Quarkus ArC; the engine in `io.hensu.relay`
///     does not.
@Singleton
public class RelayRuntime {

    private static final Logger LOG = Logger.getLogger(RelayRuntime.class);

    private final RelayConfig config;
    private final MicrometerRelayObserver observer;
    private final String version;
    private final String instance = UUID.randomUUID().toString();
    private volatile Relay relay;
    private HttpClient http;

    /// Creates the runtime; the engine itself is built at startup.
    ///
    /// @param config the relay's configuration, not null
    /// @param observer where the engine reports what it does, as metrics, not null
    /// @param version this relay's version, presented to the server, which refuses one it no
    ///     longer serves, not null
    @Inject
    public RelayRuntime(
            RelayConfig config,
            MicrometerRelayObserver observer,
            @ConfigProperty(name = "quarkus.application.version") String version) {
        this.config = config;
        this.observer = observer;
        this.version = version;
    }

    void onStart(@Observes StartupEvent event) {
        Path workdir = config.workdir().toAbsolutePath().normalize();
        List<McpServerSpec> servers = servers(workdir);
        RelayToken token = token();
        Map<String, String> environment = System.getenv();
        SecretResolver secrets = new SecretResolver(environment, config.secretsDir().orElse(null));
        Set<String> hosts = new LinkedHashSet<>();
        servers.stream()
                .filter(McpServerSpec.Http.class::isInstance)
                .map(spec -> ((McpServerSpec.Http) spec).host())
                .forEach(hosts::add);
        HttpClient mcpClient = StreamableHttpMcpConnection.defaultClient();
        http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
        RelaySettings settings =
                new RelaySettings(
                        config.serverUrl(),
                        version,
                        instance,
                        config.pollers(),
                        config.pollWait(),
                        config.requestTimeout(),
                        config.maxCalls(),
                        config.catalogRefresh(),
                        config.tokenWarning(),
                        config.allowPlaintext());
        relay =
                new Relay(
                        settings,
                        servers,
                        ServerConnector.standard(workdir, environment, secrets, hosts, mcpClient),
                        token,
                        observer,
                        System.out,
                        http);
        observer.watch(relay);
        relay.start();
        LOG.infov(
                "hensu-relay {0} started with {1} MCP server(s) from {2}",
                version, servers.size(), config.config());
    }

    void onStop(@Observes ShutdownEvent event) {
        Relay running = relay;
        if (running != null) {
            running.drain(config.drainTimeout());
        }
        if (http != null) {
            http.close();
        }
    }

    /// Returns whether the relay is serving calls, for the readiness probe.
    ///
    /// @return the readiness, never null
    public Readiness readiness() {
        Relay running = relay;
        return running == null
                ? Readiness.of(List.of("the relay has not started"))
                : running.readiness();
    }

    /// Returns the relay's loops that stopped unasked, for the liveness probe.
    ///
    /// @return a description of each, never null (empty while the relay is alive or has
    ///     not started)
    public List<String> stalled() {
        Relay running = relay;
        return running == null ? List.of() : running.stalled();
    }

    /// Returns the declared MCP servers that are not connected, for the readiness probe
    /// to show beside its verdict.
    ///
    /// @return server name to its last failure, never null
    public Map<String, String> disconnectedServers() {
        Relay running = relay;
        return running == null ? Map.of() : running.disconnectedServers();
    }

    private List<McpServerSpec> servers(Path workdir) {
        Path file = config.config().toAbsolutePath().normalize();
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException(
                    "No relay.yaml at "
                            + file
                            + "; set hensu.relay.config (HENSU_RELAY_CONFIG) to the file declaring"
                            + " the MCP servers this relay runs");
        }
        try {
            return McpConfig.parse(Files.readString(file), workdir, McpConfig.Dialect.RELAY);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    private RelayToken token() {
        if (config.token().isPresent() && config.tokenFile().isPresent()) {
            throw new IllegalStateException(
                    "Set hensu.relay.token or hensu.relay.token-file, not both");
        }
        if (config.tokenFile().isPresent()) {
            return RelayToken.file(config.tokenFile().get());
        }
        return config.token()
                .filter(value -> !value.isBlank())
                .map(RelayToken::of)
                .orElseGet(RelayToken::none);
    }
}
