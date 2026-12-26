package io.hensu.relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.relay.RelayProtocol;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;

/// The bearer token the relay presents to the Hensu server.
///
/// The token is read where the operator put it: given as a value, for development, or – in
/// production – as a file, because a file can change under a running relay and an
/// environment variable cannot. A file is read again whenever its modification time
/// changes, so a rotated token (a Kubernetes secret volume, a file an operator replaced) is
/// used on the next request, without a restart. After the server refuses the token, the
/// file is read again on the next request even if its time has not moved – a replacement
/// copied with its old timestamp, or written within the file system's timestamp
/// granularity, still applies.
///
/// Neither form keeps the token from a stdio MCP server: the relay launches those without
/// containment, as its own user, so one can read the token file and the relay's process
/// environment alike. A server that handles untrusted input runs as its own container,
/// reached over Streamable HTTP.
///
/// A file that cannot be read, or holds something an HTTP header cannot carry – two
/// lines, a space, a control character – yields no token and says why, in
/// {@link #unusable}, once per change of the file rather than on every request. A token
/// given as a value is checked the same way when the relay starts.
///
/// The claims are decoded without verifying the signature: the server verifies, and the
/// relay only needs to know its own name (`hensu_relay`, {@value RelayProtocol#DEFAULT_RELAY}
/// without one) and when the token expires (`exp`), to warn before it does and to report
/// not-ready after.
///
/// Without a token the relay sends no `Authorization` header and is the
/// {@value RelayProtocol#DEFAULT_RELAY} relay, which only a server with authentication off
/// accepts.
///
/// @implNote **Thread-safe.** A read swaps one immutable snapshot under a lock; every
///     reader sees a whole token with its own claims. The token never appears in a log
///     line, an exception message or `toString()`.
public final class RelayToken {

    private static final Logger logger = Logger.getLogger(RelayToken.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Snapshot ABSENT =
            new Snapshot(null, null, RelayProtocol.DEFAULT_RELAY, Optional.empty(), null);

    /// One read of the token.
    ///
    /// @param problem why the file yields no usable token, or null when it does
    private record Snapshot(
            String token,
            FileTime modified,
            String relay,
            Optional<Instant> expiresAt,
            String problem) {}

    private final Path file;
    private volatile Snapshot snapshot;
    private volatile boolean rejected;

    private RelayToken(Path file, Snapshot snapshot) {
        this.file = file;
        this.snapshot = snapshot;
    }

    /// A relay with no token.
    ///
    /// @return the absent token, never null
    public static RelayToken none() {
        return new RelayToken(null, ABSENT);
    }

    /// A token given as a value, which never changes.
    ///
    /// @param token the encoded JWT, not null or blank
    /// @return the token, never null
    /// @throws IllegalArgumentException if the token is blank or holds a character an HTTP
    ///     header cannot carry
    public static RelayToken of(String token) {
        Objects.requireNonNull(token, "token must not be null");
        String stripped = token.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("The relay token is blank");
        }
        String malformed = malformed(stripped);
        if (malformed != null) {
            throw new IllegalArgumentException("The relay token " + malformed);
        }
        return new RelayToken(null, decode(stripped, null));
    }

    /// A token read from a file, read again whenever the file changes.
    ///
    /// The file need not exist yet: until it does, the relay sends no token and reports
    /// not-ready.
    ///
    /// @param file the file holding the encoded JWT, not null
    /// @return the token, never null
    public static RelayToken file(Path file) {
        Objects.requireNonNull(file, "file must not be null");
        RelayToken token = new RelayToken(file, ABSENT);
        token.refresh();
        return token;
    }

    /// Returns the token to send now.
    ///
    /// @return the encoded JWT, or empty when the relay has none, never null
    public Optional<String> current() {
        refresh();
        return Optional.ofNullable(snapshot.token());
    }

    /// Reports that the server refused the token, so a token file is read again on the
    /// next request whatever its modification time says.
    public void rejected() {
        if (file != null) {
            rejected = true;
        }
    }

    /// Returns whether the relay was configured with a token at all.
    ///
    /// @return true for a value or a file, false for {@link #none()}
    public boolean configured() {
        return file != null || snapshot.token() != null;
    }

    /// Returns the relay's name, as its token's claim states it.
    ///
    /// @return the `hensu_relay` claim, or {@value RelayProtocol#DEFAULT_RELAY}, never null
    public String relay() {
        refresh();
        return snapshot.relay();
    }

    /// Returns when the token expires.
    ///
    /// @return the `exp` claim, or empty for no token or a token without one, never null
    public Optional<Instant> expiresAt() {
        refresh();
        return snapshot.expiresAt();
    }

    /// Returns why the token cannot be used now, if it cannot.
    ///
    /// @param now the current time, not null
    /// @return the reason, or empty when the token is usable or none was configured
    public Optional<String> unusable(Instant now) {
        refresh();
        Snapshot current = snapshot;
        if (file != null && current.token() == null) {
            return Optional.of(
                    current.problem() != null ? current.problem() : "no relay token in " + file);
        }
        return current.expiresAt()
                .filter(expiry -> !now.isBefore(expiry))
                .map(expiry -> "the relay token expired at " + expiry);
    }

    @Override
    public String toString() {
        return "RelayToken[" + (snapshot.token() == null ? "none" : "redacted") + "]";
    }

    /// Reads the file again when its modification time has changed or the server refused
    /// the token.
    private void refresh() {
        if (file == null) {
            return;
        }
        FileTime modified;
        try {
            modified = Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return; // absent: keep what was read last
        }
        if (!rejected && modified.equals(snapshot.modified())) {
            return;
        }
        synchronized (this) {
            if (!rejected && modified.equals(snapshot.modified())) {
                return;
            }
            rejected = false;
            Snapshot previous = snapshot;
            Snapshot next = read(modified, previous);
            snapshot = next;
            if (!Objects.equals(next.token(), previous.token())
                    || !Objects.equals(next.problem(), previous.problem())) {
                if (next.problem() == null) {
                    logger.info("Read the relay token from " + file);
                } else {
                    logger.warning(next.problem());
                }
            }
        }
    }

    /// One read of the file; a file that cannot be read keeps the token read before it,
    /// which stays good until it expires.
    private Snapshot read(FileTime modified, Snapshot previous) {
        String token;
        try {
            token = Files.readString(file, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            return new Snapshot(
                    previous.token(),
                    modified,
                    previous.relay(),
                    previous.expiresAt(),
                    "Could not read the relay token from "
                            + file
                            + " ("
                            + e.getClass().getSimpleName()
                            + "); the relay's user must be able to read it");
        }
        if (token.isEmpty()) {
            return new Snapshot(
                    null,
                    modified,
                    RelayProtocol.DEFAULT_RELAY,
                    Optional.empty(),
                    "no relay token in " + file);
        }
        String malformed = malformed(token);
        if (malformed != null) {
            return new Snapshot(
                    null,
                    modified,
                    RelayProtocol.DEFAULT_RELAY,
                    Optional.empty(),
                    "the relay token in " + file + " " + malformed);
        }
        return decode(token, modified);
    }

    /// Says why a token cannot go in an `Authorization` header, or null when it can.
    private static String malformed(String token) {
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return "holds a character an HTTP header cannot carry – whitespace, a line"
                        + " break, a control or non-ASCII character; it must be the encoded"
                        + " JWT alone, on one line";
            }
        }
        return null;
    }

    /// Decodes a token's claims; a token that does not decode is still sent, and the
    /// server refuses it with a clearer answer than the relay could give.
    private static Snapshot decode(String token, FileTime modified) {
        String relay = RelayProtocol.DEFAULT_RELAY;
        Optional<Instant> expiresAt = Optional.empty();
        String[] parts = token.split("\\.");
        if (parts.length == 3) {
            try {
                JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
                JsonNode name = claims.path(RelayProtocol.RELAY_CLAIM);
                if (name.isTextual()) {
                    relay = name.asText();
                }
                JsonNode exp = claims.path("exp");
                if (exp.canConvertToLong()) {
                    expiresAt = Optional.of(Instant.ofEpochSecond(exp.asLong()));
                }
            } catch (IOException | IllegalArgumentException e) {
                logger.warning("The relay token is not a readable JWT; its claims are unknown");
            }
        } else {
            logger.warning("The relay token is not a JWT; its claims are unknown");
        }
        return new Snapshot(token, modified, relay, expiresAt, null);
    }
}
