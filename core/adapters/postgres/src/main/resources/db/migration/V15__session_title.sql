-- v38: 本地会话标题由节点 DSH 的 session/title 事件同步到 Portal。
ALTER TABLE sessions
    ADD COLUMN title TEXT;
ALTER TABLE sessions
    ADD CONSTRAINT sessions_title_not_blank CHECK (title IS NULL OR title <> '');
