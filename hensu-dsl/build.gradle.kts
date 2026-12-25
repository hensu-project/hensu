plugins {
    kotlin("jvm")
}

val kotlinVersion: String = "2.3.0"

dependencies {
    implementation(project(":hensu-core"))

    // Kotlin stdlib
    implementation(kotlin("stdlib"))
    implementation(kotlin("reflect"))

    // Kotlin Scripting
    implementation("org.jetbrains.kotlin:kotlin-scripting-common:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-scripting-jvm:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-scripting-jvm-host:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-scripting-dependencies:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-script-runtime:$kotlinVersion")

    // Compiler embeddable for script compilation
    implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinVersion")
}

// KotlinScriptParserTest compiles the committed workflows, which live outside this module's source
// tree. They are declared as inputs so that editing one reruns the test.
tasks.test {
    systemProperty("hensu.test.repo-root", rootDir.path)
    listOf("working-dir", "integrations/spring-reference-client/working-dir").forEach { dir ->
        inputs.files(rootProject.fileTree(dir) { include("workflows/**", "prompts/**", "rubrics/**") })
            .withPropertyName("committedWorkflows-$dir")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

// Runs a workflow by name, resolved the same way as in the CLI: <workingDir>/workflows/<workflow>
tasks.register<JavaExec>("runWorkflow") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")

    group = "application"
    description = "Run a workflow from a working directory"
    mainClass.set("io.hensu.dsl.runners.SimpleRunnerKt")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir

    // -PworkingDir=working-dir -Pworkflow=content-pipeline -Pargs="--stub --verbose"
    val workflowDir = project.findProperty("workingDir")?.toString() ?: "working-dir"
    val workflowName = project.findProperty("workflow")?.toString() ?: "georgia-discovery"
    val extraArgs = project.findProperty("args")?.toString()?.split(" ") ?: emptyList()
    args = listOf(workflowDir, workflowName) + extraArgs
}
