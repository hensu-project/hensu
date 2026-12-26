package io.hensu.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class SseFramesTest {

    private final List<String> heard = new CopyOnWriteArrayList<>();

    @Test
    void shouldSkipNotificationsAndAnswersToOtherRequests() {
        String stream =
                """
                : keep-alive

                event: message
                data: {"jsonrpc":"2.0","method":"notifications/progress","params":{}}

                data: {"jsonrpc":"2.0","id":"6","result":{"other":true}}

                id: 17
                data: {"jsonrpc":"2.0","id":"7","result":{"mine":true}}

                """;

        assertThat(read(stream)).contains("\"mine\":true");
        assertThat(heard).singleElement().asString().contains("notifications/progress");
    }

    /// A server that needs input answers with an InputRequiredResult and sends nothing
    /// after it; waiting for a "complete" that never comes reported a healthy stream as
    /// truncated.
    @Test
    void shouldReturnAnInputRequiredResultAsTheAnswer() {
        String stream =
                """
                data: {"jsonrpc":"2.0","id":"7","result":{"resultType":"input_required","requestState":"s"}}

                """;

        assertThat(read(stream)).contains("input_required");
    }

    /// The response stream is the only channel a Streamable HTTP server has to say its
    /// tool list changed; dropping the notification left the catalog stale until the
    /// next periodic rebuild.
    @Test
    void shouldHandAChangedToolListToTheCallerBeforeTheAnswer() {
        String stream =
                """
                data: {"jsonrpc":"2.0","method":"notifications/tools/list_changed"}

                data: {"jsonrpc":"2.0","id":"7","result":{}}

                """;

        assertThat(read(stream)).contains("\"id\":\"7\"");
        assertThat(heard).singleElement().asString().contains("tools/list_changed");
    }

    @Test
    void shouldJoinDataLinesRemovingOnlyTheSeparatingSpace() {
        String stream =
                """
                data: {"jsonrpc":"2.0",
                data:   "id":"7","result":{}}

                """;

        assertThat(read(stream)).isEqualTo("{\"jsonrpc\":\"2.0\",\n  \"id\":\"7\",\"result\":{}}");
    }

    @Test
    void shouldWaitPastAPartialResultForTheCompleteOne() {
        String stream =
                """
                data: {"jsonrpc":"2.0","id":"7","result":{"resultType":"partial"}}

                data: {"jsonrpc":"2.0","id":"7","result":{"resultType":"complete","n":2}}

                """;

        assertThat(read(stream)).contains("\"n\":2");
    }

    @Test
    void shouldFailAnAnswerThatNeverCompleted() {
        String stream =
                """
                data: {"jsonrpc":"2.0","id":"7","result":{"resultType":"partial"}}

                """;

        assertThatThrownBy(() -> read(stream))
                .isInstanceOf(McpException.class)
                .hasMessageContaining("before the result was complete");
    }

    @Test
    void shouldLeaveAStreamWithNoAnswerToTheCaller() {
        String stream =
                """
                data: {"jsonrpc":"2.0","id":"6","result":{}}

                """;

        assertThat(read(stream)).isEmpty();
    }

    private String read(String stream) {
        return SseFrames.read(body(stream), "7", "acme", heard::add);
    }

    private static InputStream body(String stream) {
        return new ByteArrayInputStream(stream.getBytes(StandardCharsets.UTF_8));
    }
}
