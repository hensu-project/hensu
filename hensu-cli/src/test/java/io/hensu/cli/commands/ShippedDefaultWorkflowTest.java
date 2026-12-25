package io.hensu.cli.commands;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.dsl.WorkingDirectory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;

// `hensu.workflow.file` is resolved under workflows/ like the command-line argument. The shipped
// value was once a path from the repository root, so every command run without a workflow name
// failed with "Workflow not found".
class ShippedDefaultWorkflowTest {

    @Test
    void shippedDefaultNamesACommittedWorkflow() throws Exception {
        Properties shipped = new Properties();
        Path root = repositoryRoot();
        try (InputStream in =
                Files.newInputStream(
                        root.resolve("hensu-cli/src/main/resources/application.properties"))) {
            shipped.load(in);
        }

        Path resolved =
                WorkingDirectory.of(root.resolve("working-dir"))
                        .resolveWorkflow(shipped.getProperty("hensu.workflow.file"));

        assertThat(resolved).isRegularFile();
    }

    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null
                && !Files.isRegularFile(candidate.resolve("settings.gradle.kts"))) {
            candidate = candidate.getParent();
        }
        assertThat(candidate).describedAs("repository root").isNotNull();
        return candidate;
    }
}
