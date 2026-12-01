-- C2a: 平台授权、跨 Principal/外部审批与工具审计。

CREATE TABLE principal_roles (
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    role         TEXT NOT NULL CHECK (role <> ''),
    status       TEXT NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id, role),
    FOREIGN KEY (tenant_id, principal_id)
        REFERENCES principals (tenant_id, principal_id)
);

CREATE TABLE principal_tool_grants (
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    tool         TEXT NOT NULL CHECK (tool <> ''),
    max_risk     TEXT NOT NULL
        CHECK (max_risk IN ('READ', 'INTERNAL', 'WRITE', 'EXTERNAL', 'IRREVERSIBLE')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id, tool),
    FOREIGN KEY (tenant_id, principal_id)
        REFERENCES principals (tenant_id, principal_id)
);

CREATE TABLE tool_authorizations (
    id                         TEXT PRIMARY KEY,
    tenant_id                  TEXT NOT NULL,
    principal_id               TEXT NOT NULL,
    workspace_id               TEXT NOT NULL,
    agent_id                   TEXT NOT NULL,
    session_id                 TEXT NOT NULL,
    turn_id                    TEXT NOT NULL,
    tool_call_id               TEXT NOT NULL,
    tool                       TEXT NOT NULL,
    scope                      TEXT
        CHECK (scope IS NULL OR scope IN ('SELF', 'CROSS_PRINCIPAL', 'EXTERNAL')),
    risk                       TEXT
        CHECK (risk IS NULL OR risk IN ('READ', 'INTERNAL', 'WRITE', 'EXTERNAL', 'IRREVERSIBLE')),
    path                       TEXT,
    args_digest                TEXT,
    resource_owner_principal_id TEXT,
    resource_kind              TEXT
        CHECK (resource_kind IS NULL OR resource_kind IN ('SESSION', 'WORKSPACE', 'AGENT', 'TENANT')),
    resource_id                TEXT,
    decision                   TEXT NOT NULL CHECK (decision IN ('ALLOW', 'DENY', 'ASK')),
    reason                     TEXT,
    approval_id                TEXT,
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (turn_id, tool_call_id)
);

CREATE INDEX tool_authorizations_principal_idx
    ON tool_authorizations (tenant_id, principal_id, created_at);
CREATE INDEX tool_authorizations_session_idx
    ON tool_authorizations (session_id, turn_id);
CREATE INDEX tool_authorizations_approval_idx
    ON tool_authorizations (approval_id);

CREATE TABLE tool_approvals (
    id                          TEXT PRIMARY KEY,
    authorization_id            TEXT NOT NULL REFERENCES tool_authorizations (id),
    state                       TEXT NOT NULL
        CHECK (state IN ('PENDING', 'APPROVED', 'DENIED', 'EXPIRED', 'CANCELLED')),
    requester_principal_id      TEXT NOT NULL,
    resource_owner_principal_id TEXT,
    approver_principal_id       TEXT NOT NULL,
    expires_at                  TIMESTAMPTZ NOT NULL,
    decided_by                  TEXT,
    decided_at                  TIMESTAMPTZ,
    consumed_at                 TIMESTAMPTZ,
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX tool_approvals_pending_idx
    ON tool_approvals (state, expires_at);
CREATE INDEX tool_approvals_authorization_idx
    ON tool_approvals (authorization_id);

CREATE TABLE tool_dispatches (
    id               TEXT PRIMARY KEY,
    authorization_id TEXT NOT NULL UNIQUE REFERENCES tool_authorizations (id),
    tool_call_id     TEXT NOT NULL,
    dispatched_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
