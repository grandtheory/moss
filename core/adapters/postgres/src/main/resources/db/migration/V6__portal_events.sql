-- v10 portal: append-only login/logout/host-lifecycle audit.

CREATE TABLE portal_events (
    id           TEXT PRIMARY KEY,
    tenant_id    TEXT NOT NULL,
    principal_id TEXT,
    provider     TEXT NOT NULL,
    subject      TEXT,
    event        TEXT NOT NULL CHECK (event <> ''),
    detail       TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX portal_events_principal_idx
    ON portal_events (tenant_id, principal_id, created_at DESC);
CREATE INDEX portal_events_event_idx
    ON portal_events (event, created_at DESC);
