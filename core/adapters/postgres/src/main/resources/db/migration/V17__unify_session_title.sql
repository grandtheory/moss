-- 会话显示名统一到 title：把旧 subagent_label 回填为 title 后移除重复列。
-- 可重复执行：列不存在时直接跳过。
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name = 'sessions'
          AND column_name = 'subagent_label'
    ) THEN
        EXECUTE 'UPDATE sessions
                 SET title = subagent_label
                 WHERE title IS NULL
                   AND subagent_label IS NOT NULL
                   AND btrim(subagent_label) <> ''''';
        EXECUTE 'ALTER TABLE sessions DROP COLUMN subagent_label';
    END IF;
END $$;
