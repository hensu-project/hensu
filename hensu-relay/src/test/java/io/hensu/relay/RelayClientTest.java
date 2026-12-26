package io.hensu.relay;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.relay.ScriptedServer.Kind;
import io.hensu.relay.ScriptedServer.Reply;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class RelayClientTest {

    private ScriptedServer server;
    private RelayClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = ScriptedServer.start();
        RelaySettings settings =
                new RelaySettings(
                        server.uri(),
                        "0.1.0",
                        "instance-1",
                        1,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(2),
                        8,
                        Duration.ofMinutes(5),
                        Duration.ofDays(7),
                        false);
        client =
                new RelayClient(
                        settings,
                        RelayToken.none(),
                        HttpClient.newHttpClient(),
                        new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    void shouldStripLineBreaksFromAnUnexpectedAnswerBeforeItReachesALogLine() {
        // A misrouted ingress answers with its own multi-line page; the excerpt is logged,
        // and a line break in it would split the entry or forge one.
        server.script(
                Kind.ACK,
                Reply.json(404, "<html>\r\n<body>404 Not Found</body>\n</html>\nforged line"));

        RelayAnswer.Ack answer =
                client.ack(new Task("token-1", "exec-1/n1#0", "lookup", Map.of(), 10_000));

        assertThat(answer)
                .isInstanceOfSatisfying(
                        RelayAnswer.Rejected.class,
                        rejected -> {
                            assertThat(rejected.status()).isEqualTo(404);
                            assertThat(rejected.detail())
                                    .doesNotContain("\r", "\n")
                                    .contains("404 Not Found", "forged line");
                        });
    }
}
