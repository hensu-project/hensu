package io.hensu.server.api;

import io.hensu.core.util.LogSanitizer;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.mcp.relay.RelayVersions;
import io.hensu.server.mcp.RelayLimits;
import io.hensu.server.security.RequestRelayResolver;
import io.hensu.server.security.RequestTenantResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/// Admits a relay request before its resource runs: the token's relay name is valid, the
/// relay's version is inside the window, and the relay is under its request rate.
///
/// | Refusal | When                                                                     |
/// |---------|--------------------------------------------------------------------------|
/// | `403`   | The token's `hensu_relay` claim is outside the relay name pattern        |
/// | `426`   | `Hensu-Relay-Version` is missing or outside the window, with `{oldestSupported}` |
/// | `429`   | The relay is over `hensu.mcp.relay.rate` on this node, with `Retry-After` |
///
/// The server's own release is `quarkus.application.version`, judged by
/// {@link RelayVersions} exactly as a relay judges the server. `Hensu-Relay-Instance` is
/// only logged, never routed on or stored.
@Provider
@RelayEndpoint
public class RelayProtocolFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(RelayProtocolFilter.class);

    private final RequestTenantResolver tenantResolver;
    private final RequestRelayResolver relayResolver;
    private final RelayLimits limits;
    private final RelayVersions.Release server;

    @Inject
    public RelayProtocolFilter(
            RequestTenantResolver tenantResolver,
            RequestRelayResolver relayResolver,
            RelayLimits limits,
            @ConfigProperty(name = "quarkus.application.version") String serverVersion) {
        this.tenantResolver = tenantResolver;
        this.relayResolver = relayResolver;
        this.limits = limits;
        this.server =
                RelayVersions.parse(serverVersion)
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "Server version '"
                                                        + serverVersion
                                                        + "' is not major.minor"));
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String relay = relayResolver.relay();
        String version = request.getHeaderString(RelayProtocol.VERSION_HEADER);
        if (!RelayVersions.serves(server, version)) {
            String oldest = RelayVersions.oldestServed(server).toString();
            LOG.debugv(
                    "Relay {0} (instance {1}) on version {2} refused; oldest served {3}",
                    relay,
                    instance(request.getHeaderString(RelayProtocol.INSTANCE_HEADER)),
                    LogSanitizer.sanitize(version),
                    oldest);
            request.abortWith(
                    Response.status(426)
                            .type(MediaType.APPLICATION_JSON)
                            .entity(Map.of(RelayProtocol.OLDEST_SUPPORTED, oldest))
                            .build());
            return;
        }
        String tenantId = tenantResolver.tenantId();
        Optional<Duration> wait = limits.admit(tenantId, relay);
        if (wait.isPresent()) {
            LOG.debugv(
                    "Relay {0} of tenant {1} (instance {2}) over its rate",
                    relay,
                    tenantId,
                    instance(request.getHeaderString(RelayProtocol.INSTANCE_HEADER)));
            request.abortWith(tooMany(wait.get()));
        }
    }

    /// Answers `429` with a `Retry-After` of at least one second.
    ///
    /// @param wait how long until a request would be admitted, not null
    /// @return the response, never null
    static Response tooMany(Duration wait) {
        long seconds = Math.max(1, (wait.toMillis() + 999) / 1000);
        return Response.status(Response.Status.TOO_MANY_REQUESTS)
                .header("Retry-After", seconds)
                .build();
    }

    /// Returns a relay instance id, fit for a log line.
    ///
    /// @param header the `Hensu-Relay-Instance` value, may be null
    /// @return the sanitized id, cut to 64 characters, `-` when absent
    static String instance(String header) {
        if (header == null || header.isBlank()) {
            return "-";
        }
        return LogSanitizer.sanitize(header.length() > 64 ? header.substring(0, 64) : header);
    }
}
