# Hensu Server

Quarkus-based HTTP server for multi-tenant AI workflow execution with MCP (Model Context Protocol) integration.

## Overview

The `hensu-server` module extends `hensu-core` with:

- **REST API** for workflow definition management and execution
- **Multi-Tenant Isolation** using Java 25 ScopedValues
- **MCP Relay** for external tool integration: the tenant's relay pulls tool calls (server never executes locally)
- **Human-in-the-Loop** support with review workflows
- **SSE Streaming** for real-time execution monitoring

## Architecture

The server is a **GraalVM native image** that receives pre-compiled workflow JSON from the CLI.
It initializes core infrastructure via `HensuFactory.builder()` and delegates all tool execution
to external MCP servers.

```mermaid
flowchart TD
    subgraph server["hensu-server"]
        direction TB
        subgraph api["Interface Layer"]
            direction LR
            rest(["REST API\n(Workflows + Executions)"]) ~~~ mcpgw(["MCP Relay\n(pull)"])
        end
        subgraph runtime["Server Runtime"]
            direction LR
            sae(["ServerAction\nExecutor (send)"]) ~~~ tc(["TenantContext\n(ScopedValue)"]) ~~~ es(["ExecutionStore\n(claims + journal)"])
        end
        subgraph core["hensu-core (HensuEnvironment)"]
            direction LR
            we(["WorkflowExecutor"]) ~~~ ar(["AgentRegistry"]) ~~~ re(["RubricEngine"])
            wr(["WorkflowRepository"]) ~~~ tr(["ToolRouter"])
        end
        api --> runtime --> core
    end

    style server fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style api fill:#3a3a3c, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style runtime fill:#3a3a3c, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style core fill:#3a3a3c, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style rest fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style mcpgw fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style sae fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style tc fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style es fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style we fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style ar fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style re fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style wr fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style tr fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px

    linkStyle default stroke:#0A84FF, stroke-width:1px
```

## Local Development

JWT authentication is required in all profiles — including dev mode. Each developer generates
their own RSA keypair; keys are gitignored and never committed.

See **[Local Development](../docs/developer-guide-server.md#local-development)** in the Server
Developer Guide for the full setup (keypair generation, docker-compose, token generation).

Quick reference:

```bash
# 1. Configure environment
cp .env.example .env  # fill in HENSU_DB_PASSWORD

# 2. Generate keypair
mkdir -p dev/keys
openssl genrsa -out dev/keys/privateKey.pem 2048
openssl rsa -in dev/keys/privateKey.pem -pubout -out dev/keys/publicKey.pem
# Then set HENSU_JWT_PUBLIC_KEY=file:/absolute/path/to/repo/dev/keys/publicKey.pem in .env

# 3. Start database
docker-compose up -d

# 4. Run server (Flyway migrations run automatically)
./gradlew :hensu-server:quarkusDev

# 5. Get a token (valid 1 hour)
TOKEN=$(bash dev/gen-jwt.sh)
```

---

## Quick Start

> Requires local development setup above. Use `$TOKEN` from step 5.

### Running the Server

```bash
# Development mode with hot reload
./gradlew :hensu-server:quarkusDev

# Production build
./gradlew :hensu-server:build
java -jar hensu-server/build/quarkus-app/quarkus-run.jar
```

### Push a Workflow (CLI → Server)

```bash
# Build (compile DSL to JSON) then push to server
hensu build my-workflow -d working-dir
hensu push my-workflow

# Or directly via curl
curl -X POST http://localhost:8080/api/v1/workflows \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer <jwt>" \
  -d @workflow.json

# Response (201 Created)
{"id": "order-processing", "version": "1.0.0", "created": true}
```

### Start an Execution

```bash
curl -X POST http://localhost:8080/api/v1/executions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer <jwt>" \
  -d '{"workflowId": "order-processing", "context": {"orderId": "ORD-456"}}'

# Response (202 Accepted)
{"executionId": "exec-abc-123", "workflowId": "order-processing"}
```

## REST API

All API and MCP endpoints require a valid JWT bearer token
(`Authorization: Bearer <jwt>`).
Tenant identity is extracted from the `tenant_id` claim. JWT is required in every profile
except `inmem` (the integration-test profile), where authentication is disabled and a default
tenant is used (see [Local Development](#local-development)).

### Workflow Definition Management

Terraform/kubectl-style operations for managing workflow definitions (CLI integration).

| Method   | Path                             | Description                                                   |
|----------|----------------------------------|---------------------------------------------------------------|
| `POST`   | `/api/v1/workflows`              | Push workflow (create or update; validates sub-workflow refs) |
| `GET`    | `/api/v1/workflows`              | List all workflows for tenant                                 |
| `GET`    | `/api/v1/workflows/{workflowId}` | Pull workflow definition                                      |
| `DELETE` | `/api/v1/workflows/{workflowId}` | Delete workflow                                               |

Push is serialized cluster-wide by `WorkflowPushLock` (pg_advisory_xact_lock with JVM
fallback) and runs `SubWorkflowGraphValidator` over the forward-reachable sub-workflow
graph — rejecting cycles and dangling `target` references before any row is written.
See [Sub-Workflows](#sub-workflows) below.

### Execution Operations

Runtime operations for starting and managing workflow executions (client integration).

| Method | Path                                        | Description                                        |
|--------|---------------------------------------------|----------------------------------------------------|
| `POST` | `/api/v1/executions`                        | Start workflow execution                           |
| `GET`  | `/api/v1/executions/{executionId}`          | Get execution status                               |
| `GET`  | `/api/v1/executions/{executionId}/events`   | Subscribe to execution events (SSE stream)         |
| `POST` | `/api/v1/executions/{executionId}/resume`   | Resume paused execution                            |
| `GET`  | `/api/v1/executions/{executionId}/result`   | Get final output (public context, `_`-keys hidden) |
| `GET`  | `/api/v1/executions/paused`                 | List paused executions                             |

Every node answers every request: start, resume, status, events and the relay protocol all work
wherever the load balancer sends them, and no tenant affinity is needed. Start writes the execution
with its claim before answering `202`. A client that may retry a start sends `Idempotency-Key`
(1–255 characters from `[A-Za-z0-9._:-]`): a retry with the same key and body answers `202` with the
execution the first request created, and the same key with a different body answers **422**. Resume answers **409 Conflict** when the execution is not
paused – it is running, or another resume took it first – and **404** for an unknown id. A node
that cannot reach PostgreSQL answers **503** with `Retry-After` and reports not-ready at
`/q/health/ready`. See [Multi-Node Execution](../docs/developer-guide-server.md#multi-node-execution)
in the Server Developer Guide.

### MCP Relay (Pull)

The server opens no connection to a tenant. A tool call becomes a durable intent in PostgreSQL, and
the tenant's relay pulls it from any node, acknowledges it, runs it against its own MCP servers, and
posts the outcome back to any node:

- **Poll**: the relay long-polls for its tenant's pending calls and receives each under a single-use offer token
- **Ack, then execute**: `204` means execute, `409` means do not. Only one token is ever acknowledged per call, so a relay that executes each acknowledged token once executes each call at most once
- **Complete**: the first outcome wins. A call acknowledged but not completed within `hensu.mcp.call-deadline` settles as `TIMEOUT` (outcome unknown); one no relay acknowledged within `hensu.mcp.dispatch-deadline` settles as `UNAVAILABLE` (did not run)
- **Tenant binding**: every request is scoped to the JWT `tenant_id` claim; a relay sees, acknowledges and completes only its own tenant's calls

```mermaid
flowchart LR
    subgraph client["Tenant Relay"]
        direction TB
        poll(["poll"])
        ack(["ack · execute"])
        done(["complete"])
    end

    subgraph server["Hensu Server · any node"]
        direction TB
        api(["McpRelayResource"])
    end

    subgraph db["PostgreSQL"]
        direction TB
        intents["runtime.tool_intents"]
    end

    poll -->|"POST /mcp/v1/poll"| api
    ack -->|"POST …/ack"| api
    done -->|"POST …/complete"| api
    api -->|"offer · start · settle"| intents

    style client fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style server fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style db fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style poll fill:#2c2c2e, stroke:#0A84FF, color:#ebebf5, stroke-width:1px
    style ack fill:#2c2c2e, stroke:#0A84FF, color:#ebebf5, stroke-width:1px
    style done fill:#2c2c2e, stroke:#0A84FF, color:#ebebf5, stroke-width:1px
    style api fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style intents fill:#2c2c2e, stroke:#48484a, color:#8e8e93, stroke-width:1px

    linkStyle 0,1,2 stroke:#0A84FF, stroke-width:1px
    linkStyle 3 stroke:#48484a, stroke-width:1px
```

| Method | Path                             | Description                                                                                                                                  |
|--------|----------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|
| `PUT`  | `/mcp/v1/catalog`                | Publish the relay's tool catalog: `{"version": "...", "tools": [...]}`                                                                       |
| `POST` | `/mcp/v1/poll`                   | Wait up to `waitMs` for pending calls: `{"catalogVersion": "...", "max": 8, "waitMs": 25000}`; 409 when the version is not the published one |
| `POST` | `/mcp/v1/tasks/{token}/ack`      | Acknowledge an offer before executing it; 204 execute, 409 do not                                                                            |
| `POST` | `/mcp/v1/tasks/{token}/complete` | Record the outcome: `{"result": {...}}` or `{"error": {...}}`; 409 when already settled, 404 for an unknown token                            |

[`hensu-relay`](../hensu-relay/README.md) implements the relay as a deployable of its own; the
[Spring reference client](../integrations/spring-reference-client/README.md) implements it inside an
application.

### Event Streaming (SSE)

| Method | Path                                      | Description                      |
|--------|-------------------------------------------|----------------------------------|
| `GET`  | `/api/v1/executions/{executionId}/events` | SSE stream for execution events  |
| `GET`  | `/api/v1/executions/events`               | SSE stream for all tenant events |

### Input Validation & Error Responses

All identifiers in path and query parameters (`workflowId`, `executionId`) are
validated with the `@ValidId` constraint: alphanumeric start, followed by alphanumeric characters,
dots, hyphens, or underscores (1–255 chars). The optional `Idempotency-Key` header of a start is
validated with `@ValidIdempotencyKey` (1–255 chars from `[A-Za-z0-9._:-]`). Workflow request
bodies are deep-validated by `@ValidWorkflow`, which walks the entire object graph to ensure all
embedded identifiers are well-formed and free-text fields (prompts, instructions, rubric content)
are free of dangerous control characters. `LogSanitizer` provides defense-in-depth by stripping
CR/LF from user-derived values at log call sites.

Invalid input returns `400 Bad Request` with a JSON error body:

```json
{"error": "workflowId: must be a valid identifier (alphanumeric, dots, hyphens, underscores; 1-255 chars)", "status": 400}
```

See the [Server Developer Guide — Input Validation](../docs/developer-guide-server.md#input-validation) for details.

### Execution Event Types

- `execution.started` - Execution began
- `execution.paused` - Awaiting human review
- `execution.completed` - Workflow finished
- `execution.error` - Error occurred
- `tool.invoked` - An agent asked to run a tool
- `tool.settled` - A tool invocation finished, whatever the outcome

The two tool events carry argument *names* without their values: an SSE stream is the least
controlled sink in the system, and an argument may be large or carry a credential. They are
published unconditionally, on both the start and the resume path, so a client following an
unattended run sees the tool trail without enabling verbose logging.

## Key Components

### Server Initialization

The server initializes core infrastructure via CDI:

1. `HensuEnvironmentProducer` creates `HensuEnvironment` via `HensuFactory.builder()`
2. `ServerConfiguration` delegates core components for CDI injection
3. `ServerActionExecutor` routes `Action.Send` to registered handlers and rejects `Action.Execute` (local command execution). Agent tool calls no longer take this path — they go through the `ToolRouter`

See [Server Developer Guide](../docs/developer-guide-server.md) for implementation details.

### Tenant Context

Thread-safe tenant isolation using Java 25 ScopedValues:

```java
TenantInfo tenant = TenantInfo.simple("tenant-123");
TenantContext.runAs(tenant, () -> {
    // All code in this scope has tenant context
    TenantInfo current = TenantContext.current();
    // MCP calls, DB queries, etc. are tenant-scoped
});
```

### Persistence

Repository interfaces and in-memory defaults live in `hensu-core`. The server provides PostgreSQL
implementations via plain JDBC + Flyway. `HensuEnvironmentProducer` and `PersistenceProducer`
conditionally wire the JDBC implementations when a DataSource is available, otherwise in-memory
ones with the same state machine.

- `WorkflowRepository` (`io.hensu.core.workflow`) — Workflow definition storage
- `WorkflowStateReader` (`io.hensu.core.state`) — Execution state queries, served by `ExecutionStore`
- `JdbcWorkflowRepository` / `JdbcExecutionStore` — PostgreSQL implementations (JSONB columns)
- **Execution store**: `ExecutionStore` is the only writer of execution state. Every write – checkpoint,
  journal record, tool intent, settlement – is one SQL statement fenced on the run's claim epoch, so a
  run that lost its claim stops at its next write
- **Checkpoint hook**: `WorkflowExecutor` calls `listener.onCheckpoint(state)` before each node execution;
  between checkpoints the model turns of the attempt in progress and nested-flow checkpoints are
  journaled, so a recovered run replays them instead of redoing the work
- **Multi-node execution**: claims expire by the database clock; `ClaimRenewalJob` renews live claims,
  `ExecutionPickupJob` resumes released and expired executions on any node, and a node that shuts down
  releases its claims at once – see
  [Server Developer Guide — Multi-Node Execution](../docs/developer-guide-server.md#multi-node-execution)
- **`inmem` profile**: `quarkus.datasource.active=false` disables PostgreSQL; `quarkus.scheduler.enabled=false`
  disables the claim, pickup and deadline jobs for in-memory-only operation

### Sub-Workflows

`SubWorkflowNode` lets a parent workflow delegate to another workflow by id. The server
adds three guarantees on top of core execution:

- **Push-time validation** (`WorkflowRegistryService` → `SubWorkflowGraphValidator`): a single
  DFS walks the forward-reachable sub-workflow graph from the incoming workflow, rejecting
  cycles and dangling `target` references. Unresolved ids are looked up lazily via
  `WorkflowRepository.findById(tenant, id)`, so validation always reflects the post-push
  graph without an intermediate write.
- **Cluster-wide serialization** (`WorkflowPushLock`): push acquires `pg_advisory_xact_lock`
  (JVM-lock fallback when the datasource is inactive) so two concurrent nodes cannot each
  observe a clean graph and together introduce a cycle.
- **Runtime isolation**: `_tenant_id` is propagated into the child context and child lookup
  uses the tenant-scoped `WorkflowRepository`, so a workflow can never resolve a child from
  a different tenant. Recursion depth is bounded by `SubWorkflowNodeExecutor.MAX_DEPTH = 16`
  (tracked via `_sub_workflow_depth`).

See [Sub-Workflow Validation on Push](../docs/developer-guide-server.md#sub-workflow-validation-on-push)
in the Server Developer Guide for the push pipeline.

## Configuration

### application.properties

```properties
# HTTP Server
quarkus.http.port=8080
quarkus.http.host=0.0.0.0
# MCP relay protocol
hensu.mcp.ack-deadline=10s
hensu.mcp.call-deadline=60s
hensu.mcp.dispatch-deadline=5m
hensu.mcp.poll-wait=25s
# PostgreSQL
# Dev: docker-compose (set HENSU_DB_USER, HENSU_DB_PASSWORD, HENSU_DB_NAME in .env)
# Prod: set HENSU_DB_URL, HENSU_DB_USER, HENSU_DB_PASSWORD as environment variables
quarkus.datasource.db-kind=postgresql
%dev.quarkus.datasource.devservices.enabled=false
%dev.quarkus.datasource.username=${HENSU_DB_USER}
%dev.quarkus.datasource.password=${HENSU_DB_PASSWORD}
%dev.quarkus.datasource.jdbc.url=jdbc:postgresql://localhost:5432/${HENSU_DB_NAME:hensu}
%prod.quarkus.datasource.username=${HENSU_DB_USER}
%prod.quarkus.datasource.password=${HENSU_DB_PASSWORD}
%prod.quarkus.datasource.jdbc.url=${HENSU_DB_URL}
# Flyway — migrates runtime schema on startup
quarkus.flyway.migrate-at-start=true
quarkus.flyway.schemas=runtime
# In-memory profile: for integration tests only (no PostgreSQL, no claim jobs, auth disabled)
%inmem.quarkus.datasource.active=false
%inmem.quarkus.datasource.devservices.enabled=false
%inmem.quarkus.flyway.migrate-at-start=false
%inmem.quarkus.scheduler.enabled=false
# Credentials — loaded by HensuEnvironmentProducer from hensu.credentials.* prefix
# hensu.credentials.ANTHROPIC_API_KEY=sk-ant-...
# hensu.credentials.GOOGLE_API_KEY=AIza...
# Default tenant (used when JWT tenant_id claim is absent)
# hensu.tenant.default=default
# Verbose execution logging (enables LoggingExecutionListener, including its tool audit lines)
hensu.verbose.enabled=false
# Multi-node execution claims
hensu.claim.ttl=30s
hensu.claim.renew-interval=10s
hensu.claim.pickup-interval=5s
hensu.claim.max-runs=200
```

## Module Structure

```
hensu-server/
├── src/main/java/io/hensu/server/
│   ├── action/                            # Server-specific action execution
│   │   └── ServerActionExecutor.java      # Send-action dispatcher (rejects local execution)
│   ├── api/                               # REST and SSE endpoints
│   │   ├── WorkflowResource.java          # Workflow definition management
│   │   ├── ExecutionResource.java         # Execution runtime operations
│   │   ├── ExecutionEventResource.java    # SSE endpoint for execution events
│   │   ├── McpRelayResource.java          # MCP relay protocol: catalog, poll, ack, complete
│   │   ├── ExecutionStartRequest.java     # Request DTO for POST /executions
│   │   ├── ResumeRequest.java             # Request DTO for POST /executions/{id}/resume
│   │   ├── ResumeResponse.java            # Response DTO for POST /executions/{id}/resume
│   │   ├── PushWorkflowResponse.java      # Response DTO for POST /workflows
│   │   └── WorkflowSummary.java           # Response DTO for GET /workflows list entries
│   ├── validation/                        # Input validation (Bean Validation)
│   │   ├── InputValidator                  # Shared validation predicates (safe-ID, idempotency key, dangerous chars, size)
│   │   ├── ValidId.java                    # Custom identifier constraint
│   │   ├── ValidIdValidator.java           # Regex-based validator
│   │   ├── ValidIdempotencyKey.java        # Constraint for the optional Idempotency-Key header
│   │   ├── ValidIdempotencyKeyValidator.java  # Null passes; otherwise [A-Za-z0-9._:-]{1,255}
│   │   ├── ValidMessage                    # Custom constraint for raw message body strings
│   │   ├── ValidMessageValidator     # Size-limit + control-character validator
│   │   ├── ValidWorkflow.java              # Custom constraint for Workflow bodies
│   │   ├── ValidWorkflowValidator.java     # Deep-validates workflow object graph
│   │   ├── IllegalArgumentExceptionMapper.java      # Maps IllegalArgumentException → 400
│   │   └── ConstraintViolationExceptionMapper.java  # Global 400 error mapper
│   ├── config/                            # CDI configuration
│   │   ├── HensuEnvironmentProducer.java          # HensuFactory → HensuEnvironment
│   │   ├── PersistenceProducer.java               # Execution store, tool intents, catalogs, NOTIFY listener
│   │   ├── CoreModelNativeConfig.java                 # @RegisterForReflection — Hensu domain model (mixin/builder, treeToValue, records)
│   │   ├── LangChain4jNativeConfig.java           # @RegisterForReflection — JDK HTTP transport (ServiceLoader)
│   │   ├── LangChain4jAnthropicNativeConfig.java  # @RegisterForReflection — Anthropic API request/response DTOs
│   │   ├── LangChain4jGeminiNativeConfig.java     # @RegisterForReflection — Google AI Gemini API request/response DTOs
│   │   ├── ExecutionEventNativeConfig.java        # @RegisterForReflection — SSE event sealed subtypes
│   │   └── ServerConfiguration.java               # CDI delegation + server beans
│   ├── execution/                         # Claims, runs, and server-side execution listeners
│   │   ├── Claim.java                     # One claim on an execution: tenant, id, epoch
│   │   ├── ExecutionStore.java            # Claim transitions and every fenced write a run makes
│   │   ├── RunRegistry.java               # Runs live on this node: renewal, preemption, drain
│   │   ├── RunHandle.java                 # A live run: its claim and its preemption flag
│   │   ├── RunContext.java                # ScopedValue carrying the run for tool calls
│   │   ├── ClaimJournal.java              # ExecutionJournal backed by the store, under the run's claim
│   │   ├── CanonicalDigest.java           # SHA-256 of canonical JSON: replay divergence, start keys
│   │   ├── CheckpointingListener.java     # Persists checkpoints under the claim; a refused write stops the run
│   │   ├── LoggingExecutionListener.java  # Structured log output for node lifecycle, tool audit, transition warnings
│   │   ├── ToolStreamingExecutionListener.java # Republishes tool audit events onto the execution's SSE stream
│   │   └── ToolAuditListener.java         # One durable row per settled tool call; pairs request to outcome by call id
│   ├── dev/                               # Dev-only handlers (offered in the dev profile only)
│   │   └── SleepHandler.java              # Simulates long-running node for crash-recovery tests
│   ├── health/
│   │   └── DrainingReadinessCheck.java    # Not ready while draining or without the database
│   ├── mcp/                               # Server side of the relay protocol
│   │   ├── McpToolProvider.java           # Records a call as an intent and awaits its outcome
│   │   ├── ToolIntents.java               # Intent state machine: submit, offer, ack, complete, expire
│   │   ├── McpCatalogs.java               # Published relay catalogs, cached by content
│   │   ├── RelayDispatch.java             # Answers a relay's long poll: offers and cancellations
│   │   └── ClusterSignals.java            # Wake-ups for waiting polls and calls
│   ├── security/                          # JWT + tenant resolution + error mapping
│   │   ├── GlobalExceptionMapper.java     # Global @Provider — normalizes errors to JSON
│   │   └── RequestTenantResolver.java     # Extracts tenant_id claim from JWT
│   ├── persistence/                       # PostgreSQL persistence (plain JDBC)
│   │   ├── JdbcWorkflowRepository.java        # Workflow definitions (JSONB)
│   │   ├── JdbcExecutionStore.java            # Claims, checkpoints, journal (epoch-fenced SQL), state queries
│   │   ├── JdbcToolIntents.java               # runtime.tool_intents
│   │   ├── JdbcMcpCatalogs.java               # runtime.mcp_catalogs
│   │   ├── PgNotificationListener.java        # LISTEN on the wake-up channels
│   │   ├── PgEventBus.java                    # Execution events between nodes (hensu_events)
│   │   ├── SnapshotRows.java                  # Snapshot ↔ JSONB columns
│   │   ├── InMemory*.java                     # Single-process store, intents, catalogs, audit
│   │   ├── WorkflowPushLock.java              # Cluster-wide push mutex (pg_advisory_xact_lock + JVM fallback)
│   │   ├── JdbcToolAuditRepository.java       # Tool audit rows (runtime.tool_audit)
│   │   ├── ToolAuditEntry.java                # One settled tool call: status, argv, arguments, output
│   │   ├── JdbcSupport.java                   # JDBC helper (queryList, update)
│   │   └── PersistenceException.java          # Unchecked wrapper for SQLException
│   ├── workflow/              # Business logic
│   │   ├── WorkflowService.java                 # Facade over registry + execution + query services
│   │   ├── WorkflowRegistryService.java         # Push pipeline: WorkflowPushLock + SubWorkflowGraphValidator
│   │   ├── WorkflowExecutionService.java        # Start/resume orchestration
│   │   ├── ExecutionQueryService.java           # Read-side: status, output, paused list
│   │   ├── ExecutionStateService.java           # Claims a paused execution, then validates the resume
│   │   ├── ExecutionRunner.java                 # Runs one execution under its claim
│   │   ├── ExecutionResultHandler.java          # Shared ExecutionResult → settlement + SSE dispatch
│   │   ├── WorkflowContextUtil.java             # Filters internal (_-prefixed) keys from context
│   │   ├── ClaimRenewalJob.java                 # Renews this node's claims (@Scheduled)
│   │   ├── ExecutionPickupJob.java              # Resumes released and expired executions (@Scheduled)
│   │   ├── IntentDeadlineJob.java               # Offer, call and dispatch deadlines (@Scheduled)
│   │   ├── ExecutionStartResult.java            # DTO
│   │   ├── ExecutionOutput.java                 # DTO
│   │   ├── ExecutionStatus.java                 # DTO for execution status (with correlationId)
│   │   ├── ExecutionSummary.java                # DTO for paused-list (with correlationId)
│   │   ├── ExecutionNotFoundException.java
│   │   ├── ExecutionNotPausedException.java     # Resume of an execution that is not paused (409)
│   │   ├── IdempotencyKeyReusedException.java   # Start key reused with a different request (422)
│   │   ├── WorkflowNotFoundException.java
│   │   └── WorkflowExecutionException.java
│   ├── review/                # Server-side review handling
│   │   └── InteractiveReviewHandler.java  # @ApplicationScoped default ReviewHandler for workflow reviews
│   ├── streaming/             # SSE event streaming
│   │   ├── ClusterEventBus.java                 # Carries events to subscribers on other nodes
│   │   ├── ExecutionEvent.java
│   │   └── ExecutionEventBroadcaster.java
│   └── tenant/                # Multi-tenancy
│       └── TenantContext.java                   # ScopedValue-based tenant context
└── src/test/java/
    └── io/hensu/server/
        ├── action/
        ├── api/
        ├── integration/       # Full-stack tests via IntegrationTestBase (inmem profile)
        ├── mcp/
        ├── persistence/       # JDBC repo tests via Testcontainers PostgreSQL
        ├── streaming/
        ├── validation/
        └── workflow/
└── src/multiNodeFaultTest/java/           # Fault-injection test: two nodes, relays, faults (not part of check)
└── src/brokenRelay/java/                  # BrokenRelay: executes before acknowledging; the fault test's negative control
```

## Testing

```bash
# Run all tests
./gradlew :hensu-server:test

# Run specific test class
./gradlew :hensu-server:test --tests "*.WorkflowExecutionServiceTest"

# Run integration tests (inmem profile, no Docker required)
./gradlew :hensu-server:test --tests "*.integration.*"

# Run JDBC repo tests (requires Docker for Testcontainers PostgreSQL)
./gradlew :hensu-server:test --tests "*.persistence.*"

# Run the multi-node fault-injection test (requires Docker; not part of check)
./gradlew :hensu-server:multiNodeFaultTest
```

## Native Image

`hensu-server` ships as a GraalVM native image built by Quarkus. Because `hensu-core` carries no
serialization metadata, every reflective access Jackson needs is registered explicitly in the
`config/*NativeConfig` classes — never in the core or DSL modules.

```bash
# Native build (requires GraalVM JDK 25+ with native-image; takes several minutes)
./gradlew hensu-server:build -Dquarkus.native.enabled=true -Dquarkus.package.type=native

# Run the binary (inmem profile needs no PostgreSQL)
QUARKUS_PROFILE=inmem ./hensu-server/build/hensu-server-*-runner
```

For day-to-day work use JVM mode (`./gradlew :hensu-server:quarkusDev`) and reserve native builds
for release verification. See the [Server Developer Guide — GraalVM Native Image](../docs/developer-guide-server.md#graalvm-native-image)
for the reflection-registration patterns, the `CoreModelNativeConfig` decision ladder, and resource
bundling rules.

## Dependencies

- **hensu-core**: Core workflow engine
- **hensu-serialization**: Jackson-based JSON serialization (provides `ObjectMapper` via
  `WorkflowSerializer.createMapper()`)
- **hensu-langchain4j-adapter**: LLM provider integration
- **Quarkus REST**: JAX-RS implementation
- **Quarkus Arc**: CDI container
- **Quarkus Scheduler**: Background tasks
- **Quarkus JDBC PostgreSQL**: PostgreSQL connection pooling (Agroal)
- **Quarkus Flyway**: Schema migration management

## See Also

- [hensu-core README](../hensu-core/README.md) - Core engine documentation
- [Unified Architecture](../docs/unified-architecture.md) - Architecture decisions and vision
- [DSL Reference](../docs/dsl-reference.md) - Workflow DSL syntax
- [Developer Guide](../docs/developer-guide-server.md) - Server development patterns
- [Spring Reference Client](../integrations/spring-reference-client/README.md) - Example Spring Boot integration
