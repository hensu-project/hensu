package io.hensu.cli.commands;

import io.hensu.cli.visualizer.WorkflowVisualizer;
import io.hensu.core.workflow.Workflow;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import picocli.CommandLine;

/// CLI command for rendering workflow graphs in various formats.
///
/// Supports multiple output formats for different use cases:
/// - `text` - ASCII art with ANSI colors for terminal display
/// - `mermaid` - Mermaid diagram syntax for documentation
///
/// ### Usage
/// ```bash
/// hensu visualize [-d <working-dir>] [--format text|mermaid] [--no-color] <workflow-name>
/// ```
///
/// @see io.hensu.cli.visualizer.WorkflowVisualizer
/// @see io.hensu.cli.visualizer.TextVisualizationFormat
/// @see io.hensu.cli.visualizer.MermaidVisualizationFormat
@CommandLine.Command(name = "visualize", description = "Visualize workflow graph")
class WorkflowVisualizeCommand extends WorkflowCommand {

    @CommandLine.Parameters(
            index = "0",
            description = "Workflow name (from workflows/ directory)",
            arity = "0..1")
    private String workflowName;

    @CommandLine.Option(
            names = "--format",
            defaultValue = "text",
            description = "Output format: text, mermaid")
    private String format;

    @CommandLine.Option(
            names = {"--with"},
            description =
                    """
                            Sub-workflow to load alongside the root \
                            (repeatable, resolved from working-dir/workflows/, .workflow.kts optional)""")
    private List<String> withNames = List.of();

    @Inject WorkflowVisualizer visualizer;

    @Override
    protected void execute() {
        try {
            Workflow workflow = getWorkflow(workflowName, withNames);
            Map<String, Workflow> subMap =
                    loadedSubWorkflows.stream().collect(Collectors.toMap(Workflow::getId, w -> w));
            String output = visualizer.visualize(workflow, subMap, format);
            System.out.println(output);
        } catch (Exception e) {
            System.err.println(" [FAIL] Visualization failed: " + e.getMessage());
            fail();
        }
    }
}
