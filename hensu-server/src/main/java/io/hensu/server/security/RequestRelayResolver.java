package io.hensu.server.security;

import io.hensu.mcp.relay.RelayProtocol;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.json.JsonString;
import jakarta.ws.rs.ForbiddenException;
import org.eclipse.microprofile.jwt.JsonWebToken;

/// Resolves the relay name of the current request from its token.
///
/// The name is the `hensu_relay` claim, and {@value RelayProtocol#DEFAULT_RELAY} when the
/// token carries none, so a relay token minted before relays had names keeps working. No
/// request field names a relay: identity comes from the credential, as the tenant does
/// ({@link RequestTenantResolver}), so one relay's token cannot publish under another
/// relay's name, take its offers or complete its calls. A reserved name such as `managed`
/// is therefore reachable only with a token minted for it.
///
/// Without a token – the `inmem` profile, where authentication is off – the relay is the
/// default one.
@RequestScoped
public class RequestRelayResolver {

    @Inject JsonWebToken jwt;

    /// Returns the relay name of the current request.
    ///
    /// @return the name, matching {@link RelayProtocol#RELAY_NAME}, never null
    /// @throws ForbiddenException if the token names a relay outside the name pattern
    public String relay() {
        Object claim = jwt == null ? null : jwt.getClaim(RelayProtocol.RELAY_CLAIM);
        String name =
                switch (claim) {
                    case null -> null;
                    case JsonString json -> json.getString();
                    default -> claim.toString();
                };
        if (name == null) {
            return RelayProtocol.DEFAULT_RELAY;
        }
        if (!RelayProtocol.RELAY_NAME.matcher(name).matches()) {
            throw new ForbiddenException("The token names no valid relay");
        }
        return name;
    }
}
