package io.hensu.relay.runtime;

import io.hensu.relay.Relay;
import io.hensu.relay.RelayObserver;
import io.hensu.relay.RelayToken;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;

/// Turns what the relay engine reports into Prometheus metrics.
///
/// | Metric                                 | Type    | Tags               |
/// |----------------------------------------|---------|--------------------|
/// | `hensu_relay_calls_seconds`            | timer   | `server`, `status` |
/// | `hensu_relay_polls_seconds`            | timer   | `result`           |
/// | `hensu_relay_catalog_tools`            | gauge   | –                  |
/// | `hensu_relay_catalog_info`             | gauge   | `version`          |
/// | `hensu_relay_token_expiry_seconds`     | gauge   | –                  |
/// | `hensu_relay_server_connected`         | gauge   | `server`           |
/// | `hensu_relay_server_failures_total`    | counter | `server`           |
///
/// Alert on the poll timer's `result="success"` rate: a relay that stops polling leaves
/// its calls to settle `UNAVAILABLE`. `hensu_relay_server_connected` is 0 while a declared
/// MCP server is down and its tools are out of the catalog; the relay stays ready then,
/// so that gauge, not readiness, is what tells an operator.
///
/// @implNote **Server layer only.** Thread-safe: Micrometer meters are.
@Singleton
public class MicrometerRelayObserver implements RelayObserver {

    private final MeterRegistry registry;
    private volatile int catalogTools;
    private volatile Gauge catalogInfo;

    /// Creates the observer and registers the catalog-size gauge.
    ///
    /// @param registry where the relay's meters are registered, not null
    @Inject
    public MicrometerRelayObserver(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("hensu_relay_catalog_tools", this, o -> o.catalogTools)
                .description("Tools in the published catalog version")
                .register(registry);
    }

    /// Publishes the relay token's remaining lifetime, `NaN` without an expiry, and
    /// whether each declared MCP server is connected.
    ///
    /// @param relay the relay, not null
    void watch(Relay relay) {
        for (String server : relay.serverNames()) {
            Gauge.builder(
                            "hensu_relay_server_connected",
                            relay,
                            r -> r.disconnectedServers().containsKey(server) ? 0 : 1)
                    .description("1 while the declared MCP server is connected, else 0")
                    .tags("server", server)
                    .register(registry);
        }
        RelayToken token = relay.token();
        Gauge.builder(
                        "hensu_relay_token_expiry_seconds",
                        token,
                        t ->
                                t.expiresAt()
                                        .map(
                                                expiry ->
                                                        (double)
                                                                Duration.between(
                                                                                Instant.now(),
                                                                                expiry)
                                                                        .toSeconds())
                                        .orElse(Double.NaN))
                .description("Seconds until the relay token expires")
                .register(registry);
    }

    @Override
    public void callFinished(String server, String status, Duration duration) {
        Timer.builder("hensu_relay_calls")
                .description("Calls the relay acknowledged, by MCP server and outcome")
                .tags("server", server, "status", status)
                .register(registry)
                .record(duration);
    }

    @Override
    public void polled(boolean succeeded, Duration latency) {
        Timer.builder("hensu_relay_polls")
                .description("Long polls, by result")
                .tags("result", succeeded ? "success" : "failure")
                .register(registry)
                .record(latency);
    }

    @Override
    public synchronized void catalogPublished(String version, int tools) {
        catalogTools = tools;
        Gauge previous = catalogInfo;
        if (previous != null) {
            registry.remove(previous);
        }
        catalogInfo =
                Gauge.builder("hensu_relay_catalog_info", () -> 1)
                        .description("The published catalog version")
                        .tags("version", version)
                        .register(registry);
    }

    @Override
    public void serverFailed(String server) {
        Counter.builder("hensu_relay_server_failures")
                .description("MCP server start, answer or connection failures")
                .tags("server", server)
                .register(registry)
                .increment();
    }
}
