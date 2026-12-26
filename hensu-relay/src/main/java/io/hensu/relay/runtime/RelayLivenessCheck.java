package io.hensu.relay.runtime;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.HealthCheckResponseBuilder;
import org.eclipse.microprofile.health.Liveness;

/// Reports the relay dead when one of its loops – the catalog publisher, a poller, an MCP
/// server's supervisor – has stopped without being told to.
///
/// Every loop survives a failed turn on its own, so this answers for what cannot be
/// survived – an error that ends a thread – which leaves the relay up but serving nothing,
/// and only a restart mends. Readiness cannot do that job: an unready relay is never
/// restarted.
@Liveness
@ApplicationScoped
public class RelayLivenessCheck implements HealthCheck {

    private final RelayRuntime runtime;

    /// Creates the check.
    ///
    /// @param runtime the running relay whose stalled loops are reported, not null
    @Inject
    public RelayLivenessCheck(RelayRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public HealthCheckResponse call() {
        List<String> stalled = runtime.stalled();
        HealthCheckResponseBuilder response =
                HealthCheckResponse.named("hensu-relay").status(stalled.isEmpty());
        for (int i = 0; i < stalled.size(); i++) {
            response.withData("stalled" + (i + 1), stalled.get(i));
        }
        return response.build();
    }
}
