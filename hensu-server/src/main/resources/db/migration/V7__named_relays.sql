-- Named relays (docs/multi-node-execution-protocol.md, section 3.1, invariant S9).
--
-- A tenant may run several relays, each named by its token's hensu_relay claim. Every
-- intent records the relay whose live catalog publishes its tool, and only that relay
-- is offered it. A catalog version is live while a poll has named it within
-- hensu.mcp.relay-liveness, judged by now(); a relay owns the tools of every live
-- version it has, so a rolling update runs two versions side by side.
--
-- V6 and V7 ship in the same release, so the catalog table is replaced outright: it is
-- a cache that every relay republishes on its next poll's 409.

DROP TABLE runtime.mcp_catalogs;

-- One row per published version of a relay's catalog. tools holds the descriptors as
-- published; last_polled_at is refreshed by the polls that name the version (throttled).
CREATE TABLE runtime.mcp_catalogs (
    tenant_id      TEXT        NOT NULL,
    relay          TEXT        NOT NULL,
    version        TEXT        NOT NULL,
    tools          JSONB       NOT NULL,
    published_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_polled_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, relay, version)
);
CREATE INDEX idx_mcp_catalogs_live ON runtime.mcp_catalogs (tenant_id, last_polled_at);

-- One row per tool name of a version: serves ownership at submit, the offer filter and
-- the collision check without unpacking JSON.
CREATE TABLE runtime.mcp_catalog_tools (
    tenant_id TEXT NOT NULL,
    relay     TEXT NOT NULL,
    version   TEXT NOT NULL,
    tool_name TEXT NOT NULL,
    PRIMARY KEY (tenant_id, relay, version, tool_name),
    FOREIGN KEY (tenant_id, relay, version)
        REFERENCES runtime.mcp_catalogs (tenant_id, relay, version) ON DELETE CASCADE
);
CREATE INDEX idx_mcp_catalog_tools_owner ON runtime.mcp_catalog_tools (tenant_id, tool_name);

-- The owning relay, fixed at insert. NULL only for an intent no live catalog published,
-- which is inserted already settled UNAVAILABLE. Every intent before V7 belonged to the
-- single relay V6 knew, which is the default relay.
ALTER TABLE runtime.tool_intents ADD COLUMN relay TEXT;
UPDATE runtime.tool_intents SET relay = 'default';

-- The offer filters PENDING intents of one relay and takes them in id order.
DROP INDEX runtime.idx_tool_intents_pending;
CREATE INDEX idx_tool_intents_pending
    ON runtime.tool_intents (tenant_id, relay, id) WHERE state = 'PENDING';

-- The relay that executed the call, copied from its intent.
ALTER TABLE runtime.tool_audit ADD COLUMN relay TEXT;
