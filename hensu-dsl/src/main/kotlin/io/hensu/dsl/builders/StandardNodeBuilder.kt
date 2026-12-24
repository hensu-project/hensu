package io.hensu.dsl.builders

import io.hensu.core.execution.EngineVariables
import io.hensu.core.review.ReviewConfig
import io.hensu.core.review.ReviewMode
import io.hensu.core.rubric.RubricParser
import io.hensu.core.tool.CapabilityGaps
import io.hensu.core.workflow.node.StandardNode
import io.hensu.core.workflow.transition.ApprovalTransition
import io.hensu.core.workflow.transition.SuccessTransition
import io.hensu.core.workflow.transition.TransitionRule
import io.hensu.core.workflow.transition.TransitionRuleChecks
import io.hensu.dsl.WorkingDirectory
import io.hensu.dsl.extensions.resolveAsPrompt
import io.hensu.dsl.extensions.resolveAsRubric

/**
 * DSL builder for standard workflow nodes.
 *
 * Standard nodes execute an agent with a prompt and transition based on the result. They support
 * rubric evaluation, human review, and typed state variable output via `writes`.
 *
 * Example:
 * ```kotlin
 * node("research") {
 *     agent = "researcher"
 *     prompt = "research.md"
 *     rubric = "quality"
 *     writes("findings", "confidence")
 *     review(ReviewMode.REQUIRED)
 *     onSuccess goto "write"
 *     onFailure retry 2 otherwise "error"
 *     onRejection revise "research" retry 3 otherwise "escalate"
 * }
 * ```
 *
 * @property id unique node identifier
 * @property workingDirectory base directory for prompt resolution
 * @see io.hensu.core.workflow.node.StandardNode for compiled node
 */
@WorkflowDsl
class StandardNodeBuilder(private val id: String, private val workingDirectory: WorkingDirectory) :
    BaseNodeBuilder, TransitionMarkers {
    var agent: String? = null

    /**
     * Prompt for the node. Can be either:
     * - Plain text prompt (e.g., "Review this code: {code}")
     * - Name of a prompt file (e.g., "review.md" -> prompts/review.md)
     * - Relative path within prompts (e.g., "custom/review.md" -> prompts/custom/review.md)
     *
     * If the value ends with .md, it will be resolved from the prompts directory.
     */
    var prompt: String? = null
    var rubric: String? = null

    private var writes: List<String> = emptyList()
    private val transitionBuilder = TransitionBuilder()
    private var reviewConfig: ReviewConfig? = null

    /**
     * Define transition on success. Usage: `onSuccess goto "next_node"` or `onSuccess goto
     * "next_node" with feedback`
     */
    infix fun onSuccess.goto(targetNode: String): GotoHandle {
        transitionBuilder.addSuccessTransition(targetNode)
        return GotoHandle(transitionBuilder.rulesRef()) { SuccessTransition(targetNode, true) }
    }

    /** Define direct failure transition without retry. Usage: onFailure goto "error-node" */
    infix fun onFailure.goto(targetNode: String) {
        transitionBuilder.addFailureTransition(targetNode)
    }

    /** Define transition on failure with retry. Usage: onFailure retry 3 otherwise "fallback" */
    infix fun onFailure.retry(count: Int): RetryBuilder =
        transitionBuilder.createRetryBuilder(count)

    /** Access to [onApproval] marker for approval transition syntax. */
    @Suppress("RemoveRedundantQualifierName")
    val onApproval: onApproval
        get() = io.hensu.dsl.builders.onApproval

    /** Access to [onRejection] marker for rejection transition syntax. */
    @Suppress("RemoveRedundantQualifierName")
    val onRejection: onRejection
        get() = io.hensu.dsl.builders.onRejection

    /**
     * Define transition on agent approval. Usage: `onApproval goto "finalize"` or `onApproval goto
     * "finalize" with feedback`
     */
    infix fun onApproval.goto(targetNode: String): GotoHandle {
        transitionBuilder.addApprovalTransition(true, targetNode)
        return GotoHandle(transitionBuilder.rulesRef()) {
            ApprovalTransition(true, targetNode, true)
        }
    }

    /**
     * Define transition on agent rejection. Usage: `onRejection goto "improve"` or `onRejection
     * goto "improve" with feedback`
     */
    infix fun onRejection.goto(targetNode: String): GotoHandle {
        transitionBuilder.addApprovalTransition(false, targetNode)
        return GotoHandle(transitionBuilder.rulesRef()) {
            ApprovalTransition(false, targetNode, true)
        }
    }

    /**
     * Defines a bounded-revise transition on agent rejection.
     *
     * Retries the producer node up to a budget, then escalates to a fallback target.
     *
     * Usage: `onRejection revise "producer" retry 3 otherwise "escalate"`
     *
     * @param producerNode the node to re-execute on each retry
     * @return builder for specifying retry budget and escalation target
     */
    infix fun onRejection.revise(producerNode: String): ReviseBuilder =
        transitionBuilder.createReviseBuilder(ApprovalTransition(false, producerNode), "approval")

    /**
     * Declares the semantic state variable names this node produces.
     * - Single name: full text response stored under that variable key.
     * - Multiple names: JSON response parsed, each key extracted to the declared variable.
     *
     * All names must be declared in the workflow `state {}` block. The engine variables `score`,
     * `approved`, and `recommendation` are reserved and rejected here: the engine infers them from
     * the node's transition rules and consensus configuration, injects the matching format
     * instructions into the prompt, and extracts them from the response on its own. The capability
     * gap keys are rejected for the same reason – the tool loop writes them while the node runs, so
     * a node that also declared them would let the agent's own output erase the record of what it
     * was refused. Declarations are validated again at workflow load time, so programmatically
     * built workflows are held to the same rule.
     *
     * @param names variable names this node writes to
     */
    fun writes(vararg names: String) {
        for (name in names) {
            require(!EngineVariables.isEngineVar(name)) {
                "Node '$id': writes field '$name' is a reserved engine variable. " +
                    "Use a different name (e.g. 'review_$name')."
            }
            require(name !in CapabilityGaps.RESERVED_KEYS) {
                "Node '$id': writes field '$name' is written by the engine – it records tool " +
                    "refusals there. Route on it with onCondition(\"${CapabilityGaps.COUNT_KEY}\"); " +
                    "never declare it."
            }
        }
        writes = names.toList()
    }

    /**
     * Define score-based transitions.
     *
     * Scores are resolved in priority order:
     * 1. Rubric evaluation score (if this node has [rubric] set)
     * 2. Self-reported score from context keys: "score", "final_score", "quality_score",
     *    "evaluation_score" (populated via `writes`)
     *
     * When a node has both a rubric and onScore transitions, the onScore transitions take
     * precedence over auto-backtrack for failed rubrics.
     *
     * Usage:
     * ```kotlin
     * onScore {
     *     whenScore greaterThanOrEqual 80.0 goto "success"
     *     whenScore lessThan 80.0 revise "producer" retry 3 otherwise "escalate"
     * }
     * ```
     */
    fun onScore(block: ScoreTransitionBuilder.() -> Unit) {
        transitionBuilder.onScore(block)
    }

    /**
     * Define conditional transitions routed on a declared output variable.
     *
     * The variable must be declared via [writes] so the engine instructs the agent to produce it –
     * validated at build time.
     *
     * Usage:
     * ```kotlin
     * onCondition("status") {
     *     whenValue equalTo "complete" goto "publish"
     *     whenValue notEqualTo "complete" revise "draft" retry 5 otherwise "escalate"
     * }
     * ```
     */
    fun onCondition(variable: String, block: ConditionTransitionBuilder.() -> Unit) {
        transitionBuilder.onCondition(variable, block)
    }

    /** Define human review (simple mode). Usage: review(ReviewMode.REQUIRED) */
    fun review(mode: ReviewMode) {
        reviewConfig = ReviewConfig(mode, false, false)
    }

    /**
     * Define human review (detailed mode). Usage: review { mode = ReviewMode.REQUIRED
     * allowBacktrack = true allowEdit = true }
     */
    fun review(block: ReviewConfigBuilder.() -> Unit) {
        val builder = ReviewConfigBuilder()
        builder.apply(block)
        reviewConfig = builder.build()
    }

    override fun build(): StandardNode {
        validateTransitions(transitionBuilder.build())
        return StandardNode.builder()
            .id(id)
            .agentId(agent)
            .prompt(prompt.resolveAsPrompt(workingDirectory))
            .rubric(
                rubric.resolveAsRubric(workingDirectory)?.let { RubricParser.parseContent(id, it) }
            )
            .reviewConfig(reviewConfig)
            .transitionRules(transitionBuilder.build())
            .writes(writes)
            .build()
    }

    /**
     * Validates the compiled transition rules at build time:
     * - every custom variable a rule routes on must be declared in [writes] (engine variables and
     *   the engine-owned capability-gap keys are written by the engine itself and exempt)
     * - two bounded rules must not share a retry-counter namespace on one node
     * - a bounded retry arm ordered before an exit arm is logged as a warning (the exit arm cannot
     *   fire until the budget is exhausted)
     */
    private fun validateTransitions(rules: List<TransitionRule>) {
        val declared = writes.toSet()
        for (rule in rules) {
            // The capability-gap keys are recorded by the tool loop, not produced by the
            // agent, so demanding a writes() declaration would ask an author to promise
            // output the agent must never emit — and the engine refuses that declaration.
            val custom =
                rule.requiredRoutingVars() - EngineVariables.all() - CapabilityGaps.RESERVED_KEYS
            for (variable in custom) {
                require(variable in declared) {
                    "Node '$id': transition routes on variable '$variable' which is not " +
                        "declared in writes(...). Add writes(\"$variable\") so the agent is " +
                        "instructed to produce it."
                }
            }
        }
        val duplicates = TransitionRuleChecks.duplicateBoundedNamespaces(rules)
        require(duplicates.isEmpty()) {
            "Node '$id': multiple bounded retry rules share the namespace(s) " +
                "${duplicates.joinToString(", ") { "'$it'" }} and would silently share a " +
                "retry counter. Keep a single revise/retry arm per trigger kind on a node."
        }
        TransitionRuleChecks.boundedBeforeExitWarning(rules, id).ifPresent { warning ->
            logger.warning(warning)
        }
    }

    private companion object {
        private val logger =
            java.util.logging.Logger.getLogger(StandardNodeBuilder::class.java.name)
    }
}
