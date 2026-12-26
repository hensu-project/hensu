package io.hensu.mcp;

import java.util.List;
import java.util.Map;

/// Interface for MCP server connections.
///
/// Provides methods to interact with an MCP server including:
/// - Listing available tools
/// - Calling tools with arguments
/// - Managing connection lifecycle
///
/// Two transports implement this interface, and which ones a runtime uses is a
/// property of the runtime rather than of the protocol:
///
/// - **stdio** – a server process the runtime launched
/// - **Streamable HTTP** – a remote endpoint the runtime dials out to
///
/// Every runtime that is an MCP client uses these transports. The server
/// implements none: it holds no MCP client, and the tenant's relay pulls its
/// tool calls instead (Decision 3). It shares only the descriptor types declared
/// here.
///
/// Each runtime owns its own lifetime policy; this interface only describes
/// what a live connection can do.
///
/// @see McpResultRenderer for turning a response into an agent-readable result
public interface McpConnection {

    /// Lists all tools available on the MCP server.
    ///
    /// @return list of tool descriptors, never null
    /// @throws McpException if the operation fails
    List<McpToolDescriptor> listTools() throws McpException;

    /// Calls a tool with the given arguments.
    ///
    /// ### Contracts
    /// - **Precondition**: a control already cancelled sends nothing and fails
    ///   with {@link McpException.Delivery#NOT_SENT}
    /// - **Postcondition**: a control cancelled while the call runs ends it
    ///   promptly with an {@link McpException} classified
    ///   {@link McpException.Delivery#MAYBE_DELIVERED}
    ///
    /// @param toolName the name of the tool to call, not null
    /// @param arguments the tool arguments, not null (may be empty) – the agent
    ///     loop and the action handler both normalize an absent argument object to
    ///     an empty map before a connection is reached
    /// @param control the caller's cancellation handle and `_meta`, not null;
    ///     {@link CallControl#none()} for a caller with neither
    /// @return the tool result as a map
    /// @throws McpException if the tool call fails or is cancelled; its
    ///     {@link McpException#delivery()} says whether the server can have acted
    Map<String, Object> callTool(
            String toolName, Map<String, Object> arguments, CallControl control)
            throws McpException;

    /// Returns the endpoint handle this connection is bound to.
    ///
    /// The shape is transport-specific and is a URL for only one of them:
    /// `stdio:command`, an `https://` URL, or `sse://clientId`.
    ///
    /// @return the endpoint handle, never null
    String getEndpoint();

    /// Returns whether this connection is still valid.
    ///
    /// @return true if connected and usable
    boolean isConnected();

    /// Closes this connection and releases resources.
    void close();

    /// Returns why tools this server knows of are missing from its catalog.
    ///
    /// A connection may leave a tool out for a reason only it can see – a
    /// definition the transport's own rules refuse, or a server that declined to
    /// list anything. The runtime that adopted the connection decides where an
    /// operator reads these; the CLI, whose console log is off, prints them
    /// beside the run's other tool-source notices.
    ///
    /// @return the reasons, in the order they were found, never null (empty by default)
    default List<String> catalogNotices() {
        return List.of();
    }

    /// Returns who is on the other end, for an operator about to approve a call.
    ///
    /// A transport that learns the server's own name during its handshake
    /// answers with that; one that learns nothing names the endpoint instead.
    ///
    /// @return the server's announced name, or a transport-specific fallback,
    ///     never null
    default String serverInfo() {
        return getEndpoint();
    }

    /// Registers what to run when the server announces that its tool list changed.
    ///
    /// The announcement is the MCP notification `notifications/tools/list_changed`.
    /// It reaches a client only over a channel that carries server-to-client messages
    /// and only from a server that advertises `tools.listChanged`, so a caller that
    /// keeps a catalog must still rebuild it on its own schedule; the listener only
    /// makes a change visible sooner. A transport that cannot receive the
    /// notification ignores the registration.
    ///
    /// @apiNote The listener runs on the transport's reader thread and must return
    ///     quickly – signal another thread rather than call the server from it, or
    ///     the response the call waits for is never read.
    /// @param listener what to run on each announcement, not null; replaces any
    ///     listener registered before
    default void onToolsChanged(Runnable listener) {
        // A transport without a server-to-client channel never hears the notification.
    }

    /// Descriptor for an MCP tool.
    ///
    /// @param name the tool name
    /// @param description human-readable description
    /// @param inputSchema JSON schema for input parameters
    record McpToolDescriptor(String name, String description, Map<String, Object> inputSchema) {}
}
