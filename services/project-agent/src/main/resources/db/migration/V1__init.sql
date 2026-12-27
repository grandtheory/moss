-- v3: identity, ownership and session binding.
-- Conversation content and DSH events stay in DSH JSONL, not here.

CREATE TABLE tenants (
    tenant_id  TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    status     TEXT NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE principals (
    principal_id      TEXT PRIMARY KEY,
    tenant_id         TEXT NOT NULL REFERENCES tenants (tenant_id),
    kind              TEXT NOT NULL CHECK (kind IN ('HUMAN', 'AGENT')),
    owner_principal_id TEXT,
    display_name      TEXT NOT NULL,
    os_uid            INTEGER NOT NULL UNIQUE CHECK (os_uid > 0),
    status            TEXT NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT principals_kind_owner CHECK (
        (kind = 'HUMAN' AND owner_principal_id IS NULL)
        OR (kind = 'AGENT' AND owner_principal_id IS NOT NULL)
    ),
    UNIQUE (tenant_id, principal_id),
    FOREIGN KEY (tenant_id, owner_principal_id)
        REFERENCES principals (tenant_id, principal_id)
);

CREATE TABLE principal_identities (
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    provider      TEXT NOT NULL CHECK (provider <> ''),
    external_id   TEXT NOT NULL CHECK (external_id <> ''),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, provider, external_id),
    FOREIGN KEY (tenant_id, principal_id)
        REFERENCES principals (tenant_id, principal_id)
);

CREATE INDEX principal_identities_principal_idx
    ON principal_identities (tenant_id, principal_id);

CREATE TABLE workspaces (
    workspace_id  TEXT PRIMARY KEY,
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    relative_path TEXT NOT NULL,
    status        TEXT NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, principal_id),
    UNIQUE (tenant_id, principal_id, workspace_id),
    FOREIGN KEY (tenant_id, principal_id)
        REFERENCES principals (tenant_id, principal_id)
);

CREATE TABLE agents (
    agent_id      TEXT PRIMARY KEY,
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    kind          TEXT NOT NULL CHECK (kind IN ('MAIN', 'SUB')),
    display_name  TEXT NOT NULL,
    status        TEXT NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, principal_id, agent_id),
    FOREIGN KEY (tenant_id, principal_id)
        REFERENCES principals (tenant_id, principal_id)
);

CREATE UNIQUE INDEX agents_one_main
    ON agents (tenant_id, principal_id) WHERE kind = 'MAIN';

CREATE INDEX agents_principal_idx ON agents (tenant_id, principal_id);

CREATE TABLE sessions (
    session_id     TEXT PRIMARY KEY,
    tenant_id      TEXT NOT NULL,
    principal_id   TEXT NOT NULL,
    workspace_id   TEXT NOT NULL,
    agent_id       TEXT NOT NULL,
    status         TEXT NOT NULL CHECK (status IN ('ACTIVE', 'IDLE', 'ENDED')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_active_at TIMESTAMPTZ NOT NULL,
    ended_at       TIMESTAMPTZ,
    CONSTRAINT sessions_ended_at CHECK ((status = 'ENDED') = (ended_at IS NOT NULL)),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id),
    FOREIGN KEY (tenant_id, principal_id, agent_id)
        REFERENCES agents (tenant_id, principal_id, agent_id)
);

CREATE UNIQUE INDEX sessions_one_open
    ON sessions (tenant_id, principal_id, workspace_id, agent_id)
    WHERE status <> 'ENDED';

CREATE INDEX sessions_principal_activity
    ON sessions (tenant_id, principal_id, last_active_at DESC);

CREATE SEQUENCE principal_uid_seq START WITH 30000;
