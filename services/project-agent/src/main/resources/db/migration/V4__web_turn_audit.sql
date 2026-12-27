-- v9 Web: one audit row per DSH turn; message bodies stay in the DSH session log.

CREATE TABLE web_turns (
    turn_id       TEXT PRIMARY KEY,
    session_id    TEXT NOT NULL REFERENCES sessions (session_id),
    tenant_id     TEXT NOT NULL,
    principal_id  TEXT NOT NULL,
    workspace_id  TEXT NOT NULL,
    agent_id      TEXT NOT NULL,
    dsh_turn      BIGINT NOT NULL CHECK (dsh_turn > 0),
    status        TEXT NOT NULL CHECK (status <> ''),
    authorized_at TIMESTAMPTZ NOT NULL,
    ended_at      TIMESTAMPTZ,
    UNIQUE (session_id, dsh_turn)
);

CREATE INDEX web_turns_principal_idx
    ON web_turns (tenant_id, principal_id, authorized_at DESC);
CREATE INDEX web_turns_session_idx
    ON web_turns (session_id, dsh_turn);
