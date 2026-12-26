package io.hensu.relay.runtime;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.HealthCheckResponseBuilder;
import org.eclipse.microprofile.health.Readiness;

/// Reports the relay ready once its catalog is published, a poll has succeeded recently
/// and its token is usable – and not ready while it drains, with every reason in the
/// response. A declared MCP server that is down is shown beside the verdict without
/// changing it: the relay serves the other servers, and no replacement could reach the
/// missing one any better.
@Readiness
@ApplicationScoped
public class RelayReadinessCheck implements HealthCheck {

    private final RelayRuntime runtime;

    /// Creates the check.
    ///
    /// @param runtime the running relay whose readiness is reported, not null
    @Inject
    public RelayReadinessCheck(RelayRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public HealthCheckResponse call() {
        io.hensu.relay.Readiness readiness = runtime.readiness();
        HealthCheckResponseBuilder response =
                HealthCheckResponse.named("hensu-relay").status(readiness.ready());
        for (int i = 0; i < readiness.reasons().size(); i++) {
            response.withData("reason" + (i + 1), readiness.reasons().get(i));
        }
        runtime.disconnectedServers()
                .forEach((server, reason) -> response.withData("down:" + server, reason));
        return response.build();
    }
}
