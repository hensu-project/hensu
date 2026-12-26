package io.hensu.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.tool.ToolCallResult;
import io.hensu.core.tool.ToolCallStatus;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/// Renders an MCP `tools/call` response into the text an agent reads.
///
/// The MCP wire result is a map whose `content` entry holds an ordered array of
/// typed blocks. Handing that map to the model directly would put a Java
/// `Map.toString` – braces, equals signs, identity hashes – into the context
/// window, so this renderer flattens it into prose the model can act on and
/// maps the protocol's `isError` flag onto the engine's outcome vocabulary.
///
/// ### Rendering Rules
/// - `text` blocks contribute their text, in array order, one per line.
/// - Every other block type renders as a short typed placeholder naming the
///   block and whatever locates it – a URI, or a media type – because the
///   bytes themselves are of no use inside a text completion.
/// - A payload that is not shaped like a content-block list falls back to
///   canonical JSON, which at least stays machine-readable.
///
/// ### Runtime Neutrality
/// Both runtimes render the same way: the server's tool calls are pulled and
/// answered by the tenant's relay and the CLI calls tools over stdio or
/// Streamable HTTP, but an agent must not be able to tell which transport
/// produced a result.
///
/// ### Why `isError` Becomes `FAILURE`
/// In the protocol, `isError: true` is a *tool-level* error – "no such file, try
/// another path" – reported so the model can adapt, and it is deliberately
/// distinct from a transport or protocol fault. This renderer collapses both
/// onto {@link ToolCallStatus#FAILURE} anyway, and that is the intended reading
/// today rather than an oversight: {@link ToolCallStatus} has no constant for
/// "the tool answered negatively", and adding one is a change to a vocabulary
/// every provider shares, not a change to MCP rendering. The consequence is
/// real and worth naming: the agent loop cannot tell a tool that answered
/// negatively from one that could not be reached. Whether the vocabulary should
/// grow a constant is an open design question about `ToolCallStatus` itself,
/// to be settled there rather than in this renderer.
///
/// ### Input Required
/// A server on revision 2026-07-28 may answer `tools/call` with an
/// `InputRequiredResult` – `resultType: "input_required"`, the questions it needs
/// answered in `inputRequests`, and an opaque `requestState` to echo on a retry –
/// instead of a result. Neither runtime can answer it yet, so it is a
/// {@link ToolCallStatus#FAILURE} naming what the server asked for, never an empty
/// success. `requestState` is the server's own, integrity-protected and
/// secret-shaped, and is never rendered.
///
/// @see ToolCallResult for the result this feeds
public final class McpResultRenderer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String CONTENT_KEY = "content";
    private static final String IS_ERROR_KEY = "isError";
    private static final String TYPE_KEY = "type";
    private static final String TEXT_TYPE = "text";
    private static final String RESULT_TYPE_KEY = "resultType";
    private static final String COMPLETE = "complete";
    private static final String INPUT_REQUESTS_KEY = "inputRequests";

    private McpResultRenderer() {
        // Utility class
    }

    /// Converts an MCP `tools/call` response into a tool call result.
    ///
    /// A response carrying `isError: true` becomes {@link ToolCallStatus#FAILURE}
    /// with the rendered text as the error message, so the agent sees what went
    /// wrong rather than an empty failure.
    ///
    /// @param toolName the tool that was invoked, not null
    /// @param response the parsed MCP response, may be null
    /// @return the result, never null
    public static ToolCallResult toResult(String toolName, Map<String, Object> response) {
        if (isInputRequired(response)) {
            return ToolCallResult.of(
                    toolName,
                    ToolCallStatus.FAILURE,
                    null,
                    inputRequired(toolName, response),
                    null);
        }
        String rendered = render(response);
        return isError(response)
                ? ToolCallResult.of(toolName, ToolCallStatus.FAILURE, null, rendered, null)
                : ToolCallResult.success(toolName, rendered);
    }

    /// Renders the response content as agent-readable text.
    ///
    /// @param response the parsed MCP response, may be null
    /// @return the rendered text, never null (empty when there is no content)
    public static String render(Map<String, Object> response) {
        if (response == null || response.isEmpty()) {
            return "";
        }

        Object content = response.get(CONTENT_KEY);
        if (!(content instanceof List<?> blocks)) {
            return toJson(response);
        }

        StringJoiner joiner = new StringJoiner("\n");
        for (Object block : blocks) {
            if (block instanceof Map<?, ?> blockMap) {
                joiner.add(renderBlock(blockMap));
            } else {
                joiner.add(String.valueOf(block));
            }
        }
        return joiner.toString();
    }

    /// Returns whether the response asks for more input instead of answering.
    ///
    /// Any `resultType` other than `complete` is such an answer; a response without
    /// one is complete, as an earlier-protocol server's always is.
    ///
    /// @param response the parsed MCP response, may be null
    /// @return true if the response is not a complete result
    public static boolean isInputRequired(Map<String, Object> response) {
        return response != null
                && response.get(RESULT_TYPE_KEY) instanceof String type
                && !COMPLETE.equals(type);
    }

    /// Says what the server asked for, leaving its `requestState` out.
    private static String inputRequired(String toolName, Map<String, Object> response) {
        String preface =
                "MCP tool '"
                        + toolName
                        + "' did not answer: the server returned resultType \""
                        + response.get(RESULT_TYPE_KEY)
                        + "\", asking for more input, and this client cannot supply it yet"
                        + " (multi-round-trip requests are not supported).";
        Object requests = response.get(INPUT_REQUESTS_KEY);
        if (requests instanceof Map<?, ?> asked && !asked.isEmpty()) {
            return preface + " The server asked for: " + toJson(asked);
        }
        return preface + " The server asked to be called again with its request state.";
    }

    /// Returns whether the response reports a tool-side error.
    ///
    /// @param response the parsed MCP response, may be null
    /// @return true if the response sets `isError` to true
    public static boolean isError(Map<String, Object> response) {
        return response != null && Boolean.TRUE.equals(response.get(IS_ERROR_KEY));
    }

    private static String renderBlock(Map<?, ?> block) {
        String type = asString(block.get(TYPE_KEY));

        if (TEXT_TYPE.equals(type)) {
            return asString(block.get(TEXT_TYPE));
        }

        // Non-text blocks carry bytes or references that a text completion cannot
        // consume. Name the block and whatever locates it, and drop the payload.
        String label = type.isEmpty() ? "unknown" : type;
        String locator = locate(block);
        return locator.isEmpty() ? "[" + label + "]" : "[" + label + ": " + locator + "]";
    }

    private static String locate(Map<?, ?> block) {
        String uri = asString(block.get("uri"));
        String mimeType = asString(block.get("mimeType"));

        if (block.get("resource") instanceof Map<?, ?> resource) {
            uri = uri.isEmpty() ? asString(resource.get("uri")) : uri;
            mimeType = mimeType.isEmpty() ? asString(resource.get("mimeType")) : mimeType;
        }

        if (!uri.isEmpty() && !mimeType.isEmpty()) {
            return uri + " (" + mimeType + ")";
        }
        return uri.isEmpty() ? mimeType : uri;
    }

    private static String asString(Object value) {
        return value != null ? value.toString() : "";
    }

    private static String toJson(Map<?, ?> response) {
        try {
            return MAPPER.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            // Unreachable for a JSON-derived map, but a rendered result must never
            // be the reason a tool call fails.
            return String.valueOf(response);
        }
    }
}
