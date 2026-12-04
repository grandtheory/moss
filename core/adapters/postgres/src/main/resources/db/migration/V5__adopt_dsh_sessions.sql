-- v9: DSH can keep multiple open sessions per Principal; only Moss-owned
-- sessions keep the old one-open-per-scope invariant.

ALTER TABLE sessions
    ADD COLUMN source TEXT NOT NULL DEFAULT 'MOSS'
        CHECK (source IN ('MOSS', 'DSH'));

DROP INDEX sessions_one_open;

CREATE UNIQUE INDEX sessions_one_open_moss
    ON sessions (tenant_id, principal_id, workspace_id, agent_id)
    WHERE status <> 'ENDED' AND source = 'MOSS';
