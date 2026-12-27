-- v14: personal workbench. MainSession, Task folders, Attention, ResultPack,
-- append-only session events.

CREATE TABLE tasks (
    task_id       TEXT PRIMARY KEY,
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    workspace_id  TEXT NOT NULL,
    title         TEXT NOT NULL CHECK (title <> ''),
    goal          TEXT,
    acceptance    TEXT,
    status        TEXT NOT NULL
        CHECK (status IN ('INBOX', 'ACTIVE', 'WAITING', 'DONE', 'ARCHIVED')),
    relative_path TEXT NOT NULL CHECK (relative_path <> ''),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    archived_at   TIMESTAMPTZ,
    UNIQUE (tenant_id, principal_id, task_id),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id)
);

CREATE INDEX tasks_principal_status_idx
    ON tasks (tenant_id, principal_id, status, updated_at DESC);

ALTER TABLE sessions
    ADD COLUMN role TEXT NOT NULL DEFAULT 'WORKER'
        CHECK (role IN ('MAIN', 'WORKER')),
    ADD COLUMN task_id TEXT,
    ADD COLUMN parent_session_id TEXT REFERENCES sessions (session_id),
    ADD COLUMN subagent_label TEXT;

ALTER TABLE sessions
    ADD CONSTRAINT sessions_task_fk
        FOREIGN KEY (task_id) REFERENCES tasks (task_id);

DROP INDEX sessions_one_open_moss;

CREATE UNIQUE INDEX sessions_one_open_main
    ON sessions (tenant_id, principal_id)
    WHERE role = 'MAIN' AND status <> 'ENDED';

CREATE UNIQUE INDEX sessions_one_open_entry
    ON sessions (tenant_id, principal_id, workspace_id, agent_id)
    WHERE status <> 'ENDED' AND source = 'MOSS'
      AND role = 'WORKER' AND task_id IS NULL;

CREATE INDEX sessions_task_idx
    ON sessions (tenant_id, principal_id, task_id, last_active_at DESC);
CREATE INDEX sessions_parent_idx
    ON sessions (parent_session_id);

-- 现有 root Session 里，每个 Principal 最早的一条回填为 MAIN。
WITH first_root AS (
    SELECT DISTINCT ON (tenant_id, principal_id) session_id
    FROM sessions
    WHERE status <> 'ENDED' AND parent_session_id IS NULL
    ORDER BY tenant_id, principal_id, created_at
)
UPDATE sessions s
SET role = 'MAIN'
FROM first_root f
WHERE s.session_id = f.session_id;

CREATE TABLE attention_items (
    attention_id TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    task_id      TEXT,
    session_id   TEXT,
    kind         TEXT NOT NULL
        CHECK (kind IN ('APPROVAL', 'CLARIFICATION', 'REVIEW', 'BLOCKED')),
    state        TEXT NOT NULL
        CHECK (state IN ('OPEN', 'RESOLVED', 'EXPIRED', 'CANCELLED')),
    title        TEXT NOT NULL CHECK (title <> ''),
    body         TEXT,
    evidence     JSONB NOT NULL DEFAULT 'null'::jsonb,
    actions      JSONB NOT NULL DEFAULT '[]'::jsonb,
    dedupe_key   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at  TIMESTAMPTZ,
    resolved_by  TEXT,
    UNIQUE (tenant_id, principal_id, dedupe_key),
    FOREIGN KEY (task_id) REFERENCES tasks (task_id),
    FOREIGN KEY (session_id) REFERENCES sessions (session_id)
);

CREATE INDEX attention_open_idx
    ON attention_items (tenant_id, principal_id, state, created_at DESC);
CREATE INDEX attention_task_idx
    ON attention_items (task_id, state, created_at DESC);

CREATE TABLE result_packs (
    result_id     TEXT PRIMARY KEY,
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    task_id       TEXT NOT NULL REFERENCES tasks (task_id),
    session_id    TEXT NOT NULL REFERENCES sessions (session_id),
    summary       TEXT NOT NULL CHECK (summary <> ''),
    artifacts     JSONB NOT NULL DEFAULT '[]'::jsonb,
    evidence      JSONB NOT NULL DEFAULT '[]'::jsonb,
    open_questions JSONB NOT NULL DEFAULT '[]'::jsonb,
    next_steps    JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (session_id)
);

CREATE INDEX result_packs_task_idx
    ON result_packs (task_id, created_at DESC);

CREATE TABLE session_events (
    seq          BIGSERIAL PRIMARY KEY,
    event_id     TEXT NOT NULL UNIQUE,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    task_id      TEXT,
    session_id   TEXT NOT NULL,
    type         TEXT NOT NULL CHECK (type <> ''),
    payload      JSONB NOT NULL DEFAULT '{}'::jsonb,
    occurred_at  TIMESTAMPTZ NOT NULL,
    recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX session_events_principal_idx
    ON session_events (tenant_id, principal_id, seq DESC);
CREATE INDEX session_events_session_idx
    ON session_events (session_id, seq);
