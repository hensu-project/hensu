package io.hensu.dsl.parsers

import io.hensu.core.workflow.Workflow
import io.hensu.dsl.WorkingDirectory
import io.hensu.dsl.internal.DSLContext
import kotlin.script.experimental.api.EvaluationResult
import kotlin.script.experimental.api.ResultValue
import kotlin.script.experimental.api.ResultWithDiagnostics
import kotlin.script.experimental.api.ScriptDiagnostic
import kotlin.script.experimental.api.ScriptEvaluationConfiguration
import kotlin.script.experimental.api.SourceCode
import kotlin.script.experimental.api.implicitReceivers
import kotlin.script.experimental.host.toScriptSource
import kotlin.script.experimental.jvmhost.BasicJvmScriptingHost

/**
 * Parser for Kotlin DSL workflow scripts.
 *
 * Compiles and evaluates `.workflow.kts` files into [Workflow] instances. A script is compiled
 * exactly as written, against the configuration that the IDE also uses.
 *
 * Thread-safety: This class is thread-safe. Every parse evaluates in its own [DSLContext].
 *
 * Example:
 * ```kotlin
 * val parser = KotlinScriptParser()
 * val workingDir = WorkingDirectory.of("working-dir")
 * val workflow = parser.parse(workingDir, "my-workflow")
 * ```
 *
 * @see WorkingDirectory for directory structure requirements
 * @see WorkflowScriptCompilationConfiguration for the receiver and imports a script sees
 */
class KotlinScriptParser {

    /**
     * Parses a workflow by name from a working directory.
     *
     * Resolves the workflow file from `workingDirectory/workflows/` and compiles it.
     *
     * @param workingDirectory the structured working directory, not null
     * @param workflowName name of the workflow (with or without the .workflow.kts extension), not
     *   null
     * @return parsed [Workflow] instance, never null
     * @throws IllegalArgumentException if the workflow file does not exist
     * @throws IllegalStateException if compilation or evaluation fails, or the script defines no
     *   workflow
     */
    fun parse(workingDirectory: WorkingDirectory, workflowName: String): Workflow =
        evaluate(
            workingDirectory.resolveWorkflow(workflowName).toFile().toScriptSource(),
            workingDirectory,
        )

    /**
     * Parses workflow script content with a specified working directory.
     *
     * @param scriptContent the Kotlin script source code, not null
     * @param workingDirectory base directory for prompt and rubric resolution, not null
     * @return parsed [Workflow] instance, never null
     * @throws IllegalStateException if compilation or evaluation fails, or the script defines no
     *   workflow
     */
    fun parse(scriptContent: String, workingDirectory: WorkingDirectory): Workflow =
        evaluate(
            scriptContent.toScriptSource("script.${WorkingDirectory.WORKFLOW_EXTENSION}"),
            workingDirectory,
        )

    private fun evaluate(script: SourceCode, workingDirectory: WorkingDirectory): Workflow {
        val context = DSLContext(workingDirectory)
        // The configuration is passed directly rather than through `evalWithTemplate`, which loads
        // the definition class by name from the class loader of the Kotlin scripting jars. In
        // `quarkusDev` that loader cannot see application classes.
        val result =
            BasicJvmScriptingHost()
                .eval(
                    script,
                    WorkflowScriptCompilationConfiguration,
                    ScriptEvaluationConfiguration { implicitReceivers(context) },
                )
        throwOnFailure(result)
        return context.buildWorkflow()
    }

    private fun throwOnFailure(result: ResultWithDiagnostics<EvaluationResult>) {
        when (result) {
            is ResultWithDiagnostics.Success -> {
                val returnValue = result.value.returnValue
                if (returnValue is ResultValue.Error) {
                    throw IllegalStateException("Script execution error", returnValue.error)
                }
            }
            is ResultWithDiagnostics.Failure -> {
                val errorMessages =
                    result.reports
                        .filter { it.severity == ScriptDiagnostic.Severity.ERROR }
                        .joinToString("\n") { report ->
                            buildString {
                                append("${report.severity}: ${report.message}")
                                report.location?.let { loc ->
                                    append(" at line ${loc.start.line}, column ${loc.start.col}")
                                }
                            }
                        }
                throw IllegalStateException("Failed to parse Kotlin DSL:\n$errorMessages")
            }
        }
    }
}
