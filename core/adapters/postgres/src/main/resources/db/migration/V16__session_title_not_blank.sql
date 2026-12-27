-- v48: 会话标题约束 + 本地会话归档事实（服务器会话归档仍由服务器 DSH workspace registry 持有）。
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS archived_at TIMESTAMPTZ;
UPDATE sessions SET title = NULL WHERE title IS NOT NULL AND btrim(title) = '';
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'sessions_title_not_blank'
          AND conrelid = 'sessions'::regclass
    ) THEN
        ALTER TABLE sessions
            ADD CONSTRAINT sessions_title_not_blank CHECK (title IS NULL OR title <> '');
    END IF;
END $$;
