package io.hensu.relay;

import java.io.IOException;
import java.net.URI;

/// Lets tests in other packages start a {@link ScriptedServer} with its default answers.
public final class ScriptedServerAccess implements AutoCloseable {

    private final ScriptedServer server;

    private ScriptedServerAccess(ScriptedServer server) {
        this.server = server;
    }

    public static ScriptedServerAccess start() throws IOException {
        return new ScriptedServerAccess(ScriptedServer.start());
    }

    public URI uri() {
        return server.uri();
    }

    @Override
    public void close() {
        server.close();
    }
}
