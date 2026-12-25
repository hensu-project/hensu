package io.hensu.dsl.parsers

import io.hensu.dsl.WorkingDirectory
import io.hensu.dsl.internal.DSLContext
import kotlin.script.experimental.annotations.KotlinScript
import kotlin.script.experimental.api.ScriptAcceptedLocation
import kotlin.script.experimental.api.ScriptCompilationConfiguration
import kotlin.script.experimental.api.acceptedLocations
import kotlin.script.experimental.api.defaultImports
import kotlin.script.experimental.api.ide
import kotlin.script.experimental.api.implicitReceivers
import kotlin.script.experimental.jvm.dependenciesFromClassContext
import kotlin.script.experimental.jvm.jvm

/**
 * Script definition for `*.workflow.kts` files.
 *
 * IntelliJ discovers it from the marker file under `META-INF/kotlin/script/templates/`.
 * [KotlinScriptParser] evaluates scripts with the same [WorkflowScriptCompilationConfiguration], so
 * the runtime and the editor resolve a workflow against the same receiver and the same imports.
 *
 * @see WorkflowScriptCompilationConfiguration for what a script sees
 */
@KotlinScript(
    displayName = "Hensu Workflow",
    fileExtension = WorkingDirectory.WORKFLOW_EXTENSION,
    compilationConfiguration = WorkflowScriptCompilationConfiguration::class,
)
abstract class WorkflowScript

/**
 * Compilation configuration shared by the runtime and the IDE.
 *
 * Supplies [DSLContext] as the implicit receiver, which makes `workflow(...)` callable at the top
 * level of a script, and the imports that cover the DSL surface.
 */
object WorkflowScriptCompilationConfiguration :
    ScriptCompilationConfiguration({
        defaultImports(
            "io.hensu.dsl.builders.*",
            "io.hensu.core.workflow.state.VarType",
            "io.hensu.core.review.ReviewMode",
            "io.hensu.core.execution.result.ExitStatus",
            "io.hensu.core.workflow.node.MergeStrategy",
            "io.hensu.core.execution.parallel.ConsensusStrategy",
            "java.time.Duration",
        )
        implicitReceivers(DSLContext::class)
        jvm { dependenciesFromClassContext(WorkflowScript::class, wholeClasspath = true) }
        ide { acceptedLocations(ScriptAcceptedLocation.Everywhere) }
    }) {
    private fun readResolve(): Any = WorkflowScriptCompilationConfiguration
}
