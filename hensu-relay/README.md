# Hensu Relay

The tenant-hosted MCP relay: it publishes a tenant's MCP servers to a Hensu server and runs the
tool calls the server's workflows make to them.

## Overview

A Hensu server executes nothing on its own hosts. When an agent calls a tool, the server records
the call as a durable intent and waits; the tenant's relay pulls the intent from any server node,
runs it against an MCP server the tenant owns, and reports the outcome. The relay makes every
request – the server never opens a connection to it – so the tenant's network needs no inbound
rule. The only port the relay listens on serves health probes and metrics.

What the relay runs is declared in `relay.yaml`, which is the CLI's `mcp.yaml` grammar read in the
relay's dialect: stdio servers the relay launches, and Streamable HTTP endpoints it dials. The
relay builds one catalog from their tool lists, publishes it as a version, and long-polls for
offers made under that version. An offer is acknowledged before it is executed and executed only
after the server accepts the acknowledgement, so each call runs at most once however many
replicas poll.

Who the relay is comes from its token alone: the `tenant_id` claim is the tenant, the
`hensu_relay` claim the relay's name. A tenant may run several relays, each publishing its own
tools, and several replicas of each, which share the name.

```mermaid
flowchart LR
    subgraph hensu["Hensu server"]
        direction TB
        lb(["load balancer"])
        n1(["node"])
        n2(["node"])
    end

    subgraph tenant["Tenant network"]
        direction TB
        relay(["hensu-relay"])
        stdio(["stdio servers"])
        sidecar(["sidecar servers"])
    end

    remote(["remote endpoints"])

    relay -->|"publish · poll · ack · complete"| lb
    lb --> n1
    lb --> n2
    relay --> stdio
    relay --> sidecar
    relay --> remote

    style hensu  fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px
    style tenant fill:#2c2c2e, stroke:#3a3a3c, color:#ebebf5, stroke-width:1px

    style lb      fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style n1      fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style n2      fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style relay   fill:#2c2c2e, stroke:#0A84FF, color:#ebebf5, stroke-width:1px
    style stdio   fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style sidecar fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style remote  fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px

    linkStyle default stroke:#0A84FF, stroke-width:1px
```

Every arrow points from the side that opens the connection.

## Running It

### Container image

```bash
./gradlew :hensu-relay:quarkusBuild -Dquarkus.container-image.build=true
```

This builds `hensu/hensu-relay:<version>` from `src/main/docker/Dockerfile.jvm`: a distroless JRE
and the relay, running as uid 65532, with probes and metrics on port 8091. The image sets
`HENSU_RELAY_CONFIG=/etc/hensu-relay/relay.yaml` and `HENSU_RELAY_WORKDIR=/home/nonroot`; mount
`relay.yaml` there and the token beside it (see [Token](#token)).

The image carries no language runtime. A stdio server launched through `npx` or `uvx` needs an
image built on top of this one that adds Node or Python, or – better, for any server that touches
untrusted input – a container of its own reached over Streamable HTTP (see [Security](#security)).

### Docker Compose

`compose/docker-compose.yml` runs the relay with the reference `everything` server as a sidecar:

```bash
./gradlew :hensu-relay:quarkusBuild -Dquarkus.container-image.build=true
mkdir -p hensu-relay/compose/secrets
# write the relay token to hensu-relay/compose/secrets/token, readable by uid 65532
chmod 0644 hensu-relay/compose/secrets/token
HENSU_SERVER_URL=https://hensu.example.com \
  docker compose -f hensu-relay/compose/docker-compose.yml up
```

The sidecar shares the relay's network namespace, as a container in the relay's Kubernetes pod
would, so the relay reaches it on `localhost` and nothing else reaches it at all. The namespace
belongs to a `pause` container rather than to the relay, so a relay restart does not strand the
sidecar in an old namespace. The token directory is mounted rather than the file, so replacing the
file reaches the relay without a restart. The compose file explains each choice in its comments.

### Plain JVM

```bash
./gradlew :hensu-relay:quarkusBuild
HENSU_RELAY_SERVER_URL=https://hensu.example.com \
HENSU_RELAY_TOKEN_FILE=/run/secrets/hensu-relay/token \
HENSU_RELAY_CONFIG=./relay.yaml \
  java --enable-preview -jar hensu-relay/build/quarkus-app/quarkus-run.jar
```

### Development

```bash
HENSU_RELAY_TOKEN=$(bash dev/gen-jwt.sh --relay dev) \
HENSU_RELAY_CONFIG=/path/to/relay.yaml \
  ./gradlew :hensu-relay:quarkusDev
```

The `dev` profile points the relay at `http://localhost:8080`, where `./gradlew
hensu-server:quarkusDev` serves. A server in the `dev` profile requires a JWT, so the relay needs a
token minted with `--relay <name>`; `dev/gen-jwt.sh` issues it for one hour. A server in the
`inmem` profile turns authentication off and accepts a relay without a token.

## Configuration

Every setting is a `hensu.relay.*` property and the matching environment variable. The relay's name
is not a setting: it is the token's `hensu_relay` claim, so no setting can disagree with the
identity the server enforces.

| Property                      | Environment variable          | Default      | Meaning                                                                       |
|-------------------------------|-------------------------------|--------------|-------------------------------------------------------------------------------|
| `hensu.relay.server-url`      | `HENSU_RELAY_SERVER_URL`      | – (required) | The Hensu server's base URL, behind the load balancer of its nodes            |
| `hensu.relay.config`          | `HENSU_RELAY_CONFIG`          | `relay.yaml` | The file declaring the MCP servers; a missing file stops the relay at startup |
| `hensu.relay.workdir`         | `HENSU_RELAY_WORKDIR`         | `.`          | Where stdio servers start, and what `{workdir}` expands to                    |
| `hensu.relay.secrets-dir`     | `HENSU_RELAY_SECRETS_DIR`     | none         | One file per `auth: {bearer: NAME}` secret                                    |
| `hensu.relay.token-file`      | `HENSU_RELAY_TOKEN_FILE`      | none         | The relay token, read again whenever the file changes                         |
| `hensu.relay.token`           | `HENSU_RELAY_TOKEN`           | none         | The relay token itself, for development; set this or `token-file`, not both   |
| `hensu.relay.pollers`         | `HENSU_RELAY_POLLERS`         | `2`          | Long polls running at once                                                    |
| `hensu.relay.poll-wait`       | `HENSU_RELAY_POLL_WAIT`       | `20s`        | How long one poll may wait for work; the server caps it at 25 s               |
| `hensu.relay.request-timeout` | `HENSU_RELAY_REQUEST_TIMEOUT` | `10s`        | How long any other request may take before it is abandoned and retried        |
| `hensu.relay.max-calls`       | `HENSU_RELAY_MAX_CALLS`       | `64`         | Calls running at once; polls ask for no more offers than there is room for    |
| `hensu.relay.catalog-refresh` | `HENSU_RELAY_CATALOG_REFRESH` | `5m`         | How often the catalog is rebuilt when no server announced a change            |
| `hensu.relay.token-warning`   | `HENSU_RELAY_TOKEN_WARNING`   | `7d`         | How long before the token expires a warning is logged                         |
| `hensu.relay.drain-timeout`   | `HENSU_RELAY_DRAIN_TIMEOUT`   | `60s`        | How long acknowledged calls may take to finish once the relay is told to stop |
| `hensu.relay.allow-plaintext` | `HENSU_RELAY_ALLOW_PLAINTEXT` | `false`      | Whether the server URL may be plaintext `http:` to a host other than loopback |

### `relay.yaml`

```yaml
servers:
  files:                                    # a stdio server the relay launches
    command: ["/usr/local/bin/mcp-server-filesystem", "{workdir}"]
    prefix: "fs_"
    tools:
      allow: [read_file, list_directory]
    env:
      LOG_LEVEL: warn
  crm:                                      # a sidecar in the relay's pod
    url: "http://localhost:3001/mcp"
    prefix: "crm_"
    tools:
      deny: [delete_everything]
  acme:                                     # a remote endpoint
    url: "https://mcp.acme.example/mcp"
    auth: {bearer: ACME_MCP_TOKEN}          # a secret's name, never the token
    prefix: "acme_"
```

The grammar is documented in the
[`hensu-mcp` README](../hensu-mcp/README.md#mcpconfig--the-mcpyaml-grammar-in-two-dialects) and in
`McpConfig`. Read for a relay, it differs from the CLI's `mcp.yaml` in one way: `sandbox:`,
`unattended:` and `approval:` describe a run a person attends on their own machine, and are refused.
Everything else means the same in both runtimes:

- **`tools:` is the bound on what the server can ask for.** The relay publishes only the tools a
  server's `allow:` and `deny:` lists admit, and is offered only calls to tools it published.
- **`prefix:` keeps two servers' names apart.** When two servers still publish the same name, the
  server declared first keeps it and the relay logs the refusal.
- **`auth: {bearer: NAME}` names a secret.** `NAME` is looked up in the relay's environment, then as
  a file of that name in `secrets-dir`, which is how Kubernetes mounts a secret. A file is read
  again when it changes and after the MCP server answers `401`.
- **A plaintext `url:` must be on loopback.** `http:` is accepted for a sidecar on `localhost`;
  anything else needs `https:`.

An MCP server that is down leaves the catalog until it is back. The relay retries a server that
cannot be started or reached after 1 s, doubling to 60 s, and restarts a stdio server that exits on
the same schedule.

## Token

The relay presents a JWT issued by whoever runs the Hensu server, signed with the same key as its
API tokens:

| Claim         | Value                                                                                    |
|---------------|------------------------------------------------------------------------------------------|
| `groups`      | `hensu-relay` – the role `/mcp/*` requires; such a token cannot start or read executions |
| `tenant_id`   | The tenant whose calls the relay runs                                                    |
| `hensu_relay` | The relay's name, `[a-z0-9][a-z0-9-]{0,62}`; without it the relay is `default`           |
| `exp`         | When the token expires                                                                   |

Supply it as a file through `token-file`, never in the relay's environment. The file is read again
whenever its modification time changes, and again after the server refuses the token, so a rotated
token applies to the next request without a restart. Mount the directory that holds the file rather
than the file itself, so that an atomic replacement – a Kubernetes secret update, `mv` – is seen.
The relay runs as uid 65532 and must be able to read the file.

The relay decodes the claims only to learn its name and the expiry; the server verifies the
signature. It logs a warning `token-warning` before the token expires, exports the time left as
`hensu_relay_token_expiry_seconds`, and reports not ready once the token has expired. A relay with
no token sends no `Authorization` header and is the `default` relay, which only a server in the
`inmem` profile accepts.

## Security

- **Outbound only.** The relay connects to the Hensu server and to its MCP servers; nothing connects
  to it except probes and scrapers. Keep port 8091 off public networks – the compose file binds it
  to `127.0.0.1`.
- **Encrypted to the server.** The server URL must be `https:`, or `http:` on loopback. The token and
  every call's arguments and result would otherwise cross the network in the clear, so a plaintext
  URL elsewhere is refused at startup unless `allow-plaintext` is set, which belongs only on a
  network that is trusted or encrypts on its own.
- **A stdio server shares the relay's container.** It is launched without further containment: the
  container is the boundary. Its environment is hermetic – `PATH`, `LANG`, `LC_ALL`, `TZ`, `TMPDIR`
  and its own `env:` entries, never the token or a secret – but it runs as the relay's user on the
  relay's filesystem, where the token file and the secrets directory are mounted. Run any server
  that handles untrusted input as its own container instead, reached over Streamable HTTP, so it
  never shares the relay's token or secrets.
- **A remote server cannot redirect a call elsewhere.** Every request carries that server's
  credential, so a redirect is followed only when it repeats the request (`307`, `308`) and stays on
  the server's own scheme, host and port. Another host declared in `relay.yaml` is not permission to
  receive this server's credential.
- **The tenant keeps its own record.** Every call the relay executes writes one JSON line to standard
  output – `event` (`hensu-relay-call`), `key`, `tool`, `server`, `status`, `durationMs`,
  `delivered` (`yes`, `no` or `unknown`: whether the server recorded the outcome) and `instance` –
  and never the call's arguments or result.

## Operations

### Health and metrics

| Endpoint          | Answers                                                                                                                                                |
|-------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------|
| `/q/health/ready` | Ready once the catalog is published, a poll has succeeded recently, the token is usable and the server accepts the relay's version; not while draining |
| `/q/health/live`  | Dead when one of the relay's loops – the catalog publisher, a poller, an MCP server's supervisor – stopped without being told to                       |
| `/q/metrics`      | Prometheus metrics, below                                                                                                                              |

A declared MCP server that is down does not make the relay unready: the relay serves the other
servers, and a replacement process could reach the missing one no better. The readiness response
lists it, and `hensu_relay_server_connected` drops to 0.

| Metric                              | Type    | Tags               |
|-------------------------------------|---------|--------------------|
| `hensu_relay_calls_seconds`         | timer   | `server`, `status` |
| `hensu_relay_polls_seconds`         | timer   | `result`           |
| `hensu_relay_catalog_tools`         | gauge   | –                  |
| `hensu_relay_catalog_info`          | gauge   | `version`          |
| `hensu_relay_token_expiry_seconds`  | gauge   | –                  |
| `hensu_relay_server_connected`      | gauge   | `server`           |
| `hensu_relay_server_failures_total` | counter | `server`           |

Alert on the rate of `hensu_relay_polls_seconds{result="success"}`. A relay that stops polling
loses its tools after the server's liveness window (`hensu.mcp.relay-liveness`, 2 min), and calls to
them settle `UNAVAILABLE`.

### Replicas and limits

Run at least two replicas of each relay. Replicas share a name, poll any node through the load
balancer, and compute the same catalog version from the same servers. Two relays of one tenant
must publish different tool names: the server refuses a catalog that lists a name another relay of
the tenant holds.

The server caps a catalog at 512 tools and 1 MiB and keeps at most four live versions per relay. Each
node allows each relay 16 waiting polls and 200 requests a second (burst 400) and answers `429` with
`Retry-After` beyond that, which the relay honours.

### Stopping and upgrading

`SIGTERM` drains the relay: it takes no new offer, lets every call it acknowledged run and
complete, then closes its MCP servers. A call still running after `drain-timeout` is cancelled and
reported as outcome unknown, which its run records as `TIMEOUT`. Whatever stops the relay must wait
longer than `drain-timeout` before it kills the process – `stop_grace_period: 75s` in the compose
file, `terminationGracePeriodSeconds` in Kubernetes – or the drain is cut short.

A replica killed outright loses the calls it held: they settle `TIMEOUT` at the server's call
deadline (`hensu.mcp.call-deadline`, 60 s). An offer it had not acknowledged lapses back to the
queue and goes to another replica.

Every request carries the relay's release as `Hensu-Relay-Version`. A server serves relays of its
own minor release and the one before, and newer minors of its major, comparing `major.minor` only.
Any other version is answered `426`: the relay reports not ready and tries again once a minute, so
correcting either side recovers it without a restart. During an upgrade, keep the relay no more
than one minor release behind the server.

### Outcomes

The workflow sees each call as one of four outcomes, recorded by the server:

| Outcome       | Meaning                                                                                            |
|---------------|----------------------------------------------------------------------------------------------------|
| `SUCCESS`     | The tool ran and returned a result                                                                 |
| `FAILURE`     | The tool ran and reported an error or asked for input, or the relay answered with a JSON-RPC error |
| `TIMEOUT`     | Acknowledged but not completed within the call deadline – it may have run                          |
| `UNAVAILABLE` | No relay acknowledged it in time, or no relay publishes the tool – it did not run                  |

The relay never retries a `tools/call`: a request that may have reached the MCP server may have
run. A tool that wants to be safe against `TIMEOUT` can de-duplicate on the call key the relay
sends as `_meta["io.hensu/callKey"]`, which is unique within the tenant and stable across recovery.

## Module Structure

```
hensu-relay/src/main/java/io/hensu/relay/
├── Relay.java                  # The engine: pollers, drain, readiness, liveness
├── CatalogPublisher.java       # Builds the catalog and keeps the server holding the version built
├── TaskRunner.java             # One offer: ack, execute once within the budget, complete
├── ServerFleet.java            # One supervised connection per declared MCP server
├── ServerConnector.java        # Opens a connection: hermetic stdio launch, bearer-authenticated HTTP
├── RelayCatalog.java           # Servers' tool lists to one versioned catalog
├── RelayClient.java            # The pull protocol, one HTTP request per method
├── RelayAnswer.java            # A server answer, mapped for the protocol's decisions
├── RelayRoute.java             # Which connected server serves a published tool
├── Task.java                   # One offer as a poll returned it
├── RelaySettings.java          # How the process talks to its server, validated
├── RelayToken.java             # The bearer token: file reload, claims, expiry
├── SecretResolver.java         # auth: {bearer: NAME} from the environment or the secrets directory
├── AuditLine.java              # One JSON line per executed call
├── Backoff.java                # 1 s doubling to 60 s
├── Readiness.java              # Whether the relay serves calls, and why not
├── RelayObserver.java          # What the engine reports, for metrics
└── runtime/                    # The Quarkus layer; the engine above knows nothing of it
    ├── RelayConfig.java        # hensu.relay.* settings
    ├── RelayRuntime.java       # Builds the engine at startup, drains it at shutdown
    ├── RelayReadinessCheck.java
    ├── RelayLivenessCheck.java
    └── MicrometerRelayObserver.java # Prometheus metrics
```

The engine in `io.hensu.relay` depends on `hensu-mcp` and the JDK alone, so it is tested without
Quarkus; `runtime/` only wires and observes it.

## Testing

```bash
./gradlew :hensu-relay:test                # engine against scripted servers, and the Quarkus runtime
./gradlew :hensu-relay:relayEndToEndTest   # a real server, the relay, and `everything` over HTTP and stdio
```

The end-to-end test runs a server built from this repository in the `inmem` profile and a workflow
whose agent calls one tool of the `everything` server over Streamable HTTP and one over stdio; the
workflow must complete. It needs Docker and the network, so it is not part of `check`.

Any relay image – this one, or a relay a tenant writes against the protocol – is held to the
protocol's invariants by the server's fault-injection test, which kills and stops its replicas while
two server nodes fail around it:

```bash
./gradlew :hensu-server:multiNodeFaultTest \
  -PmultiNodeFaultTest.relayImage=hensu/hensu-relay:0.1.0-SNAPSHOT \
  -PmultiNodeFaultTest.expect=clean
```

A relay qualifies when its runs are clean. See
[Relay images](../docs/multi-node-execution-protocol.md#relay-images).

## Dependencies

- `hensu-mcp` – the MCP client for both transports, the `mcp.yaml` grammar, and the relay
  protocol's constants
- Quarkus: `quarkus-arc`, `quarkus-smallrye-health`, `quarkus-micrometer-registry-prometheus`, and
  `quarkus-container-image-docker` at build time
- Test: JUnit 5, AssertJ, the `hensu-mcp` test fixtures; the end-to-end test adds Testcontainers

## See Also

- [Relay contract](../docs/multi-node-execution-protocol.md#relay-contract-mcpv1) – the `/mcp/v1`
  requests, catalogs and ownership, cancellation, versions and limits
- [Relay protocol](../docs/developer-guide-server.md#relay-protocol) – the server side: intents,
  deadlines, outcomes
- [Unified architecture](../docs/unified-architecture.md) – Decision 3, why the server opens no
  connection to a tenant
- [Spring reference client](../integrations/spring-reference-client/README.md) – a complete relay
  written in Spring
