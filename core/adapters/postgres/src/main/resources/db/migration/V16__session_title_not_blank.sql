-- v38: 会话标题约束（v44 V14 已增加 sessions.title 列）。
UPDATE sessions SET title = NULL WHERE title IS NOT NULL AND btrim(title) = '';
ALTER TABLE sessions
    ADD CONSTRAINT sessions_title_not_blank CHECK (title IS NULL OR title <> '');
