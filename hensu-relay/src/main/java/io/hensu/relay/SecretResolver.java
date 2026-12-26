package io.hensu.relay;

import io.hensu.mcp.BearerCredential;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/// Resolves the credential an MCP server entry names with `auth: {bearer: NAME}`.
///
/// `NAME` is looked up in the relay's environment first, then as a file of that name in
/// the secrets directory – how Kubernetes mounts a secret. A file is read again when its
/// modification time changes, so a rotated secret applies to the next request without a
/// restart; after the MCP server refuses a token (`401`) the file is read again at once,
/// so a rotation that has not reached the modification time yet still takes effect on
/// the one resend the transport allows.
///
/// @implNote **Thread-safe.** Files are cached per name in a concurrent map of
///     immutable entries. No value appears in a log line, an exception message or
///     `toString()`.
public final class SecretResolver {

    private record Entry(String value, FileTime modified) {}

    private final Map<String, String> environment;
    private final Path secretsDir;
    private final Map<String, Entry> files = new ConcurrentHashMap<>();

    /// Creates a resolver.
    ///
    /// @param environment the relay's environment, `System.getenv()` in production, not
    ///     null
    /// @param secretsDir the directory holding one file per secret, or null when the relay
    ///     has none
    public SecretResolver(Map<String, String> environment, Path secretsDir) {
        this.environment = Map.copyOf(Objects.requireNonNull(environment, "environment"));
        this.secretsDir = secretsDir == null ? null : secretsDir.toAbsolutePath().normalize();
    }

    /// Resolves a secret now.
    ///
    /// @param name the name an `auth: {bearer: NAME}` entry gives, not null
    /// @return the value, or empty when neither the environment nor the secrets
    ///     directory holds it, never null
    public Optional<String> resolve(String name) {
        return resolve(name, false);
    }

    /// Returns the credential seam a Streamable HTTP connection reads its token through.
    ///
    /// @param name the name an `auth: {bearer: NAME}` entry gives, not null
    /// @return a credential that resolves `name` on every request, never null
    public BearerCredential credential(String name) {
        Objects.requireNonNull(name, "name must not be null");
        return new BearerCredential() {
            @Override
            public Optional<String> current() {
                return resolve(name, false);
            }

            @Override
            public Optional<String> afterRejection(String rejected) {
                return resolve(name, true).filter(value -> !value.equals(rejected));
            }

            @Override
            public String toString() {
                return "BearerCredential[" + name + ", redacted]";
            }
        };
    }

    private Optional<String> resolve(String name, boolean reread) {
        String fromEnvironment = environment.get(name);
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            return Optional.of(fromEnvironment.strip());
        }
        if (secretsDir == null) {
            return Optional.empty();
        }
        Path file = secretsDir.resolve(name).normalize();
        if (!file.getParent().equals(secretsDir)) {
            // The grammar only admits SCREAMING_SNAKE names, so this cannot happen from a
            // relay.yaml; it keeps a future caller from reading outside the directory.
            return Optional.empty();
        }
        try {
            FileTime modified = Files.getLastModifiedTime(file);
            Entry cached = files.get(name);
            if (reread || cached == null || !cached.modified().equals(modified)) {
                String value = Files.readString(file, StandardCharsets.UTF_8).strip();
                cached = new Entry(value, modified);
                files.put(name, cached);
            }
            return cached.value().isEmpty() ? Optional.empty() : Optional.of(cached.value());
        } catch (IOException e) {
            files.remove(name);
            return Optional.empty();
        }
    }
}
