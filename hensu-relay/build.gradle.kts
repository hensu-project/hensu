import io.quarkus.gradle.tasks.QuarkusDev

plugins {
    id("io.quarkus") version "3.35.2"
}

// Quarkus dev mode forks its own JVM — pass Java 24+ args via the QuarkusDev task API
tasks.named<QuarkusDev>("quarkusDev") {
    openJavaLang.set(true)
    jvmArguments.add("--enable-native-access=ALL-UNNAMED")
    jvmArguments.add("--enable-preview")
}

dependencies {
    implementation(platform("io.quarkus.platform:quarkus-bom:3.35.2"))

    // The MCP client, the mcp.yaml grammar and the relay protocol's constants. The relay
    // engine depends on nothing else; the Quarkus layer below only wires and observes it.
    implementation(project(":hensu-mcp"))

    implementation("io.quarkus:quarkus-arc")
    // Readiness and liveness probes for the orchestrator that runs the relay
    implementation("io.quarkus:quarkus-smallrye-health")
    // Calls, polls, catalog and token-expiry metrics
    implementation("io.quarkus:quarkus-micrometer-registry-prometheus")
    // Build-time only: `-Dquarkus.container-image.build=true` builds the JVM image
    implementation("io.quarkus:quarkus-container-image-docker")

    testImplementation("io.quarkus:quarkus-junit5")
    testImplementation(testFixtures(project(":hensu-mcp")))
}

// ========== End to end ==========
//
// A real server in the `inmem` profile, run as a process from this build's server, the
// relay engine, and the reference `everything` MCP server reached over Streamable HTTP and
// over stdio; a workflow whose agent calls one tool of each must complete. It needs Docker
// and the network to build the `everything` image, so it is not part of `check`.
//
//   ./gradlew :hensu-relay:relayEndToEndTest
val relayEndToEndTest: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

configurations[relayEndToEndTest.implementationConfigurationName]
    .extendsFrom(configurations.implementation.get())
configurations[relayEndToEndTest.runtimeOnlyConfigurationName]
    .extendsFrom(configurations.runtimeOnly.get())

dependencies {
    "relayEndToEndTestImplementation"("org.junit.jupiter:junit-jupiter")
    "relayEndToEndTestImplementation"("org.assertj:assertj-core:3.27.7")
    "relayEndToEndTestImplementation"("org.testcontainers:testcontainers")
    "relayEndToEndTestRuntimeOnly"("org.junit.platform:junit-platform-launcher")
}

tasks.register<Test>("relayEndToEndTest") {
    description = "Runs a workflow on a real server whose tools a relay serves over HTTP and stdio."
    group = "verification"
    testClassesDirs = relayEndToEndTest.output.classesDirs
    classpath = relayEndToEndTest.runtimeClasspath
    useJUnitPlatform()
    jvmArgs("--enable-preview", "--enable-native-access=ALL-UNNAMED")
    dependsOn(":hensu-server:quarkusBuild")
    systemProperty(
        "relayEndToEnd.serverDir",
        project(":hensu-server").layout.buildDirectory.dir("quarkus-app").get().asFile.absolutePath,
    )
    systemProperty(
        "relayEndToEnd.everythingContext",
        rootProject.layout.projectDirectory
            .dir("hensu-mcp/src/mcpRevisionTest/docker/everything").asFile.absolutePath,
    )
    systemProperty("relayEndToEnd.version", project.version.toString())
    systemProperty(
        "relayEndToEnd.reportDir",
        layout.buildDirectory.dir("relay-end-to-end").get().asFile.absolutePath,
    )
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
