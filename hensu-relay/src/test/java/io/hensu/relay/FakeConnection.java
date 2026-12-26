package io.hensu.relay;

import io.hensu.mcp.CallControl;
import io.hensu.mcp.McpConnection;
import io.hensu.mcp.McpException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/// An MCP server in memory, for tests that are about the relay and not the transport.
final class FakeConnection implements McpConnection {

    /// What one `tools/call` does.
    @FunctionalInterface
    interface Behaviour {
        Map<String, Object> call(String tool, Map<String, Object> arguments, CallControl control);
    }

    record Call(String tool, Map<String, Object> arguments, Map<String, Object> meta) {}

    private volatile List<McpToolDescriptor> tools;
    private volatile Runnable toolsChanged = () -> {};
    private volatile Behaviour behaviour;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger cancellationsSeen = new AtomicInteger();
    private volatile boolean closed;
    private volatile McpException listingFailure;
    private volatile RuntimeException listingBug;

    FakeConnection(List<String> tools, Behaviour behaviour) {
        this.tools = describe(tools);
        this.behaviour = behaviour;
    }

    private static List<McpToolDescriptor> describe(List<String> tools) {
        return tools.stream()
                .map(
                        name ->
                                new McpToolDescriptor(
                                        name,
                                        "Tool " + name,
                                        Map.of("type", "object", "properties", Map.of())))
                .toList();
    }

    /// Changes the listed tools and announces it, as `notifications/tools/list_changed`.
    void announce(List<String> next) {
        this.tools = describe(next);
        toolsChanged.run();
    }

    static Behaviour answering(String text) {
        return (_, _, _) ->
                Map.of("content", List.of(Map.of("type", "text", "text", text)), "isError", false);
    }

    /// Runs until the caller cancels, then fails the way a transport does: the request
    /// was sent, so it may have run.
    @SuppressWarnings("BusyWait")
    Behaviour blockingUntilCancelled() {
        return (_, _, control) -> {
            // The flag is the only signal a connection outside io.hensu.mcp can watch: the
            // hook real transports are woken through, CallControl.bind, is package-private,
            // and the relay cancels through the control alone, never by interrupting.
            while (!control.isCancelled()) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            cancellationsSeen.incrementAndGet();
            throw new McpException(
                    "cancelled by the caller", McpException.Delivery.MAYBE_DELIVERED);
        };
    }

    /// Makes every `tools/list` fail.
    FakeConnection failingToList(McpException failure) {
        this.listingFailure = failure;
        return this;
    }

    /// Makes the next `tools/list` throw what no MCP transport should – a bug.
    FakeConnection throwingOnceOnList(RuntimeException bug) {
        this.listingBug = bug;
        return this;
    }

    void behave(Behaviour next) {
        this.behaviour = next;
    }

    List<Call> calls() {
        return List.copyOf(calls);
    }

    int cancellationsSeen() {
        return cancellationsSeen.get();
    }

    boolean closed() {
        return closed;
    }

    @Override
    public List<McpToolDescriptor> listTools() {
        RuntimeException bug = listingBug;
        if (bug != null) {
            listingBug = null;
            throw bug;
        }
        if (listingFailure != null) {
            throw listingFailure;
        }
        return tools;
    }

    @Override
    public Map<String, Object> callTool(
            String toolName, Map<String, Object> arguments, CallControl control) {
        calls.add(new Call(toolName, arguments, control.meta()));
        return behaviour.call(toolName, arguments, control);
    }

    @Override
    public void onToolsChanged(Runnable listener) {
        this.toolsChanged = listener;
    }

    @Override
    public String getEndpoint() {
        return "fake:";
    }

    @Override
    public boolean isConnected() {
        return !closed;
    }

    @Override
    public void close() {
        closed = true;
    }
}
