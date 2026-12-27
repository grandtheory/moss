CREATE TABLE agent_instances (
    agent_id text PRIMARY KEY,
    agent_type text,
    runtime_ref text,
    display_name text,
    protocol_version text NOT NULL,
    catalog_version text NOT NULL,
    capability_summary jsonb NOT NULL DEFAULT '{}'::jsonb,
    listed boolean NOT NULL DEFAULT false,
    registered_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    revoked_at timestamptz,
    metadata jsonb NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX idx_agent_instances_agent_type ON agent_instances (agent_type);
CREATE INDEX idx_agent_instances_listed ON agent_instances (listed);
CREATE INDEX idx_agent_instances_catalog_version ON agent_instances (catalog_version);

CREATE TABLE agent_relations (
    relation_id text PRIMARY KEY,
    relation_type text NOT NULL CHECK (relation_type IN ('PARENT_OF', 'PEER')),
    from_agent_id text NOT NULL REFERENCES agent_instances (agent_id),
    to_agent_id text NOT NULL REFERENCES agent_instances (agent_id),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'REVOKED')),
    attributes jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CHECK (from_agent_id <> to_agent_id)
);

CREATE UNIQUE INDEX uq_agent_relations_live
    ON agent_relations (relation_type, from_agent_id, to_agent_id)
    WHERE status <> 'REVOKED';
CREATE INDEX idx_agent_relations_from ON agent_relations (from_agent_id);
CREATE INDEX idx_agent_relations_to ON agent_relations (to_agent_id);

CREATE TABLE agent_instance_credentials (
    credential_id text PRIMARY KEY,
    agent_id text NOT NULL REFERENCES agent_instances (agent_id),
    token_hash bytea NOT NULL UNIQUE,
    issued_at timestamptz NOT NULL,
    expires_at timestamptz,
    revoked_at timestamptz,
    last_used_at timestamptz
);

CREATE INDEX idx_agent_instance_credentials_agent_revoked
    ON agent_instance_credentials (agent_id, revoked_at);

CREATE TABLE agent_gateways (
    gateway_id text PRIMARY KEY,
    protocol_version text NOT NULL,
    endpoint text,
    capabilities jsonb NOT NULL DEFAULT '{}'::jsonb,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'DRAINING', 'OFFLINE')),
    registered_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    revoked_at timestamptz,
    metadata jsonb NOT NULL DEFAULT '{}'::jsonb
);

CREATE TABLE agent_connections (
    connection_id text PRIMARY KEY,
    agent_id text NOT NULL REFERENCES agent_instances (agent_id),
    gateway_id text NOT NULL REFERENCES agent_gateways (gateway_id),
    epoch bigint NOT NULL CHECK (epoch > 0),
    state text NOT NULL CHECK (state IN ('CONNECTED', 'DRAINING', 'CLOSED')),
    protocol_version text,
    connected_at timestamptz NOT NULL,
    disconnected_at timestamptz,
    close_reason text
);

CREATE UNIQUE INDEX uq_agent_connections_active
    ON agent_connections (agent_id)
    WHERE state = 'CONNECTED';
CREATE INDEX idx_agent_connections_agent_epoch ON agent_connections (agent_id, epoch DESC);
CREATE INDEX idx_agent_connections_gateway_state ON agent_connections (gateway_id, state);

CREATE TABLE agent_commands (
    command_id text PRIMARY KEY,
    correlation_id text,
    idempotency_key text,
    source_ref text NOT NULL,
    source_agent_id text,
    target_agent_id text NOT NULL REFERENCES agent_instances (agent_id),
    operation text NOT NULL,
    request_hash text,
    status text NOT NULL CHECK (status IN ('ACCEPTED', 'ROUTED', 'ACKED', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
    error_code text,
    result_ref text,
    attempts integer NOT NULL DEFAULT 1,
    connection_id text,
    epoch bigint,
    created_at timestamptz NOT NULL,
    routed_at timestamptz,
    acked_at timestamptz,
    completed_at timestamptz,
    deadline_at timestamptz
);

CREATE UNIQUE INDEX uq_agent_commands_idempotency
    ON agent_commands (source_ref, target_agent_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_agent_commands_correlation ON agent_commands (correlation_id) WHERE correlation_id IS NOT NULL;
CREATE INDEX idx_agent_commands_status_created ON agent_commands (status, created_at);
CREATE INDEX idx_agent_commands_target_created ON agent_commands (target_agent_id, created_at);
CREATE INDEX idx_agent_commands_source_agent_created ON agent_commands (source_agent_id, created_at);

CREATE TABLE agent_audit (
    audit_id bigserial PRIMARY KEY,
    occurred_at timestamptz NOT NULL,
    action text NOT NULL,
    decision text NOT NULL CHECK (decision IN ('ACCEPTED', 'FORWARDED', 'REJECTED')),
    reason text,
    source_ref text,
    agent_id text,
    gateway_id text,
    command_id text,
    correlation_id text,
    source text NOT NULL CHECK (source IN ('API', 'WSS', 'ADMIN', 'SYSTEM')),
    remote_addr text,
    request_id text,
    metadata jsonb NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX idx_agent_audit_occurred ON agent_audit (occurred_at DESC);
CREATE INDEX idx_agent_audit_agent_occurred ON agent_audit (agent_id, occurred_at DESC);
CREATE INDEX idx_agent_audit_source_occurred ON agent_audit (source_ref, occurred_at DESC);
CREATE INDEX idx_agent_audit_correlation ON agent_audit (correlation_id);
