package io.hensu.server.integration;

import static io.restassured.RestAssured.given;

import io.hensu.mcp.relay.RelayProtocol;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.util.List;
import org.eclipse.microprofile.config.ConfigProvider;

/// Requests as a relay of the server's own release sends them.
final class RelayRequests {

    private RelayRequests() {}

    /// Starts a relay request carrying the server's version and an instance id.
    static RequestSpecification relay() {
        return given().header(RelayProtocol.VERSION_HEADER, serverVersion())
                .header(RelayProtocol.INSTANCE_HEADER, "test-instance");
    }

    /// Returns the server's release, `quarkus.application.version`.
    static String serverVersion() {
        return ConfigProvider.getConfig().getValue("quarkus.application.version", String.class);
    }

    /// Publishes a catalog version listing the tools, expecting `204`.
    static void publish(String version, List<String> tools) {
        relay().contentType(ContentType.JSON)
                .body(catalog(version, tools))
                .put(RelayProtocol.CATALOG_PATH)
                .then()
                .statusCode(204);
    }

    /// Builds a publish body whose tools take one string argument, `path`.
    static String catalog(String version, List<String> tools) {
        StringBuilder json = new StringBuilder("{\"version\":\"" + version + "\",\"tools\":[");
        for (int i = 0; i < tools.size(); i++) {
            json.append(i > 0 ? "," : "")
                    .append("{\"name\":\"")
                    .append(tools.get(i))
                    .append("\",\"description\":\"test\",\"inputSchema\":{\"type\":\"object\",")
                    .append("\"properties\":{\"path\":{\"type\":\"string\"}}}}");
        }
        return json.append("]}").toString();
    }
}
