-- v25: Principal 提示词偏好 + Task 项目提示词
--
-- 1. principal_prompt_preferences 一行一个 Principal；没有行 = 全部内置默认。
-- 2. tasks 增加 instructions；NULL = 未填写。
-- 3. 只加表/列，不回填；v24 的项目保持 NULL。

CREATE TABLE principal_prompt_preferences (
    tenant_id       TEXT NOT NULL,
    principal_id    TEXT NOT NULL,
    response_style  TEXT NOT NULL CHECK (response_style IN ('CONCISE', 'STANDARD', 'DETAILED')),
    language        TEXT NOT NULL CHECK (language IN ('FOLLOW', 'ZH', 'EN')),
    formatting      TEXT NOT NULL CHECK (formatting IN ('MINIMAL', 'STANDARD')),
    instructions    TEXT CHECK (instructions IS NULL OR length(instructions) <= 8000),
    common_prompt   TEXT CHECK (common_prompt IS NULL OR length(common_prompt) <= 8000),
    main_prompt     TEXT CHECK (main_prompt IS NULL OR length(main_prompt) <= 8000),
    worker_prompt   TEXT CHECK (worker_prompt IS NULL OR length(worker_prompt) <= 8000),
    subagent_prompt TEXT CHECK (subagent_prompt IS NULL OR length(subagent_prompt) <= 8000),
    updated_at      TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, principal_id)
);

ALTER TABLE tasks ADD COLUMN instructions TEXT;
ALTER TABLE tasks ADD CONSTRAINT tasks_instructions_length
    CHECK (instructions IS NULL OR length(instructions) <= 8000);
