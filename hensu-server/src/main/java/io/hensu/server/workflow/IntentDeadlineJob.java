package io.hensu.server.workflow;

import io.hensu.server.mcp.McpCatalogs;
import io.hensu.server.mcp.ToolIntents;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/// Applies tool-intent deadlines: withdraws unacknowledged offers so they are offered
/// again, settles started calls past their deadline as `TIMEOUT`, and intents no relay took
/// as `UNAVAILABLE`. On the same schedule it purges relay catalog versions past the
/// liveness window – housekeeping only, since every catalog read judges liveness itself.
///
/// Every node runs it; each transition is one conditional statement, so concurrent runs
/// apply each deadline once.
///
/// | Property                       | Default | Description                                  |
/// |--------------------------------|---------|----------------------------------------------|
/// | `hensu.mcp.ack-deadline`       | `10s`   | How long an offer waits for acknowledgement  |
/// | `hensu.mcp.call-deadline`      | `60s`   | How long an acknowledged call may take       |
/// | `hensu.mcp.dispatch-deadline`  | `5m`    | How long an intent waits for any relay       |
/// | `hensu.mcp.relay-liveness`     | `2m`    | How long a catalog version stays live unpolled |
@ApplicationScoped
public class IntentDeadlineJob {

    private static final Logger LOG = Logger.getLogger(IntentDeadlineJob.class);

    private final ToolIntents intents;
    private final McpCatalogs catalogs;

    @Inject
    public IntentDeadlineJob(ToolIntents intents, McpCatalogs catalogs) {
        this.intents = intents;
        this.catalogs = catalogs;
    }

    @Scheduled(every = "1s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        try {
            intents.expireDeadlines();
        } catch (RuntimeException e) {
            LOG.debugv("Deadline sweep failed: {0}", e.getMessage());
        }
        try {
            catalogs.purge();
        } catch (RuntimeException e) {
            LOG.debugv("Catalog purge failed: {0}", e.getMessage());
        }
    }
}
