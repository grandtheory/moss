-- v34: Host dispose turns live sessions DORMANT (still resumable), not ENDED.
ALTER TABLE sessions DROP CONSTRAINT IF EXISTS sessions_status_check;
ALTER TABLE sessions
    ADD CONSTRAINT sessions_status_check
    CHECK (status IN ('ACTIVE', 'IDLE', 'DORMANT', 'ENDED'));
