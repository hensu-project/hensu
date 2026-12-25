# Hensu Kotlin DSL Reference

This document provides a complete reference for the Hensu Kotlin DSL used to define AI agent workflows.

## Table of Contents

- [Runtime Targets](#runtime-targets)
- [Workflow Structure](#workflow-structure)
- [Agents](#agents)
- [Graph](#graph)
- [Nodes](#nodes)
  - [Standard Node](#standard-node)
  - [Parallel Node](#parallel-node)
  - [Fork Node](#fork-node)
  - [Join Node](#join-node)
  - [Generic Node](#generic-node)
  - [Action Node](#action-node)
  - [Sub-Workflow Node](#sub-workflow-node)
  - [End Node](#end-node)
- [Transitions](#transitions)
  - [Condition-Based Transitions (`onCondition`)](#condition-based-transitions-oncondition)
  - [Else Arm (`otherwise`)](#else-arm-otherwise)
  - [Combining Transition Blocks](#combining-transition-blocks)
  - [Bounded Revise (`revise`)](#bounded-revise-revise)
  - [Feedback Preservation (`with feedback`)](#feedback-preservation-with-feedback)
- [State Variables (`writes`)](#state-variables-writes)
- [State Schema](#state-schema)
- [Engine Variables](#engine-variables)
- [Rubrics](#rubrics)
- [Human Review](#human-review)
  - [Review Decisions and Routing](#review-decisions-and-routing)
  - [Recovery Semantics](#recovery-semantics)
- [Available Models](#available-models)
- [External Prompt Files](#external-prompt-files)
- [Running Workflows](#running-workflows)
- [Complete Example](#complete-example)

## Runtime Targets

The DSL compiles to one JSON artifact, but that artifact can run in either of Hensu's two runtimes,
and a handful of constructs resolve differently in each. The CLI executes the workflow on the
operator's own machine; the server executes it for a tenant and has no local shell at all. Decide
which one you are targeting before you reach for the constructs below.

| DSL construct   | CLI runtime                                                                                                     | Server runtime                                                                                                          |
|:----------------|:----------------------------------------------------------------------------------------------------------------|:------------------------------------------------------------------------------------------------------------------------|
| `execute("id")` | Resolved through `commands.yaml` and run under the OS sandbox; an unknown id fails the action                   | **Not supported.** The action fails at runtime with "Server mode does not support local command execution"              |
| `send("id", …)` | Dispatched to an `ActionHandler` registered in this process; an unknown id fails the action                     | Dispatched to a registered `ActionHandler`; an unknown id fails the action                                              |
| `tools = [...]` | Catalog commands, `mcp.yaml` stdio servers, and built-in file tools — every call passes the approval gate       | Tools offered by the tenant's own MCP servers, pulled by the tenant's relay; ungated, because containment is theirs     |
| `review(…)`     | Blocks the execution and is answered over the daemon socket or stdin; `AWAITING_REVIEW` is not a terminal state | Checkpoints, gives up its claim, reports `paused`, and resumes only when something calls `POST /executions/{id}/resume` |

Everything else — nodes, transitions, rubrics, state schema, consensus, sub-workflows — behaves
identically, because it is decided by `hensu-core`, which both runtimes embed unchanged.

> **`execute()` is not caught before it runs.** No push-time or load-time validator inspects action
> nodes, so a workflow using `execute()` uploads to the server with no complaint and fails only when
> that node executes. If a workflow is meant to run on the server, express its side effects as
> `send(...)` to a registered handler or as agent tool calls into the tenant's MCP servers.

## Workflow Structure

A workflow is the top-level container for defining an AI agent pipeline. A workflow is a Kotlin script: a file named `<name>.workflow.kts` in the working directory's `workflows/` folder that calls `workflow()` at its top level.

The DSL surface used throughout this reference is imported for you, so a script needs no `import` lines. Anything outside it can be imported explicitly at the top of the file. Do not wrap the call in a function: the function would never be called, and the build fails with `No workflow defined in script`.

```kotlin
workflow("WorkflowName") {
    description = "Description of what this workflow does"
    version = "1.0.0"

    state {
        // Typed state variable declarations (optional — enables load-time validation)
        input("topic", VarType.STRING)
        variable("summary", VarType.STRING)
    }

    agents {
        // Agent definitions
    }

    config {
        // Execution settings (optional)
    }

    graph {
        // Workflow graph definition
    }
}
```

### Editor Support

IntelliJ IDEA 2026.3 or later resolves workflow scripts through the script definition that ships in `hensu-dsl`. Earlier versions look for definitions only in library JARs, so they do not find the one built by this project.

1. Import the Gradle project and build the definition once: `./gradlew :hensu-dsl:classes`.
2. Open a file under `working-dir/workflows/`.

If the script is red and IntelliJ suggests only JDK imports, the file was opened before the definition was loaded, and IntelliJ keeps the generic Kotlin script configuration it assigned then. Run **Reload script configuration** (`Ctrl+Alt+Shift+R`, or search for it with **Find Action**) in that file.

### Properties

| Property      | Type    | Required | Default | Description                                |
|---------------|---------|----------|---------|--------------------------------------------|
| `description` | String? | No       | null    | Human-readable description of the workflow |
| `version`     | String  | No       | "1.0.0" | Semantic version of the workflow           |

### Top-Level Blocks

| Block         | Description                                                                                                              |
|---------------|--------------------------------------------------------------------------------------------------------------------------|
| `state { }`   | Optional typed state schema. When declared, enables load-time validation of `writes` and `{variable}` prompt references. |
| `agents { }`  | Agent definitions (models, roles, temperatures)                                                                          |
| `config { }`  | Workflow execution settings                                                                                              |
| `graph { }`   | Node graph (required)                                                                                                    |

## Agents

Agents are AI models that execute workflow steps. Each agent is configured with a model, role, and optional parameters.

```kotlin
agents {
    agent("agent-id") {
        role = "Agent Role"
        model = Models.CLAUDE_SONNET_4_5
        temperature = 0.7
        maxTokens = 4096
        instructions = "Additional system instructions"
        maintainContext = true
    }
}
```

### Agent Properties

| Property           | Type         | Required | Default     | Description                                                          |
|--------------------|--------------|----------|-------------|----------------------------------------------------------------------|
| `role`             | String       | Yes      | -           | Agent role description used in the system prompt                     |
| `model`            | String       | Yes      | -           | Model identifier (use `Models.*` constants or string)                |
| `temperature`      | Double       | No       | 0.7         | Sampling temperature (0.0-2.0)                                       |
| `maxTokens`        | Int?         | No       | null        | Maximum tokens in response (null = model default)                    |
| `tools`            | List<String> | No       | emptyList() | Tool identifiers available to this agent                             |
| `maxToolCalls`     | Int?         | No       | null        | Maximum tool calls per node execution (null = engine default of 10)  |
| `maintainContext`  | Boolean      | No       | false       | Whether to maintain conversation context across executions           |
| `instructions`     | String?      | No       | null        | Additional system instructions appended to role                      |
| `topP`             | Double?      | No       | null        | Top-p (nucleus) sampling parameter (0.0-1.0)                         |
| `frequencyPenalty` | Double?      | No       | null        | Frequency penalty for repetition (-2.0 to 2.0, OpenAI/DeepSeek only) |
| `presencePenalty`  | Double?      | No       | null        | Presence penalty for repetition (-2.0 to 2.0, OpenAI/DeepSeek only)  |
| `timeout`          | Long?        | No       | null        | Request timeout in seconds                                           |

`tools` names tools, not where they come from. The runtime executing the workflow supplies them: the CLI from its command catalog, its `mcp.yaml` servers, and the built-in file tools; the server from the tenant's own MCP servers. A name the target runtime cannot offer simply is not present when the node runs, so a workflow that leans on it will not behave the same in both. See [Runtime Targets](#runtime-targets).

## Graph

The graph defines the workflow's execution flow, including the start node and all node definitions.

```kotlin
graph {
    start at "first-node"

    node("first-node") {
        // Node definition
    }

    end("end")
}
```

### Graph Functions

| Function              | Description                                                |
|-----------------------|------------------------------------------------------------|
| `start at "nodeId"`   | Sets the workflow entry point node                         |
| `node(id) { }`        | Defines a standard agent-based node                        |
| `parallel(id) { }`    | Defines a parallel node with consensus                     |
| `fork(id) { }`        | Defines a fork node for parallel execution                 |
| `join(id) { }`        | Defines a join node to await forked paths                  |
| `generic(id) { }`     | Defines a generic node with custom executor                |
| `action(id) { }`      | Defines an action node for executing commands mid-workflow |
| `subWorkflow(id) { }` | Defines a sub-workflow delegation node                     |
| `end(id)`             | Defines an end node (workflow termination)                 |

## Nodes

### Standard Node

Standard nodes execute an agent with a prompt and transition based on the result.

```kotlin
node("node-id") {
    agent = "agent-id"
    prompt = "Your prompt with {placeholders}"
    rubric = "rubric-id.md"      // Optional
    writes("param1", "param2")   // Optional — declare state variables this node produces

    review(ReviewMode.OPTIONAL)  // Optional

    onSuccess goto "next-node"
    onFailure retry 3 otherwise "fallback-node"
    onApproval goto "approved-node"   // Optional — routes on boolean `approved` variable
    onRejection goto "rejected-node"  // Optional — routes when `approved` is false
}
```

#### Standard Node Properties

| Property | Type    | Required | Description                                                    |
|----------|---------|----------|----------------------------------------------------------------|
| `agent`  | String? | Yes      | ID of the agent to execute                                     |
| `prompt` | String? | Yes      | Inline prompt template or `.md` file reference from `prompts/` |
| `rubric` | String? | No       | Inline rubric content or `.md` file reference from `rubrics/`  |

#### Standard Node Functions

| Function             | Description                                                                                                                                         |
|----------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------|
| `writes("a", "b")`   | Declares state variables this node produces. Single name: full text stored. Multiple: JSON keys extracted.                                          |
| `review(mode)`       | Configures human review checkpoint                                                                                                                  |
| `onApproval goto`    | Routes when the `approved` engine variable is `true`. Falls through if absent or non-boolean.                                                       |
| `onRejection goto`   | Routes when the `approved` engine variable is `false`. Falls through if absent or non-boolean.                                                      |
| `onRejection revise` | Backtracks to a producer with a bounded retry budget on rejection. See [Bounded Revise](#bounded-revise-revise).                                    |
| `onCondition(v) { }` | Routes on an arbitrary declared output variable with typed predicates. See [Condition-Based Transitions](#condition-based-transitions-oncondition). |

### Parallel Node

Parallel nodes execute multiple branches concurrently and determine outcome via consensus.

```kotlin
parallel("review-committee") {
    branch("reviewer1") {
        agent = "reviewer"
        prompt = "Review the content: {previous-output}"
        yields("feedback", "suggestions")
    }
    branch("reviewer2") {
        agent = "reviewer"
        prompt = "Review the content: {previous-output}"
        yields("feedback", "suggestions")
    }
    branch("reviewer3") {
        agent = "reviewer"
        prompt = "Review the content: {previous-output}"
        yields("feedback", "suggestions")
    }

    consensus {
        strategy = ConsensusStrategy.MAJORITY_VOTE
        threshold = 0.5
    }

    onConsensus goto "approved"
    onNoConsensus goto "rejected"
}
```

#### Branch Properties

| Property   | Type          | Required | Description                                                                                                                                                                                      |
|------------|---------------|----------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `agent`    | String        | Yes      | ID of the agent to execute                                                                                                                                                                       |
| `prompt`   | String?       | No       | Inline prompt template or `.md` file reference from `prompts/`                                                                                                                                   |
| `rubric`   | String?       | No       | Inline rubric content or `.md` file reference from `rubrics/`. When set, the rubric's pass/fail result determines the branch's consensus vote (APPROVE/REJECT), overriding text-based heuristics |
| `weight`   | Double        | No       | Vote weight for `WEIGHTED_VOTE` consensus strategy. Higher values give more influence to the branch score (default: 1.0)                                                                         |
| `yields()` | vararg String | No       | State variable names this branch produces as structured domain output. The agent's JSON response must include these fields; the engine extracts and merges them into workflow state              |

#### Rubric-Based Consensus

When a branch declares a `rubric`, the engine evaluates the branch output against the rubric after execution. The rubric score and pass/fail status become the authoritative vote source for that branch:

- **Rubric passed** → branch votes **APPROVE** with the rubric score
- **Rubric failed** → branch votes **REJECT** with the rubric score

Branches without a rubric use engine-injected self-scoring – the agent produces `score`, `approved`, and `recommendation` fields automatically for vote-based strategies (not JUDGE_DECIDES).

#### Yield Merge Semantics

Votes and yields serve different purposes. Votes gate the transition path (`onConsensus` / `onNoConsensus`). Yields carry domain data into workflow state.

| Strategy                                      | Merge behavior                                                        |
|-----------------------------------------------|-----------------------------------------------------------------------|
| `MAJORITY_VOTE`, `UNANIMOUS`, `WEIGHTED_VOTE` | **All** branch yields merge into state, regardless of individual vote |
| `JUDGE_DECIDES`                               | Only the **winning** branch's yields merge into state                 |

When multiple branches yield the same field name, later branches overwrite earlier ones (map merge order matches branch declaration order).

#### Consensus Configuration

| Property    | Type              | Default       | Description                                                                |
|-------------|-------------------|---------------|----------------------------------------------------------------------------|
| `strategy`  | ConsensusStrategy | MAJORITY_VOTE | How to determine consensus                                                 |
| `judge`     | String?           | null          | Agent ID for JUDGE_DECIDES strategy                                        |
| `threshold` | Double?           | null          | Threshold for MAJORITY_VOTE (default: 0.5) or WEIGHTED_VOTE (default: 0.5) |

#### Consensus Strategies

| Strategy        | Description                                                                          |
|-----------------|--------------------------------------------------------------------------------------|
| `MAJORITY_VOTE` | Consensus when approvals strictly exceed `total * threshold`. Default threshold: 50% |
| `WEIGHTED_VOTE` | Weighted approval ratio must meet or exceed threshold                                |
| `UNANIMOUS`     | All branches must vote APPROVE                                                       |
| `JUDGE_DECIDES` | External judge agent reviews all branch outputs and makes final decision             |

### Fork Node

Fork nodes spawn multiple execution paths in parallel using virtual threads.

```kotlin
fork("parallel-research") {
    targets("research-area-1", "research-area-2", "research-area-3")
    waitAll = false  // Default: false (fire-and-forget, use join to wait)

    onComplete goto "join-results"
}
```

#### Fork Node Properties

| Property       | Type          | Default | Description                                               |
|----------------|---------------|---------|-----------------------------------------------------------|
| `targets(...)` | vararg String | -       | Node IDs to execute in parallel                           |
| `waitAll`      | Boolean       | false   | Whether to wait for all targets (usually false, use join) |

### Join Node

Join nodes await forked execution paths and merge their results.

```kotlin
join("merge-results") {
    await("parallel-research")  // Fork node ID to await
    mergeStrategy = MergeStrategy.COLLECT_ALL
    writes("merged_results")
    timeout = 60000  // 60 seconds
    failOnError = true

    onSuccess goto "process-results"
    onFailure retry 0 otherwise "handle-error"
}
```

#### Join Node Properties

| Property        | Type          | Default     | Description                                                                                           |
|-----------------|---------------|-------------|-------------------------------------------------------------------------------------------------------|
| `await(...)`    | vararg String | -           | Fork node IDs to await                                                                                |
| `mergeStrategy` | MergeStrategy | COLLECT_ALL | How to merge forked outputs                                                                           |
| `writes(...)`   | vararg String | -           | State variable(s) for merged output. Single-output strategies require exactly 1; MERGE_MAPS allows 1+ |
| `exports(...)`  | vararg String | (all)       | Whitelist of branch vars crossing join boundary                                                       |
| `timeout`       | Long          | 0           | Timeout in ms (0 = no timeout)                                                                        |
| `failOnError`   | Boolean       | true        | Fail join if any forked path fails                                                                    |

#### Merge Strategies

| Strategy           | Description                                                        |
|--------------------|--------------------------------------------------------------------|
| `COLLECT_ALL`      | Collect all outputs into a list                                    |
| `FIRST_SUCCESSFUL` | Use the first successful result                                    |
| `CONCATENATE`      | Concatenate all outputs as text                                    |
| `MERGE_MAPS`       | Spread each branch's map entries into individual parent state vars |

### Generic Node

Generic nodes delegate execution to user-registered handlers for custom logic.

```kotlin
generic("validate-input") {
    executorType = "validator"  // Handler identifier

    config {
        "minLength" to 10
        "maxLength" to 1000
        "required" to true
    }

    rubric = "validation-rubric.md"  // Optional

    onSuccess goto "process"
    onFailure retry 2 otherwise "error"
}
```

#### Generic Node Properties

| Property       | Type    | Required | Description                         |
|----------------|---------|----------|-------------------------------------|
| `executorType` | String  | Yes      | Handler identifier for lookup       |
| `config { }`   | Block   | No       | Configuration map passed to handler |
| `rubric`       | String? | No       | ID of rubric for output evaluation  |

#### Config Block Syntax

```kotlin
config {
    "key1" to "string value"
    "key2" to 42
    "key3" to true
    "key4" to listOf("a", "b", "c")
}
```

See [Generic Nodes](../docs/developer-guide-core.md#generic-nodes) in the Core Developer Guide for implementing handlers.

### Action Node

Action nodes execute commands or send data to external systems mid-workflow, then continue to the next node. Use action nodes to run git commands, send notifications, trigger webhooks, or publish events at any point during workflow execution.

`execute(...)` is CLI-only — the server has no local shell and fails the action at runtime, with nothing rejecting it at push time. `send(...)` works in both. See [Runtime Targets](#runtime-targets).

```kotlin
action("commit-changes") {
    execute("git-commit")  // Command ID from commands.yaml
    send("slack", mapOf("message" to "Changes committed"))

    onSuccess goto "deploy"
    onFailure retry 2 otherwise "rollback"
}
```

#### Action Node Functions

| Function                   | Description                                  |
|----------------------------|----------------------------------------------|
| `execute(commandId)`       | Execute command by ID from commands.yaml     |
| `send(handlerId)`          | Send to registered action handler            |
| `send(handlerId, payload)` | Send with payload data to registered handler |

See the [Command Catalog Guide](command-catalog.md) for declaring the commands `execute(...)`
refers to.

#### Send Action

The `send()` function delegates to registered `ActionHandler` implementations. Handlers encapsulate all configuration (endpoints, auth, protocols) and can implement any integration: HTTP calls, messaging (Slack, email), event publishing (Kafka, RabbitMQ), etc.

Payload values support `{variable}` template syntax, resolved from workflow context:

```kotlin
action("notify") {
    // Simple send
    send("slack")

    // Send with payload
    send("slack", mapOf(
        "message" to "Build completed: {status}",
        "channel" to "#deployments"
    ))

    // Multiple handlers
    send("email", mapOf("to" to "team@example.com", "subject" to "Build done"))
    send("github-dispatch", mapOf("event_type" to "deploy", "ref" to "{branch}"))

    onSuccess goto "end"
}
```

See [Action Handlers](../docs/developer-guide-core.md#action-handlers) in the Core Developer Guide for implementing handlers.

#### Example: CI/CD Pipeline with Actions

```kotlin
graph {
    start at "develop"

    node("develop") {
        agent = "coder"
        prompt = "Implement the feature"
        onSuccess goto "commit"
    }

    action("commit") {
        execute("git-commit")
        onSuccess goto "test"
    }

    node("test") {
        agent = "tester"
        prompt = "Run tests"
        onSuccess goto "deploy"
        onFailure retry 0 otherwise "end_failure"
    }

    action("deploy") {
        execute("deploy-prod")
        send("slack", mapOf("message" to "Deployed to production"))
        send("webhook", mapOf("event" to "deployed", "env" to "prod"))
        onSuccess goto "end_success"
    }

    end("end_success")
    end("end_failure", ExitStatus.FAILURE)
}
```

### Sub-Workflow Node

Sub-workflow nodes delegate execution to a nested workflow. The parent pauses at the boundary, the child runs to completion, and control returns with selected state variables mirrored back into the parent.

```kotlin
subWorkflow("delegate_summary") {
    target        = "sub-summarizer"
    targetVersion = "1.0.0"      // Optional, forward-compat with workflow versioning

    imports("draft")             // Copy from parent state into child under the same name
    writes("tl_dr")              // Mirror from child state back into parent under the same name

    onSuccess goto "publish"
    onFailure goto "handle_error"
}
```

#### Sub-Workflow Node Properties

| Property        | Type    | Required | Description                                                                                            |
|-----------------|---------|----------|--------------------------------------------------------------------------------------------------------|
| `target`        | String  | Yes      | Id of the child workflow to invoke                                                                     |
| `targetVersion` | String? | No       | Pinned version of the child workflow. Round-tripped through serialization; not enforced at runtime yet |

#### Sub-Workflow Node Functions

| Function              | Description                                                                                     |
|-----------------------|-------------------------------------------------------------------------------------------------|
| `imports("a", "b")`   | Parent state variables copied into the child under the same name                                |
| `writes("x", "y")`    | Child state variables mirrored back into the parent under the same name                         |
| `onSuccess goto`      | Route on successful child completion                                                            |
| `onFailure goto`      | Route on child failure                                                                          |

#### Same-Name Discipline

The DSL enforces identity mapping across the boundary – a name in `imports` or `writes` refers to the same key in both parent and child. The child's `state { }` schema is the contract; parents adapt their state variable names to match. This keeps sub-workflow integration explicit and greppable.

Validation rules (checked by `WorkflowBuilder.build()`):

- Every name in `imports` and `writes` must be declared in the parent workflow's `state { }` block.
- Engine variables (`score`, `approved`, `recommendation`) are rejected.
- `imports` and `writes` must not overlap.
- Duplicate names within either list are rejected.

#### Reference Graph Constraints

Sub-workflow references are validated before any node executes:

- **Cycles** – `SubWorkflowGraphValidator` rejects any cycle in the sub-workflow reference graph at load time (CLI) and push time (server).
- **Dangling references** – On the server push path, unresolved child ids are rejected alongside cycles in a single pass.
- **Depth cap** – Nested invocation is capped at depth 16 (`SubWorkflowNodeExecutor.MAX_DEPTH`). The executor throws before invoking a child beyond the cap; this is a hard guard against runaway recursion, not a tunable.
- **Tenant isolation** – `_tenant_id` is propagated from parent to child context, preserving multi-tenant isolation across the boundary.

### End Node

End nodes terminate workflow execution with a status. They contain no actions — use action nodes for command execution.

```kotlin
// Simple end node (defaults to SUCCESS)
end("exit")

// End with explicit status
end("success", ExitStatus.SUCCESS)
end("failure", ExitStatus.FAILURE)
```

#### Exit Status Types

| Type                 | Description                     |
|----------------------|---------------------------------|
| `ExitStatus.SUCCESS` | Successful completion (default) |
| `ExitStatus.FAILURE` | Failed completion               |

## Transitions

### Success Transition

```kotlin
onSuccess goto "next-node"
```

### Direct Failure Transition

```kotlin
onFailure goto "error-node"
```

Routes immediately to the target node on failure, with no retries.

### Failure with Retry

```kotlin
onFailure retry 3 otherwise "fallback-node"
```

Retries up to 3 times before transitioning to the fallback node.

### Score-Based Transitions

Route based on rubric evaluation scores. Conditions are evaluated in declaration order – the first match wins.

**Arms must be disjoint.** Overlapping arms (e.g. `greaterThanOrEqual 80.0` together with `greaterThanOrEqual 50.0`) are a **build error** — first-match-wins ordering would silently mask the later arm. Cover the middle band with an explicit `otherwise` else-arm instead of a range: `in` ranges are closed on both ends, so `` `in` 60.0..79.0 `` leaves fractional scores in `(79, 80)` unmatched, while `otherwise` is gap-free.

```kotlin
onScore {
    whenScore greaterThanOrEqual 90.0 goto "excellent"
    whenScore lessThan 50.0 goto "reject"
    otherwise goto "needs-work"      // covers [50, 90) with no gaps
}
```

Any arm may use `revise` instead of `goto` to backtrack to a producer with a bounded retry budget — see [Bounded Revise](#bounded-revise-revise). The `otherwise` arm must be last — declaring an arm after it is a build error. See [Else Arm](#else-arm-otherwise).

### Score Operators

| Operator             | Description                                                                                              |
|----------------------|----------------------------------------------------------------------------------------------------------|
| `greaterThan`        | Score > value                                                                                            |
| `greaterThanOrEqual` | Score >= value                                                                                           |
| `lessThan`           | Score < value                                                                                            |
| `lessThanOrEqual`    | Score <= value                                                                                           |
| `` `in` ``           | Score within range, closed on both ends (use backticks; prefer `otherwise` for middle bands — see above) |

### Condition-Based Transitions (`onCondition`)

Route on an arbitrary declared output variable — the general loop-exit primitive. A node revising itself under a bounded budget exits the loop when the agent self-reports a terminal value:

```kotlin
node("work") {
    agent  = "worker"
    prompt = "Work on this task: {task}."
    writes("result", "status")

    onCondition("status") {
        whenValue equalTo "complete" goto "done"
        whenValue equalTo "blocked" goto "escalate"
        otherwise revise "work" retry 5 otherwise "escalate"
    }
}
```

#### Value Operators

| Operator             | Operand type            | Description                                         |
|----------------------|-------------------------|-----------------------------------------------------|
| `equalTo`            | String, Boolean, Number | Value equals the operand (canonical-string compare) |
| `notEqualTo`         | String, Boolean, Number | Value differs from the operand                      |
| `greaterThan`        | Number                  | Value > operand                                     |
| `greaterThanOrEqual` | Number                  | Value >= operand                                    |
| `lessThan`           | Number                  | Value < operand                                     |
| `lessThanOrEqual`    | Number                  | Value <= operand                                    |

Each arm ends in `goto "node"` (optionally `with feedback`) or `revise "producer" retry N otherwise "escalate"` — see [Bounded Revise](#bounded-revise-revise).

#### Semantics and Validation

- **Declared variable required.** The routed variable must appear in the node's `writes(...)` — a build error names the missing declaration. The engine instructs the agent to emit the variable and extracts it from the JSON response.
- **First match wins.** Arms are evaluated in declaration order.
- **Arms must be disjoint.** Overlapping arms are a build error (a `notEqualTo "x"` arm overlaps every arm except `equalTo "x"` — use `otherwise` instead).
- **One predicate per arm, OR-only composition.** A conjunction such as `status == "complete" AND score >= 80` is deliberately inexpressible — have the agent emit a combined variable instead.
- **Coercion is lenient, mismatches are loud.** Equality compares canonical string forms (`equalTo "85"` matches the number `85`; `equalTo "true"` matches boolean `true`). Numeric operators accept numbers and numeric strings. A value that cannot be coerced (absent variable, non-numeric string under a numeric operator, nested JSON object) never matches **and** emits a transition warning naming the variable and predicate — the CLI prints it regardless of `-v`.
- **Only successful results are routed.** A failed node bypasses all condition arms and the else-arm, falling through to `onFailure` (or aborting the workflow if none is declared).
- **Blocks compose by ordering.** Multiple `onCondition { }` / `onScore { }` blocks on one node evaluate as a single first-match-wins list — see [Combining Transition Blocks](#combining-transition-blocks).

#### Routing on a blocked run (`_capability_gap_count`)

Two keys are written by the engine rather than by the agent, and are exempt from the `writes(...)` rule above — declaring either is a build error, because the agent's own output would then be able to erase the evidence that it was blocked. Every declaration site refuses them: a node's `writes(...)`, a parallel branch's `yields(...)`, and a sub-workflow node's `writes(...)`. The load-time validator refuses the same names again, for a workflow that reached it without passing through the DSL:

| Key                     | Value                                                                 | Use                         |
|-------------------------|-----------------------------------------------------------------------|-----------------------------|
| `_capability_gaps`      | list of records: tool, refusing gate, asking node, argument key names | inspection, the run summary |
| `_capability_gap_count` | number of records so far                                              | routing                     |

A tool call that is *refused* — not granted to the node, denied by a reviewer, refused because the run is unattended, or blocked because no sandbox backend works — appends a record and bumps the count. A call that ran and failed does not: the capability was there.

```kotlin
node("implement") {
    agent = "implementer"
    prompt = "Fix the failing test."
    tools = listOf("read_file", "edit_file", "run-tests")

    onCondition("_capability_gap_count") {
        whenValue greaterThanOrEqual 1 goto "escalate"
    }
    onSuccess goto "review"
}
```

Route the gap arm **before** the ordinary arm: first match wins, and a blocked run that reaches `onSuccess` looks like a healthy one. Conditions coerce scalars only, so route on the count and read `_capability_gaps` for the detail. The key is absent until the first refusal, so an arm testing it never matches on a clean run — give the node an ordinary arm to fall through to. That absence is silent: unlike an ordinary variable, whose absence means a typo or a missing `writes(...)` and is reported, a gap key nobody wrote is what a healthy run looks like, so routing on it costs a clean run no warning.

See [`docs/cli-tool-execution-security-model.md`](cli-tool-execution-security-model.md) for what counts as a refusal and why.

### Else Arm (`otherwise`)

Both `onScore { }` and `onCondition { }` accept one explicit else-arm covering every value no earlier arm matched, so the workflow cannot die with "No valid transition" at runtime:

```kotlin
otherwise goto "review"                              // forward, optionally with feedback
otherwise revise "draft" retry 3 otherwise "escalate" // bounded backtrack
```

- The else-arm must be **last** — declaring an arm after it is a build error.
- Only **one** else-arm per block.
- Like the value arms, the else-arm routes successful results only; failures fall through to `onFailure`.

### Combining Transition Blocks

All transition declarations on a node — `onSuccess`, `onScore { }`, `onCondition { }`, `onApproval` / `onRejection`, `onFailure` — compile into a single flat rule list in declaration order. There is no precedence between blocks: at runtime the engine walks the list once and the **first matching rule wins, across block boundaries**. Block order is therefore load-bearing.

Two consequences follow:

- **Disjointness is checked per block only.** Arms inside one `onScore { }` or `onCondition { }` block must not overlap (build error), but arms in *different* blocks are never compared — an earlier block silently shadows a later one wherever both would match.
- **An else-arm ends the line.** `otherwise` compiles to an unconditional rule that matches every successful result, so any block declared after it is unreachable. Declare at most one else-arm per node, in the last conditional block.

`onFailure` is exempt from both concerns: score, condition, approval, and else-arm rules route successful results only, so failure routing works the same wherever it is declared (convention: last).

**Guard first, grade second** — a status check preempts score routing; the guard block has no else-arm, so unmatched values fall through to the next block:

```kotlin
node("review") {
    agent = "reviewer"
    writes("status")

    onCondition("status") {
        whenValue equalTo "blocked" goto "human-triage"   // no otherwise — falls through
    }
    onScore {
        whenScore greaterThanOrEqual 80.0 goto "publish"
        whenScore lessThan 80.0 revise "draft" retry 3 otherwise "escalate"
    }
    onFailure goto "error"
}
```

`status == "blocked"` routes to triage even with a score of 95; every other status reaches the score arms.

**Sequential guards approximate a conjunction** — "publish only if `status == "complete"` and score ≥ 80" is expressed by ordering, since a later block is only reachable when no earlier arm matched:

```kotlin
onCondition("status") {
    whenValue notEqualTo "complete" revise "draft" retry 5 otherwise "escalate"
}
onScore {
    whenScore greaterThanOrEqual 80.0 goto "publish"
    whenScore lessThan 80.0 revise "draft" retry 3 otherwise "escalate"
}
```

Note the two `revise` arms track independent budgets (`condition` and `score` namespaces), so the node may re-run up to 5 + 3 times in total. When that is not intended, prefer a single combined variable emitted by the agent (e.g. `done`) and one `onCondition("done")` block.

**Anti-pattern: else-arm in a non-final block** — everything after it is dead code:

```kotlin
onCondition("status") {
    whenValue equalTo "complete" goto "publish"
    otherwise goto "revise-queue"       // matches every remaining SUCCESS
}
onScore {
    whenScore lessThan 50.0 goto "escalate"   // unreachable
}
```

This builds without error — the engine cannot distinguish a shadowed block from deliberate fall-through — so the ordering discipline is on the workflow author.

### Approval Transitions

Route based on the `approved` boolean engine variable. The engine injects it automatically when `onApproval` or `onRejection` routing is present — do not declare it in `writes()`:

```kotlin
node("classify") {
    agent = "classifier"
    prompt = "Evaluate the content. Output JSON: {\"approved\": true/false}"

    onApproval goto "publish"
    onRejection goto "revise"
}
```

Falls through (no match) if the `approved` key is absent or not a boolean. Both transitions are optional — you can use only `onApproval`, only `onRejection`, or combine with `onScore`.

On a node that also declares a `review { }` block, the reviewer outranks the agent: see [Review Decisions and Routing](#review-decisions-and-routing).

`onCondition` cannot be used as a substitute here. The engine variables `score`, `approved`, and `recommendation` are rejected by `onCondition(...)` at build time, because routing on them through a generic predicate would look equivalent to `onApproval` / `onScore` while bypassing the prompt injection, output extraction, and review-verdict handling those arms carry.

### Bounded Revise (`revise`)

A `revise` transition backtracks to a producer node to fix its output, but bounds the loop with a retry budget. While the budget is unspent the workflow re-runs the producer; once the budget is exhausted it escalates to a fallback node instead of looping forever.

```kotlin
revise "producer-node" retry 3 otherwise "escalate-node"
```

| Segment             | Meaning                                                                |
|---------------------|------------------------------------------------------------------------|
| `revise "producer"` | Node to re-execute on each attempt (the backtrack target)              |
| `retry N`           | Maximum attempts before escalation                                     |
| `otherwise "node"`  | Escalation target once the budget is exhausted                         |

`revise` is available on four triggers, each tracking its own per-node retry budget:

```kotlin
// Approval (standard node): reviewer keeps rejecting → re-run the producer, then escalate
onRejection revise "write" retry 3 otherwise "escalate"

// No consensus (parallel node): branches disagree → re-run the producer, then escalate
onNoConsensus revise "draft" retry 3 otherwise "manual-review"

// Score (standard node): a low-scoring arm backtracks instead of routing forward
onScore {
    whenScore greaterThanOrEqual 70.0 goto "publish"
    whenScore lessThan 70.0 revise "write" retry 3 otherwise "escalate"
}

// Condition (standard node): any non-terminal status revises the worker — the ralph-loop pattern
onCondition("status") {
    whenValue equalTo "complete" goto "done"
    otherwise revise "work" retry 5 otherwise "escalate"
}
```

The retry budget is namespaced per node and per trigger kind (`approval`, `consensus`, `score`, `condition`), so a node carrying more than one `revise` rule tracks each independently. Counters reset when the node transitions forward (any non-revise move).

Backtracking always forwards the `recommendation` feedback to the producer (see [Feedback Preservation](#feedback-preservation-with-feedback) and [Engine Variables](#engine-variables)) — that is the point of a revise loop. Contrast with `onFailure retry N otherwise` (blind self-loop on application failure, no backtrack, no feedback).

### Feedback Preservation (`with feedback`)

By default, forward transitions clear all engine variables (`score`, `approved`, `recommendation`) from the state context. Append `with feedback` to a transition to keep the `recommendation` value so the target node sees evaluation feedback from the previous node.

```kotlin
// Score-based: writer sees why it scored low
onScore {
    whenScore lessThan 70.0 goto "write" with feedback
    whenScore greaterThanOrEqual 70.0 goto "publish"
}

// Approval-based: rejected node sees reviewer reasoning
onRejection goto "revise" with feedback

// Success: forward feedback to the next node
onSuccess goto "next" with feedback
```

`with feedback` is available on all transition types except `onFailure` (application exceptions produce no agent feedback). It is an ordinary infix call, so `with` must sit on the same line as the end of the chain it annotates.

The clause keeps feedback; it does not ask for any. A node produces a `recommendation` when it routes on score, approval, or a condition; a parallel node with a `consensus` block produces one from its votes. Marking an edge of any other node passes along whatever feedback that node itself received.

#### With `revise` (bounded retry)

Backtrack transitions from `revise` always preserve recommendation — that is the purpose of retry loops. The `with feedback` clause on `revise` itself is accepted as a no-op so users do not need to remember the distinction:

```kotlin
// These are equivalent — backtrack always preserves feedback
onRejection revise "write" retry 3 otherwise "escalate"
onRejection revise "write" with feedback retry 3 otherwise "escalate"
```

To preserve feedback on the **escalation** edge (when retries are exhausted), append `with feedback` after `otherwise`:

```kotlin
onRejection revise "write" retry 3 otherwise "escalate" with feedback
```

Both positions are independent and composable:

```kotlin
onRejection revise "write" with feedback retry 3 otherwise "escalate" with feedback
// ↑ no-op (backtrack already preserves)     ↑ meaningful (escalation preserves)
```

### Consensus Transitions (Parallel Nodes)

```kotlin
onConsensus goto "approved"
onNoConsensus goto "rejected"
```

`onNoConsensus` also accepts `revise` to backtrack to a producer with a bounded retry budget instead of routing forward — see [Bounded Revise](#bounded-revise-revise):

```kotlin
onNoConsensus revise "draft" retry 3 otherwise "manual-review"
```

Marked `with feedback`, any of these edges hands the target node the branch votes – each branch's verdict and output, or the judge's reasoning under `JUDGE_DECIDES`:

```kotlin
onConsensus goto "polish" with feedback
onNoConsensus goto "rework" with feedback
onNoConsensus revise "draft" retry 3 otherwise "manual-review" with feedback
```

### Fork Completion Transition

```kotlin
onComplete goto "join-node"
```

## State Variables (`writes`)

The `writes()` function on a node declares which state variables that node produces. The engine routes the agent's output into context under those variable names, making them available as `{placeholder}` in subsequent prompts.

### How It Works

- **Single name** — `writes("summary")`: engine tries to parse the output as JSON and extract the key; falls back to storing the full raw text if the key is absent or output is not JSON.
- **Multiple names** — `writes("fact1", "fact2", "fact3")`: engine parses output as JSON and extracts each declared key into context.

### Example

```kotlin
node("extract_facts") {
    agent = "researcher"
    prompt = """
        Research Georgia (the country) and provide specific facts.

        Output JSON with exactly these keys:
        {"largest_lake": "...", "highest_peak": "...", "capital_population": "..."}
    """.trimIndent()

    writes("largest_lake", "highest_peak", "capital_population")

    onSuccess goto "use_facts"
}

node("use_facts") {
    agent = "writer"
    prompt = """
        Using these facts about Georgia:
        - Largest lake: {largest_lake}
        - Highest peak: {highest_peak}
        - Capital population: {capital_population}

        Write a compelling travel advertisement.
    """.trimIndent()

    onSuccess goto "end"
}
```

### Best Practices

1. **Be explicit in prompts**: Tell the agent exactly what JSON format you expect
2. **Use descriptive names**: Match `writes` names to `{placeholder}` names in downstream prompts
3. **Request JSON-only output**: Ask the agent to output only JSON for reliable extraction
4. **Lower temperature**: Use lower temperature (0.3-0.5) for more consistent JSON output
5. **Never `writes` engine variables**: `score`, `approved`, and `recommendation` are managed by the engine — `writes()` rejects them, at build time in the DSL and again in the load-time validator. The same holds for the capability-gap keys, at every declaration site: `writes()`, a branch's `yields()`, and a sub-workflow node's `writes()`.

### Supported JSON Values

- String: `"key": "value"`
- Numeric: `"key": 123`
- Boolean: `"key": true`

Nested objects and arrays are not currently extracted.

## State Schema

Declare a typed schema for all domain-specific state variables at the workflow level. When declared, the schema is validated at load time — `WorkflowBuilder.build()` throws `IllegalStateException` if any `writes` name or prompt `{variable}` is not declared.

Engine variables (`score`, `approved`, `recommendation`) are always implicitly valid — never declare them in the schema, and `writes()` rejects them outright. See [Engine Variables](#engine-variables) for the full contract.

```kotlin
workflow("ContentPipeline") {
    state {
        input("topic", VarType.STRING)             // required in initial context
        variable("article", VarType.STRING)        // produced by a node via writes("article")
        variable("confidence", VarType.NUMBER)     // produced by a node via writes("confidence")
    }

    // ...
}
```

### State Block Functions

| Function                            | Description                                                                                                                        |
|-------------------------------------|------------------------------------------------------------------------------------------------------------------------------------|
| `input(name, type)`                 | Declares a variable required in the initial context from the caller                                                                |
| `variable(name, type)`              | Declares a variable produced by a node via `writes`                                                                                |
| `variable(name, type, description)` | Declares a node-produced variable with a description surfaced as an LLM output hint. Prefer this when the name alone is ambiguous. |

### VarType Values

| Type          | JSON equivalent          |
|---------------|--------------------------|
| `STRING`      | `string`                 |
| `NUMBER`      | `number`                 |
| `BOOLEAN`     | `boolean`                |
| `LIST_STRING` | `array` of `string`      |

## Engine Variables

Engine variables are managed entirely by the Hensu engine — they are injected automatically into the LLM prompt and extracted from the JSON response. They are **always implicitly valid** in `{placeholder}` references, so a prompt may reference `{recommendation}` without declaring it. Declaring one in `writes()` is a build error; declaring one in `state { }` is merely redundant.

| Variable         | Type    | When present                                                                       | Description                                                                                                              |
|------------------|---------|------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------|
| `score`          | Number  | Node has `onScore { }` routing (rubric-evaluated or self-scoring)                  | Quality score 0–100. Drives `onScore` transitions.                                                                       |
| `approved`       | Boolean | Node has `onApproval` / `onRejection` routing                                      | `true` = approved, `false` = rejected. Falls through if absent.                                                          |
| `recommendation` | String  | Node has `onScore { }`, `onCondition { }`, or `onApproval` / `onRejection` routing | Improvement feedback or review reasoning. Auto-surfaced to the next node when preserved across a transition (see below). |

The "When present" column lists the **standard-node** routing that drives injection. On a **parallel node**, all three are produced instead by branch self-scoring on vote-based strategies (`MAJORITY_VOTE`, `WEIGHTED_VOTE`, `UNANIMOUS`) — never under `JUDGE_DECIDES`, regardless of the `onConsensus` / `onNoConsensus` transition declared. See [Rubric-Based Consensus](#rubric-based-consensus).

### How engine variables flow

```mermaid
flowchart TD
    si(["ScoreVariableInjector\n(onScore nodes)"]) --> ri(["RecommendationVariableInjector\n(score OR approval nodes)"])
    ai(["ApprovalVariableInjector\n(onApproval nodes)"]) --> ri
    ri --> llm(["LLM JSON response\n{score, recommendation, approved}"])
    llm --> oe(["OutputExtractionPostProcessor\n(extracts engine vars + writes)"])

    style si fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style ai fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style ri fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px
    style llm fill:#2c2c2e, stroke:#0A84FF, color:#ebebf5, stroke-width:1px
    style oe fill:#2c2c2e, stroke:#48484a, color:#ebebf5, stroke-width:1px

    linkStyle default stroke:#0A84FF, stroke-width:1px
```

### Feedback reaches the next node automatically

When a `recommendation` value is preserved across a transition (any backtrack `revise`, or a forward move marked [`with feedback`](#feedback-preservation-with-feedback)), the engine appends it to the target node's prompt as a `### Previous Feedback` section before execution. The producer sees the prior feedback with no prompt changes on your part:

```kotlin
node("score-content") {
    agent = "reviewer"
    prompt = "Review the article: {article}\nOutput a score and feedback."
    rubric = "content-quality.md"

    onScore {
        whenScore greaterThanOrEqual 80.0 goto "publish"
        whenScore lessThan 80.0 revise "revise" retry 3 otherwise "escalate"
    }
}

node("revise") {
    agent = "writer"
    // The engine appends the prior feedback as a "### Previous Feedback" section automatically.
    prompt = "Revise the article: {article}"

    writes("article")
    onSuccess goto "score-content"
}
```

## Rubrics
Rubrics define quality evaluation criteria for node outputs. Rubric files should be placed in the `rubrics/` directory of your working directory.

To use a rubric, specify the filename in the node's `rubric` property:

```kotlin
node("review") {
    agent = "reviewer"
    prompt = "Review this code"
    rubric = "content-quality.md"  // References rubrics/content-quality.md

    onScore {
        whenScore greaterThanOrEqual 80.0 goto "approve"
        whenScore lessThan 80.0 goto "revise"
    }
}
```

## Human Review

Add human review checkpoints to nodes.

### Simple Review

```kotlin
node("draft") {
    agent = "writer"
    prompt = "Write first draft"

    review(ReviewMode.REQUIRED)

    onSuccess goto "publish"
}
```

### Detailed Review Configuration

```kotlin
node("critical-step") {
    agent = "analyzer"
    prompt = "Analyze data"

    review {
        mode = ReviewMode.REQUIRED
        allowBacktrack = true
        allowEdit = true
    }

    onSuccess goto "next"
}
```

### Review Modes

| Mode                  | Description                 |
|-----------------------|-----------------------------|
| `ReviewMode.DISABLED` | No human review             |
| `ReviewMode.OPTIONAL` | Review only on failure      |
| `ReviewMode.REQUIRED` | Always require human review |

### Review Properties

| Property         | Type       | Default  | Description                       |
|------------------|------------|----------|-----------------------------------|
| `mode`           | ReviewMode | DISABLED | When to require review            |
| `allowBacktrack` | Boolean    | false    | Allow returning to previous nodes |
| `allowEdit`      | Boolean    | false    | Allow editing the output          |

### Review Decisions and Routing

A reviewer's decision drives the graph, and it outranks whatever the agent concluded about its own output.

```kotlin
node("assess") {
    agent = "analyst"
    prompt = "Assess the risk. Output JSON: {\"approved\": true/false}"

    review(ReviewMode.REQUIRED)

    onApproval goto "approved"
    onRejection goto "declined"
}
```

If the analyst emits `"approved": false` and the reviewer approves, the workflow goes to `approved`. The two claims are kept on separate channels — the agent's `approved` variable, and the reviewer's verdict — and `onApproval` / `onRejection` consult the verdict first whenever a human decided. Nothing overwrites anything, and the outcome does not depend on the order in which the engine's processors run.

| Decision  | Effect                                                                           |
|-----------|----------------------------------------------------------------------------------|
| Approve   | Routes to `onApproval`. Any submitted context edits are merged first.            |
| Reject    | Routes to `onRejection` when the node declares one; otherwise ends the workflow. |
| Backtrack | Returns to the chosen node, carrying the reviewer's reason as feedback.          |

**Rejection is not automatically fatal.** A rejection ends the workflow outright only on a node that declares no `onRejection` arm — there, there is nowhere to route it. Declare the arm and the rejection travels through the graph like any other decision, so `onRejection goto "declined"` actually reaches `declined`.

**The reviewer's reason becomes feedback.** On a backtrack, and on any forward transition marked `with feedback`, the reason is published as `recommendation` and injected into the next node's prompt, overriding the agent's own justification.

**Give every verdict somewhere to go.** A review node that declares one approval arm must either declare the other or follow it with a catch-all, or the build fails: a verdict with no matching rule would kill the execution at runtime with `No valid transition`. A trailing `onSuccess` or else-arm absorbs the missing verdict, which builds with a warning rather than an error — the ordering matters, since a catch-all placed *before* the arms would swallow both verdicts instead. A review node with no approval arm at all is valid — rejection is terminal there by design.

### Recovery Semantics

Two consequences are worth knowing when running with durable persistence.

- **A fork recovers branch by branch.** Each branch of a `fork`, and each sub-workflow, records its own checkpoints in the execution journal, and the model turns and tool outcomes of every agent that declares tools are recorded as well. A crash inside a fork resumes each branch from its last checkpoint: a branch that had finished is not run again, and an interrupted node replays what it had recorded instead of asking the model or calling a tool again. The branches of a `parallel` node take no checkpoints: they run again, replaying what they recorded. An agent without tools records nothing and is asked again.
- **A review can be re-requested.** The reviewer's verdict lives only for the moment between the decision being applied and the outgoing transition being resolved. A crash inside that window recovers to the checkpoint before the review, so the review is requested once more.

## Available Models

Use the `Models` object for type-safe model references:

```kotlin
// Anthropic Claude
Models.CLAUDE_OPUS_4_6          // claude-opus-4-6
Models.CLAUDE_OPUS_4_5          // claude-opus-4-5
Models.CLAUDE_SONNET_4_6        // claude-sonnet-4-6
Models.CLAUDE_SONNET_4_5        // claude-sonnet-4-5
Models.CLAUDE_HAIKU_4_5         // claude-haiku-4-5

// OpenAI
Models.GPT_4                    // gpt-4
Models.GPT_4_TURBO              // gpt-4-turbo
Models.GPT_4O                   // gpt-4o

// Google Gemini
Models.GEMINI_3_1_FLASH_LITE    // gemini-3.1-flash-lite
Models.GEMINI_3_1_PRO           // gemini-3.1-pro-preview
Models.GEMINI_2_5_FLASH         // gemini-2.5-flash
Models.GEMINI_2_5_PRO           // gemini-2.5-pro

// DeepSeek
Models.DEEPSEEK_V4_FLASH        // deepseek-v4-flash
Models.DEEPSEEK_V4_PRO          // deepseek-v4-pro

// Stub (scripted responses, no API call)
Models.STUB                     // stub
```

## External Prompt Files

Prompts can be loaded from external Markdown files in the `prompts/` directory:

```kotlin
node("review") {
    agent = "reviewer"
    prompt = "review-prompt.md"  // Loaded from prompts/review-prompt.md
    onSuccess goto "end"
}

node("custom") {
    agent = "writer"
    prompt = "custom/detailed-prompt.md"  // prompts/custom/detailed-prompt.md
    onSuccess goto "end"
}
```

## Running Workflows

### Local Execution

```bash
# Execute workflow
hensu run my-workflow.workflow.kts -d working-dir

# Execute with verbose output
hensu run my-workflow.workflow.kts -d working-dir -v

# Execute with stub agents (no API calls)
HENSU_STUB_ENABLED=true hensu run my-workflow.workflow.kts -d working-dir -v

# Validate syntax
hensu validate my-workflow.workflow.kts -d working-dir

# Visualize as text
hensu visualize my-workflow.workflow.kts -d working-dir

# Visualize as Mermaid diagram
hensu visualize my-workflow.workflow.kts -d working-dir --format mermaid
```

### Compile and Push to Server

```bash
# Compile DSL to JSON
hensu build my-workflow.workflow.kts -d working-dir

# Push compiled JSON to server
hensu push my-workflow --server http://localhost:8080

# Pull workflow from server
hensu pull my-workflow

# List workflows on server
hensu list
```

## Complete Example

```kotlin
workflow("ContentPipeline") {
    description = "Research, write, and review content with parallel review"
    version = "1.0.0"

    state {
        input("topic", VarType.STRING)
        variable("fact1", VarType.STRING)
        variable("fact2", VarType.STRING)
        variable("fact3", VarType.STRING)
        variable("article", VarType.STRING)
    }

    agents {
        agent("researcher") {
            role = "Research Analyst"
            model = Models.GEMINI_2_5_FLASH
            temperature = 0.3
        }

        agent("writer") {
            role = "Content Writer"
            model = Models.CLAUDE_SONNET_4_5
            temperature = 0.7
            maintainContext = true
        }

        agent("reviewer") {
            role = "Content Reviewer"
            model = Models.GPT_4O
            temperature = 0.5
        }
    }

    graph {
        start at "research"

        node("research") {
            agent = "researcher"
            prompt = """
                Research {topic} and provide key facts.
            """.trimIndent()

            writes("fact1", "fact2", "fact3")

            onSuccess goto "write"
            onFailure retry 2 otherwise "end_failure"
        }

        node("write") {
            agent = "writer"
            prompt = """
                Write an article about {topic} using these facts:
                - {fact1}
                - {fact2}
                - {fact3}
            """.trimIndent()

            writes("article")

            onSuccess goto "parallel-review"
        }

        parallel("parallel-review") {
            branch("quality-review") {
                agent = "reviewer"
                prompt = "Review for quality: {article}"
                yields("quality_feedback")
            }
            branch("accuracy-review") {
                agent = "reviewer"
                prompt = "Review for accuracy: {article}"
                yields("accuracy_feedback")
            }

            consensus {
                strategy = ConsensusStrategy.MAJORITY_VOTE
                threshold = 0.5
            }

            onConsensus goto "end_success"
            onNoConsensus goto "write"
        }

        end("end_success", ExitStatus.SUCCESS)
        end("end_failure", ExitStatus.FAILURE)
    }
}
```
