package io.hensu.dsl.parsers

import io.hensu.core.review.ReviewConfig
import io.hensu.core.review.ReviewMode
import io.hensu.core.rubric.model.ComparisonOperator
import io.hensu.core.rubric.model.ScoreCondition
import io.hensu.core.workflow.node.StandardNode
import io.hensu.core.workflow.transition.AlwaysTransition
import io.hensu.core.workflow.transition.ApprovalTransition
import io.hensu.core.workflow.transition.BoundedTransition
import io.hensu.core.workflow.transition.Condition
import io.hensu.core.workflow.transition.ConditionTransition
import io.hensu.core.workflow.transition.ScoreTransition
import io.hensu.core.workflow.transition.SuccessTransition
import io.hensu.dsl.WorkingDirectory
import io.hensu.dsl.builders.Models
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir

class KotlinScriptParserTest {

    @TempDir lateinit var tempDir: Path

    private var kotlinParser: KotlinScriptParser = KotlinScriptParser()

    @Test
    fun `test Kotlin DSL parser`() {
        // Create working directory structure
        Files.createDirectories(tempDir.resolve("workflows"))
        Files.createDirectories(tempDir.resolve("prompts"))
        Files.createDirectories(tempDir.resolve("rubrics"))

        val kotlinContent =
            """
            workflow("ExampleWorkflow") {
                description = "Example workflow"
                version = "1.0.0"

                agents {
                    agent("reviewer") {
                        role = "Code Reviewer"
                        model = Models.CLAUDE_SONNET_4_5
                        temperature = 0.3
                    }

                    agent("fixer") {
                        role = "Code Fixer"
                        model = Models.GPT_4
                        temperature = 0.7
                    }
                }

                state {
                    input("code",    VarType.STRING)
                    variable("review",  VarType.STRING, "code review findings and suggestions")
                    variable("verdict", VarType.STRING, "final verdict after quality check")
                }

                graph {
                    start at "review"

                    node("review") {
                        agent = "reviewer"
                        prompt = "Review this code: {code}"
                        writes("review")
                        onSuccess goto "quality-check"
                        onFailure retry 2 otherwise "reject"
                        review(ReviewMode.OPTIONAL)
                    }

                    node("quality-check") {
                        agent = "reviewer"
                        prompt = "Check quality of the review: {review}"
                        writes("verdict")
                        onScore {
                            whenScore greaterThanOrEqual 90.0 goto "excellent"
                            whenScore `in` 70.0..89.0 goto "good"
                            whenScore `in` 50.0..69.0 goto "needs-work"
                            whenScore lessThan 50.0 goto "reject"
                        }
                        review {
                            mode = ReviewMode.REQUIRED
                            allowBacktrack = true
                            allowEdit = true
                        }
                    }

                    node("final-check") {
                        agent = "reviewer"
                        prompt = "Final check: {verdict}"
                        writes("verdict")
                        onSuccess goto "approve"
                        review {
                            mode = ReviewMode.REQUIRED
                            allowBacktrack = true
                            allowEdit = false
                        }
                    }

                    end("approve", ExitStatus.SUCCESS)
                    end("excellent", ExitStatus.SUCCESS)
                    end("good", ExitStatus.SUCCESS)
                    end("needs-work")
                    end("reject", ExitStatus.FAILURE)
                }
            }
        """
                .trimIndent()

        val workflowFile = tempDir.resolve("workflows/example.workflow.kts")
        workflowFile.writeText(kotlinContent)

        val workingDir = WorkingDirectory.of(tempDir)
        val graph = kotlinParser.parse(workingDir, "example")

        assertThat(graph.metadata.name).isEqualTo("ExampleWorkflow")
        assertThat(graph.metadata.description).isEqualTo("Example workflow")
        assertThat(graph.startNode).isEqualTo("review")

        assertThat(graph.agents).hasSize(2)
        assertThat(graph.agents).containsKeys("reviewer", "fixer")
        assertThat(graph.agents["reviewer"]?.model).isEqualTo(Models.CLAUDE_SONNET_4_5)

        assertThat(graph.nodes)
            .containsKeys(
                "review",
                "quality-check",
                "final-check",
                "approve",
                "excellent",
                "good",
                "needs-work",
                "reject",
            )

        val reviewNode = graph.nodes["review"] as StandardNode
        assertThat(reviewNode.writes).containsExactly("review")

        // Verify review node transitions: onSuccess → quality-check, onFailure retry 2 → reject
        val successRule = reviewNode.transitionRules.filterIsInstance<SuccessTransition>().single()
        assertThat(successRule.targetNode).isEqualTo("quality-check")

        val boundedRule = reviewNode.transitionRules.filterIsInstance<BoundedTransition>().single()
        assertThat(boundedRule.budget()).isEqualTo(2)
        assertThat(boundedRule.otherwise()).isEqualTo("reject")

        // Verify review node review config: OPTIONAL
        assertThat(reviewNode.reviewConfig)
            .isEqualTo(ReviewConfig(ReviewMode.OPTIONAL, false, false))

        // Verify quality-check node score transitions
        val qualityNode = graph.nodes["quality-check"] as StandardNode
        val scoreRule = qualityNode.transitionRules.filterIsInstance<ScoreTransition>().single()
        val conditions = scoreRule.conditions
        assertThat(conditions).hasSize(4)
        assertThat(conditions[0].operator).isEqualTo(ComparisonOperator.GTE)
        assertThat(conditions[0].targetNode).isEqualTo("excellent")
        assertThat(conditions[3].operator).isEqualTo(ComparisonOperator.LT)
        assertThat(conditions[3].targetNode).isEqualTo("reject")

        // Verify quality-check review config: REQUIRED with backtrack + edit
        assertThat(qualityNode.reviewConfig)
            .isEqualTo(ReviewConfig(ReviewMode.REQUIRED, true, true))

        // Verify final-check review config: REQUIRED with backtrack, no edit
        val finalNode = graph.nodes["final-check"] as StandardNode
        assertThat(finalNode.reviewConfig).isEqualTo(ReviewConfig(ReviewMode.REQUIRED, true, false))

        val schema = graph.stateSchema
        assertThat(schema).isNotNull()
        assertThat(schema.variables.map { it.name() }).containsExactly("code", "review", "verdict")
    }

    @Test
    fun `parser rejects dangling goto node references`() {
        Files.createDirectories(tempDir.resolve("workflows"))
        Files.createDirectories(tempDir.resolve("prompts"))
        Files.createDirectories(tempDir.resolve("rubrics"))

        val brokenContent =
            """
            workflow("BrokenRefs") {
                description = "Has dangling goto"
                version = "1.0.0"

                agents {
                    agent("worker") {
                        role = "Worker"
                        model = Models.GPT_4
                        temperature = 0.5
                    }
                }

                state {
                    variable("output", VarType.STRING, "result")
                }

                graph {
                    start at "step-one"

                    node("step-one") {
                        agent = "worker"
                        prompt = "Do work"
                        writes("output")
                        onSuccess goto "nonexistent-node"
                    }

                    end("done", ExitStatus.SUCCESS)
                }
            }
        """
                .trimIndent()

        val workflowFile = tempDir.resolve("workflows/broken.workflow.kts")
        workflowFile.writeText(brokenContent)

        val workingDir = WorkingDirectory.of(tempDir)

        assertThatThrownBy { kotlinParser.parse(workingDir, "broken") }
            .isInstanceOf(IllegalStateException::class.java)
            .hasRootCauseMessage(
                "Workflow 'brokenrefs' has schema violations:\n" +
                    "Node 'step-one' has transition to 'nonexistent-node' which does not exist in the workflow"
            )
    }

    @Test
    fun `with feedback marks exactly the annotated edge on every transition kind`() {
        Files.createDirectories(tempDir.resolve("workflows"))
        Files.createDirectories(tempDir.resolve("prompts"))
        Files.createDirectories(tempDir.resolve("rubrics"))

        // The prompt mentions the clause to prove script text is never rewritten.
        val content =
            """
            workflow("FeedbackEdges") {
                agents {
                    agent("worker") {
                        role = "Worker"
                        model = Models.GPT_4
                    }
                }

                state {
                    variable("draft", VarType.STRING, "the draft")
                    variable("status", VarType.STRING, "the status")
                }

                graph {
                    start at "write"

                    node("write") {
                        agent = "worker"
                        prompt = "onSuccess goto x withFeedback, or with feedback"
                        writes("draft")
                        onScore {
                            whenScore lessThan 70.0 goto "write" with feedback
                            whenScore greaterThan 90.0 goto "done"
                            otherwise goto "review" with feedback
                        }
                        onSuccess goto "review" with feedback
                    }

                    node("review") {
                        agent = "worker"
                        prompt = "Review {draft}"
                        writes("status")
                        onCondition("status") {
                            whenValue equalTo "partial" goto
                                "write" with feedback
                            whenValue equalTo "complete" goto "done"
                            otherwise goto "triage" with feedback
                        }
                    }

                    node("triage") {
                        agent = "worker"
                        prompt = "Triage {draft}"
                        onApproval goto "done" with feedback
                        onRejection revise "write" with feedback retry 3 otherwise "failed" with feedback
                    }

                    node("unmarked") {
                        agent = "worker"
                        prompt = "Triage {draft}"
                        onApproval goto "done"
                        onRejection revise "write" with feedback retry 3 otherwise "failed"
                    }

                    end("done", ExitStatus.SUCCESS)
                    end("failed", ExitStatus.FAILURE)
                }
            }
            """
                .trimIndent()

        val workflow = kotlinParser.parse(content, WorkingDirectory.of(tempDir))
        fun rulesOf(id: String) = (workflow.nodes[id] as StandardNode).transitionRules

        assertThat((workflow.nodes["write"] as StandardNode).prompt)
            .isEqualTo("onSuccess goto x withFeedback, or with feedback")

        assertThat(rulesOf("write"))
            .containsExactly(
                ScoreTransition(
                    listOf(ScoreCondition(ComparisonOperator.GT, 90.0, null, "done")),
                    false,
                ),
                ScoreTransition(
                    listOf(ScoreCondition(ComparisonOperator.LT, 70.0, null, "write")),
                    true,
                ),
                AlwaysTransition("review", true),
                SuccessTransition("review", true),
            )
        assertThat(rulesOf("review"))
            .containsExactly(
                ConditionTransition("status", Condition.Equals("partial"), "write", true),
                ConditionTransition("status", Condition.Equals("complete"), "done", false),
                AlwaysTransition("triage", true),
            )
        assertThat(rulesOf("triage"))
            .containsExactly(
                ApprovalTransition(true, "done", true),
                BoundedTransition(ApprovalTransition(false, "write"), "approval", 3, "failed", true),
            )
        assertThat(rulesOf("unmarked"))
            .containsExactly(
                ApprovalTransition(true, "done", false),
                BoundedTransition(
                    ApprovalTransition(false, "write"),
                    "approval",
                    3,
                    "failed",
                    false,
                ),
            )
    }

    @Test
    fun `workflow wrapped in a function is rejected with a hint`() {
        val wrapped =
            """
            fun wrapped() = workflow("Wrapped") {
                graph {
                    start at "done"
                    end("done")
                }
            }
            """
                .trimIndent()

        assertThatThrownBy { kotlinParser.parse(wrapped, WorkingDirectory.of(tempDir)) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("at the top level, not inside a function")
    }

    @Test
    fun `IDE discovery marker names the script definition`() {
        // IntelliJ finds the definition only through this resource, so renaming or moving the class
        // without the marker would break editor support with no compile error.
        val marker = "META-INF/kotlin/script/templates/${WorkflowScript::class.java.name}.classname"

        assertThat(javaClass.classLoader.getResource(marker)).isNotNull()
    }

    /** What each committed negative fixture must be refused for, keyed by its workflow name. */
    private val invalidWorkflowRefusals =
        mapOf(
            "invalid/invalid-approval-arms.workflow.kts" to
                "declares an approval arm but no 'onRejection' transition",
            "invalid/invalid-capability-gap-writes.workflow.kts" to
                "Node 'announce': writes field '_capability_gaps' is written by the engine",
            "invalid/invalid-reserved-condition.workflow.kts" to
                "onCondition(\"approved\"): 'approved' is a reserved engine variable",
            "invalid/invalid-reserved-writes.workflow.kts" to
                "Node 'assess': writes field 'approved' is a reserved engine variable",
            "invalid/invalid-subworkflow-gap-writes.workflow.kts" to
                "subWorkflow('delegate'): writes field '_capability_gaps' is written by the engine",
        )

    @TestFactory
    fun `committed workflows compile`(): List<DynamicTest> {
        val roots =
            listOf("working-dir", "integrations/spring-reference-client/working-dir").map {
                Path.of(System.getProperty("hensu.test.repo-root"), it)
            }
        return roots.flatMap { root ->
            val workingDir = WorkingDirectory.of(root)
            val names =
                Files.walk(workingDir.workflowsDir).use { files ->
                    files
                        .filter { it.toString().endsWith(WorkingDirectory.WORKFLOW_EXTENSION) }
                        .map { workingDir.workflowsDir.relativize(it).toString() }
                        .sorted()
                        .toList()
                }
            assertThat(names).isNotEmpty()
            names.map { name ->
                DynamicTest.dynamicTest(name) {
                    if (name.startsWith("invalid/")) {
                        // The cause is asserted because every exception a script throws surfaces
                        // as "Script execution error", including ones unrelated to the fixture.
                        val refusal = invalidWorkflowRefusals[name]
                        assertThat(refusal)
                            .describedAs("expected refusal of %s in invalidWorkflowRefusals", name)
                            .isNotNull()
                        assertThatThrownBy { kotlinParser.parse(workingDir, name) }
                            .hasMessage("Script execution error")
                            .cause()
                            .hasMessageContaining(refusal)
                    } else {
                        assertThat(kotlinParser.parse(workingDir, name).nodes).isNotEmpty()
                    }
                }
            }
        }
    }
}
