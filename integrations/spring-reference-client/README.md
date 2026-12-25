# Hensu Spring Reference Client

A standalone Spring Boot application demonstrating end-to-end integration with `hensu-server`:
tool execution through the relay protocol, SSE event streaming, and a human-in-the-loop review gate.

## Scenario

A credit risk analyst agent evaluates a fictional credit limit increase request for customer `C-42`.
The agent uses two MCP tools hosted in this client to gather data, then pauses for mandatory human approval before completing.

```mermaid
flowchart LR
    subgraph server["hensu-server"]
        direction TB
        engine(["Workflow Engine"])
    end

    subgraph client["This Client (Tool Relay)"]
        direction TB
        tools(["fetch_customer_data\ncalculate_risk_score"])
    end

    reviewer(["Human Reviewer\nPOST /demo/review/{id}"])

    tools -->|"poll · ack · complete (any node)"| engine
    engine -.->|"execution.paused"| reviewer

    style server fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style client fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style engine fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style tools fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style reviewer fill:#2c2c2e, stroke:#0A84FF, color:#ebebf5, stroke-width:1px

    linkStyle default stroke:#0A84FF, stroke-width:1px
```

## Prerequisites

- Java 25+
- `hensu-server`
- `hensu` CLI on your `PATH`

## Setup

### 1 — Start hensu-server in inmem profile

The workflow uses Gemini models — export your API key before starting the server:

```bash
export GOOGLE_API_KEY=<your-key>
./gradlew hensu-server:quarkusDev -Dquarkus.profile=inmem
```

The `inmem` profile disables JWT authentication and uses in-memory repositories. No database or token needed.

### 2 — Push the workflow

From the repo root:

```bash
hensu build risk-assessment -d integrations/spring-reference-client/working-dir

hensu push risk-assessment -d integrations/spring-reference-client/working-dir --server http://localhost:8080
```

### 3 — Start the reference client

```bash
cd integrations/spring-reference-client
./gradlew bootRun
```

The client starts on port `8081` and immediately:
1. Starts the tool relay: publishes its catalog to `/mcp/v1/catalog` and long-polls `/mcp/v1/poll` on whichever node the load balancer picks
2. Submits an execution for `risk-assessment` with `customerId=C-42`
3. Streams SSE events to the console

## Human review

When the agent finishes its analysis the workflow pauses and the console prints the exact curl commands:

**Approve:**
```bash
curl -X POST http://localhost:8081/demo/review/{executionId} \
     -H 'Content-Type: application/json' \
     -d '{"correlationId":"{correlationId}","approved":true,"modifications":{}}'
```

**Reject:**
```bash
curl -X POST http://localhost:8081/demo/review/{executionId} \
     -H 'Content-Type: application/json' \
     -d '{"correlationId":"{correlationId}","approved":false,"modifications":{}}'
```

Replace `{executionId}` and `{correlationId}` with the values printed in the console output. The
correlation id comes from the `execution.paused` event, and a submission without it is refused
with `400`.

## JWT (non-inmem profiles)

Set the `HENSU_TOKEN` environment variable before starting the client:

```bash
export HENSU_TOKEN=eyJ...
./gradlew bootRun
```

The token is read from `${HENSU_TOKEN}` in `application.yml`. If the variable is unset the
token defaults to empty, which is correct for the `inmem` profile (auth disabled).

The client makes REST calls and runs the tool relay with this one token, and the server admits
`/api/*` only for the `hensu-api` role and `/mcp/*` only for `hensu-relay`, both taken from the
token's `groups` claim. The token must therefore carry both groups.

## Project structure

```
workflow/
  risk-assessment.workflow.kts          DSL workflow — push via hensu CLI
src/main/java/io/hensu/integrations/springclient/
  config/
    HensuProperties.java      @ConfigurationProperties(prefix="hensu")
    HensuClientConfig.java    WebClient + RestClient beans
  client/
    HensuClient.java          Blocking REST client (start / resume / result)
    HensuEventStream.java     Reactive SSE subscriber
  mcp/
    ToolHandler.java          Tool contract (name / description / schema / execute)
    ToolDispatcher.java       Routes pulled tool calls and describes the catalog
    HensuMcpTransport.java    tool relay: poll, ack before execute, complete
  tools/
    FetchCustomerDataTool.java    Mock customer financial profile
    CalculateRiskScoreTool.java   Mock composite risk score (MEDIUM / REVIEW)
  review/
    ReviewController.java     POST /demo/review/{id} — forwards to hensu-server resume
  demo/
    DemoRunner.java           CommandLineRunner — wires the full scenario on startup
```
