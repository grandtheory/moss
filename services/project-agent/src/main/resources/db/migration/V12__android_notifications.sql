-- v35: Android TWA 会话完成通知（配对、设备、事件、投递）。
CREATE TABLE notification_pairings (
    pairing_id   TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    code_hash    TEXT NOT NULL UNIQUE CHECK (length(code_hash) = 64),
    status       TEXT NOT NULL CHECK (status IN ('PENDING', 'PAIRED', 'DENIED', 'EXPIRED')),
    device_id    TEXT,
    created_at   TIMESTAMPTZ NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ
);
CREATE INDEX notification_pairings_principal_idx
    ON notification_pairings (tenant_id, principal_id, created_at DESC);

CREATE TABLE notification_devices (
    device_id              TEXT PRIMARY KEY,
    tenant_id              TEXT NOT NULL,
    principal_id           TEXT NOT NULL,
    name                   TEXT NOT NULL CHECK (name <> ''),
    token_hash             TEXT NOT NULL UNIQUE CHECK (length(token_hash) = 64),
    notifications_enabled  BOOLEAN NOT NULL DEFAULT TRUE,
    last_seen_at           TIMESTAMPTZ,
    last_disconnected_at   TIMESTAMPTZ,
    created_at             TIMESTAMPTZ NOT NULL
);
CREATE INDEX notification_devices_principal_idx
    ON notification_devices (tenant_id, principal_id, created_at);

CREATE TABLE notification_events (
    event_id     TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    source_key   TEXT NOT NULL CHECK (source_key <> ''),
    kind         TEXT NOT NULL CHECK (kind IN ('MAIN_COMPLETED', 'PROJECT_COMPLETED', 'TEST')),
    title        TEXT NOT NULL CHECK (title <> ''),
    body         TEXT NOT NULL CHECK (body <> ''),
    target_type  TEXT NOT NULL CHECK (target_type IN ('MAIN', 'PROJECT')),
    session_id   TEXT,
    task_id      TEXT,
    created_at   TIMESTAMPTZ NOT NULL,
    UNIQUE (tenant_id, principal_id, source_key)
);
CREATE INDEX notification_events_created_idx ON notification_events (created_at);

CREATE TABLE notification_deliveries (
    event_id   TEXT NOT NULL REFERENCES notification_events (event_id) ON DELETE CASCADE,
    device_id  TEXT NOT NULL REFERENCES notification_devices (device_id) ON DELETE CASCADE,
    state      TEXT NOT NULL CHECK (state IN ('PENDING', 'SENT', 'ACKED', 'SKIPPED')),
    reason     TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    sent_at    TIMESTAMPTZ,
    acked_at   TIMESTAMPTZ,
    PRIMARY KEY (event_id, device_id)
);
CREATE INDEX notification_deliveries_device_idx
    ON notification_deliveries (device_id, state, event_id);
