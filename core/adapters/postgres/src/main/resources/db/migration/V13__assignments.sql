-- v37: A2A Task 风格 Assignment 账本（单节点 server）。
-- 只存控制事实与摘要引用；聊天内容仍在节点 DSH JSONL。

CREATE TABLE assignments (
    assignment_id          TEXT PRIMARY KEY,
    tenant_id              TEXT NOT NULL,
    principal_id           TEXT NOT NULL,
    workspace_id           TEXT NOT NULL,
    node_id                TEXT NOT NULL DEFAULT 'server' CHECK (node_id <> ''),
    dispatcher_session_id  TEXT NOT NULL,
    target_session_id      TEXT NOT NULL,
    request_id             TEXT NOT NULL CHECK (request_id <> ''),
    mode                   TEXT NOT NULL CHECK (mode IN ('continue', 'spawn')),
    title                  TEXT,
    brief_message_id       TEXT,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    cancel_requested_at    TIMESTAMPTZ,
    cancelled_at           TIMESTAMPTZ,
    cancel_reason          TEXT,
    UNIQUE (tenant_id, principal_id, request_id),
    FOREIGN KEY (tenant_id, principal_id, workspace_id)
        REFERENCES workspaces (tenant_id, principal_id, workspace_id),
    FOREIGN KEY (dispatcher_session_id) REFERENCES sessions (session_id),
    FOREIGN KEY (target_session_id) REFERENCES sessions (session_id),
    CHECK (cancelled_at IS NULL OR cancel_reason IS NOT NULL)
);

CREATE INDEX assignments_target_idx
    ON assignments (tenant_id, principal_id, target_session_id, created_at DESC);
CREATE INDEX assignments_dispatcher_idx
    ON assignments (tenant_id, principal_id, dispatcher_session_id, created_at DESC);
CREATE INDEX assignments_workspace_idx
    ON assignments (tenant_id, principal_id, workspace_id, created_at DESC);

CREATE TABLE assignment_deliveries (
    delivery_id        TEXT PRIMARY KEY,
    assignment_id      TEXT NOT NULL REFERENCES assignments (assignment_id),
    node_id            TEXT NOT NULL CHECK (node_id <> ''),
    attempt_no         INTEGER NOT NULL CHECK (attempt_no > 0),
    lease_id           TEXT,
    dispatched_at      TIMESTAMPTZ,
    acked_at           TIMESTAMPTZ,
    lease_expires_at   TIMESTAMPTZ,
    failed_at          TIMESTAMPTZ,
    failure_code       TEXT,
    reconciled_at      TIMESTAMPTZ,
    UNIQUE (assignment_id, attempt_no),
    CHECK (acked_at IS NULL OR dispatched_at IS NOT NULL),
    CHECK (failed_at IS NULL OR failure_code IS NOT NULL)
);

CREATE INDEX assignment_deliveries_assignment_idx
    ON assignment_deliveries (assignment_id, attempt_no);

CREATE TABLE assignment_reports (
    report_id          TEXT PRIMARY KEY,
    assignment_id      TEXT NOT NULL REFERENCES assignments (assignment_id),
    kind               TEXT NOT NULL
        CHECK (kind IN ('progress', 'waiting', 'ready', 'blocked', 'failed', 'dropped')),
    summary            TEXT NOT NULL CHECK (summary <> ''),
    artifact_refs      JSONB NOT NULL DEFAULT '[]'::jsonb,
    reported_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    source_session_id  TEXT NOT NULL REFERENCES sessions (session_id),
    source_turn_id     TEXT,
    message_id         TEXT NOT NULL CHECK (message_id <> ''),
    UNIQUE (assignment_id, message_id)
);

CREATE INDEX assignment_reports_assignment_idx
    ON assignment_reports (assignment_id, reported_at DESC, report_id);

ALTER TABLE attention_items
    ADD COLUMN assignment_id TEXT REFERENCES assignments (assignment_id);

CREATE INDEX attention_assignment_idx
    ON attention_items (assignment_id, state, created_at DESC);

ALTER TABLE tasks
    ADD COLUMN node_id TEXT NOT NULL DEFAULT 'server' CHECK (node_id <> '');

ALTER TABLE sessions
    ADD COLUMN node_id TEXT NOT NULL DEFAULT 'server' CHECK (node_id <> '');

ALTER TABLE session_events
    ADD COLUMN assignment_id TEXT REFERENCES assignments (assignment_id),
    ADD COLUMN source TEXT NOT NULL DEFAULT 'SYSTEM'
        CHECK (source IN ('HUMAN', 'MAIN_ASSIGNMENT', 'CHILD_REPORT', 'SYSTEM')),
    ADD COLUMN message_id TEXT;

CREATE INDEX session_events_assignment_idx
    ON session_events (assignment_id, seq);
