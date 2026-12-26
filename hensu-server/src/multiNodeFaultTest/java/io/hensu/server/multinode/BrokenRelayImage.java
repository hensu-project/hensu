package io.hensu.server.multinode;

import java.nio.file.Files;
import java.nio.file.Path;
import org.testcontainers.images.builder.ImageFromDockerfile;

/// Builds the image of `BrokenRelay`, a relay that runs calls before acknowledging them.
///
/// The relay is a source set of its own, `src/brokenRelay`, compiled against the JDK and
/// Jackson alone, so a misbehaving relay exists nowhere a supported relay is built. The
/// build's `brokenRelayDist` lays out its classes and jars, which are copied into a plain
/// JRE image.
final class BrokenRelayImage {

    private static final String MAIN = "io.hensu.server.multinode.brokenrelay.BrokenRelay";

    private BrokenRelayImage() {}

    /// Returns the relay's image, built when first used.
    ///
    /// @param dist the `brokenRelayDist` output, holding `classes/` and `lib/`, not null
    /// @return the image build, never null
    /// @throws IllegalStateException if `dist` holds no relay build
    static ImageFromDockerfile build(Path dist) {
        if (!Files.isDirectory(dist.resolve("classes"))) {
            throw new IllegalStateException(
                    "No BrokenRelay build at " + dist + "; run :hensu-server:brokenRelayDist");
        }
        return new ImageFromDockerfile("hensu-fault-test-broken-relay", false)
                .withFileFromPath("relay", dist)
                .withDockerfileFromBuilder(
                        builder ->
                                builder.from("eclipse-temurin:25-jre")
                                        .copy("relay", "/relay")
                                        .entryPoint(
                                                "java",
                                                "--enable-preview",
                                                "-cp",
                                                "/relay/classes:/relay/lib/*",
                                                MAIN)
                                        .build());
    }
}
