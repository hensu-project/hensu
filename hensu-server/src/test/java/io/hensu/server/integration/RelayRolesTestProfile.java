package io.hensu.server.integration;

import java.util.Map;

/// The in-memory profile with the production permission policies: `/api/*` requires the
/// `hensu-api` role and `/mcp/*` the `hensu-relay` role, as a token's `groups` claim grants
/// them. Identities come from `@TestSecurity`.
public class RelayRolesTestProfile extends InMemoryTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> config = super.getConfigOverrides();
        // The profiled keys too: a `%inmem.` value outranks a plain one of any source.
        for (String prefix : new String[] {"", "%inmem."}) {
            config.put(prefix + "quarkus.http.auth.permission.api.policy", "api");
            config.put(prefix + "quarkus.http.auth.permission.mcp.policy", "relay");
        }
        return config;
    }
}
