-- v44: 会话标题与已读游标（Project Agent session.rename / session.markRead）。
-- 只在既有 sessions 表做加法列，不新增表/索引。

ALTER TABLE sessions
    ADD COLUMN title TEXT,
    ADD COLUMN last_read_seq BIGINT NOT NULL DEFAULT 0;

ALTER TABLE sessions
    ADD CONSTRAINT sessions_last_read_seq_non_negative CHECK (last_read_seq >= 0);
