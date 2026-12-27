-- v38: 本地节点入网、Moss 主目录相对项目目录、确认方案与主会话唤醒。
-- 依赖 v37 V13（tasks/sessions.node_id、assignments/reports/session_events 归因）。
-- 兼容预发库里由旧 v38 试运行留下、但 Flyway 历史尚未登记的同一套结构。

CREATE TABLE IF NOT EXISTS nodes (
    node_id          TEXT PRIMARY KEY CHECK (node_id <> ''),
    node_name        TEXT NOT NULL CHECK (node_name <> ''),
    node_token_hash  TEXT NOT NULL UNIQUE CHECK (node_token_hash <> ''),
    agent_version    TEXT NOT NULL CHECK (agent_version <> ''),
    protocol_version TEXT NOT NULL CHECK (protocol_version <> ''),
    dsh_version      TEXT NOT NULL CHECK (dsh_version <> ''),
    moss_home        TEXT NOT NULL CHECK (moss_home LIKE '/%'),
    capabilities     JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at     TIMESTAMPTZ,
    revoked_at       TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS node_bindings (
    node_id      TEXT PRIMARY KEY REFERENCES nodes (node_id),
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    bound_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id)
);
CREATE INDEX IF NOT EXISTS node_bindings_principal_idx
    ON node_bindings (tenant_id, principal_id, bound_at DESC);

CREATE TABLE IF NOT EXISTS node_pairing_codes (
    pairing_id   TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    workspace_id TEXT NOT NULL,
    code_hash    TEXT NOT NULL UNIQUE CHECK (code_hash <> ''),
    expires_at   TIMESTAMPTZ NOT NULL,
    used_at      TIMESTAMPTZ,
    used_node_id TEXT REFERENCES nodes (node_id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id)
);
CREATE INDEX IF NOT EXISTS node_pairing_codes_principal_idx
    ON node_pairing_codes (tenant_id, principal_id, created_at DESC);

CREATE TABLE IF NOT EXISTS principal_node_preferences (
    tenant_id       TEXT NOT NULL,
    principal_id    TEXT NOT NULL,
    default_node_id TEXT NOT NULL CHECK (default_node_id <> ''),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principals (tenant_id, principal_id)
);

ALTER TABLE tasks
    ADD COLUMN IF NOT EXISTS project_dir TEXT;
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'tasks_project_dir_check'
          AND conrelid = 'tasks'::regclass
    ) THEN
        ALTER TABLE tasks
            ADD CONSTRAINT tasks_project_dir_check CHECK (
                (node_id = 'server' AND project_dir IS NULL)
                OR (node_id <> 'server' AND project_dir IS NOT NULL
                    AND project_dir <> '' AND project_dir NOT LIKE '/%')
            );
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS confirmation_proposals (
    proposal_id         TEXT PRIMARY KEY,
    plan_id             TEXT,
    batch_id            TEXT,
    target_index        INTEGER NOT NULL DEFAULT 0 CHECK (target_index >= 0),
    tenant_id           TEXT NOT NULL,
    principal_id        TEXT NOT NULL,
    workspace_id        TEXT NOT NULL,
    main_session_id     TEXT NOT NULL REFERENCES sessions (session_id),
    kind                TEXT NOT NULL CHECK (kind IN ('create_project', 'new_session')),
    status              TEXT NOT NULL CHECK (status IN ('PENDING', 'EXECUTING', 'CONFIRMED', 'CANCELLED', 'EXPIRED')),
    payload             JSONB NOT NULL,
    confirm_token_hash  TEXT,
    expires_at          TIMESTAMPTZ NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmed_at        TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    claim_id            TEXT,
    claimed_by          TEXT,
    lease_until         TIMESTAMPTZ,
    error_code          TEXT,
    error_message       TEXT,
    result              JSONB,
    UNIQUE (plan_id, target_index)
);
CREATE INDEX IF NOT EXISTS confirmation_proposals_session_idx
    ON confirmation_proposals (tenant_id, principal_id, main_session_id, status, created_at);
CREATE INDEX IF NOT EXISTS confirmation_proposals_lease_idx
    ON confirmation_proposals (status, lease_until);

CREATE TABLE IF NOT EXISTS main_wakeups (
    wakeup_id       TEXT PRIMARY KEY,
    tenant_id       TEXT NOT NULL,
    principal_id    TEXT NOT NULL,
    main_session_id TEXT NOT NULL REFERENCES sessions (session_id),
    assignment_id   TEXT NOT NULL REFERENCES assignments (assignment_id),
    report_id       TEXT NOT NULL REFERENCES assignment_reports (report_id),
    status          TEXT NOT NULL CHECK (status IN ('PENDING', 'CLAIMED', 'DELIVERED')),
    attempts        INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    claimed_by      TEXT,
    claim_id        TEXT,
    claimed_at      TIMESTAMPTZ,
    lease_until     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at    TIMESTAMPTZ,
    UNIQUE (assignment_id, report_id)
);
CREATE INDEX IF NOT EXISTS main_wakeups_pending_idx
    ON main_wakeups (tenant_id, principal_id, main_session_id, status, created_at);
