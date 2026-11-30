-- v5: Agent 默认配置与 Session 级模型选择。
-- Provider 目录是部署侧只读配置，不在这里建表。

CREATE TABLE agent_definitions (
    agent_id          TEXT PRIMARY KEY,
    tenant_id         TEXT NOT NULL,
    principal_id      TEXT NOT NULL,
    provider_id       TEXT NOT NULL,
    model_id          TEXT NOT NULL,
    reasoning_effort  TEXT,
    persona_prefix    TEXT NOT NULL DEFAULT '',
    persona_suffix    TEXT NOT NULL DEFAULT '',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT agent_definitions_persona_prefix_len
        CHECK (octet_length(persona_prefix) <= 32768),
    CONSTRAINT agent_definitions_persona_suffix_len
        CHECK (octet_length(persona_suffix) <= 32768),
    FOREIGN KEY (tenant_id, principal_id, agent_id)
        REFERENCES agents (tenant_id, principal_id, agent_id)
);

CREATE TABLE session_model_selections (
    session_id        TEXT PRIMARY KEY REFERENCES sessions (session_id) ON DELETE CASCADE,
    provider_id       TEXT NOT NULL,
    model_id          TEXT NOT NULL,
    reasoning_effort  TEXT,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
