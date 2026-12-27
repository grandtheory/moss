-- v16: Attention inbox 与 Task 元数据
--
-- 1. tasks 去掉工作流状态：Task 只是文件夹 + 用户 metadata，归档由 archived_at 派生。
-- 2. attention_items 增加 producer / payload / dismissible / expires_at，
--    kind 不再枚举；dedupe 只在 OPEN 内生效。
-- 3. 新增 attention_policies，保存每个 Principal 的 producer + kind 覆盖。
-- 4. v15 遗留的 OPEN REVIEW / BLOCKED 逐条取消，并写 ATTENTION_CANCELLED 审计。

-- Task：先把 ARCHIVED 的旧行补上 archived_at，再删 status。
UPDATE tasks SET archived_at = updated_at
WHERE archived_at IS NULL AND status = 'ARCHIVED';

DROP INDEX tasks_principal_status_idx;
ALTER TABLE tasks DROP COLUMN status;

CREATE INDEX tasks_principal_active_idx
    ON tasks (tenant_id, principal_id, updated_at DESC)
    WHERE archived_at IS NULL;
CREATE INDEX tasks_principal_archived_idx
    ON tasks (tenant_id, principal_id, archived_at DESC)
    WHERE archived_at IS NOT NULL;

-- Attention：evidence 语义变为不透明 payload，保留旧诊断数据。
ALTER TABLE attention_items RENAME COLUMN evidence TO payload;

ALTER TABLE attention_items
    ADD COLUMN producer TEXT NOT NULL DEFAULT 'moss.core',
    ADD COLUMN dismissible BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN expires_at TIMESTAMPTZ;

UPDATE attention_items SET producer = 'moss.task-tools'
WHERE kind IN ('APPROVAL', 'CLARIFICATION');

-- v15 没有长度约束；新 domain 有硬上限，先截断，避免升级后整表读不出来。
UPDATE attention_items
SET title = CASE WHEN btrim(title) = '' THEN '迁移事项' ELSE left(title, 200) END,
    body = CASE WHEN body IS NULL THEN NULL ELSE left(body, 4000) END,
    dedupe_key = CASE WHEN dedupe_key IS NULL THEN NULL ELSE left(dedupe_key, 200) END;

ALTER TABLE attention_items DROP CONSTRAINT IF EXISTS attention_items_kind_check;
ALTER TABLE attention_items ADD CONSTRAINT attention_items_kind_check
    CHECK (kind ~ '^[A-Z][A-Z0-9_]{1,63}$');
ALTER TABLE attention_items ADD CONSTRAINT attention_items_producer_check
    CHECK (producer ~ '^[a-z0-9][a-z0-9._-]{0,63}$');

ALTER TABLE attention_items
    DROP CONSTRAINT IF EXISTS attention_items_tenant_id_principal_id_dedupe_key_key;

CREATE UNIQUE INDEX attention_open_dedupe_idx
    ON attention_items (tenant_id, principal_id, producer, kind, dedupe_key)
    WHERE state = 'OPEN' AND dedupe_key IS NOT NULL;

CREATE TABLE attention_policies (
    tenant_id    TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    producer     TEXT NOT NULL CHECK (producer ~ '^[a-z0-9][a-z0-9._-]{0,63}$'),
    kind         TEXT NOT NULL CHECK (kind ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    enabled      BOOLEAN NOT NULL,
    ttl_seconds  INTEGER CHECK (ttl_seconds IS NULL OR ttl_seconds > 0),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id, producer, kind)
);

-- 旧 REVIEW / BLOCKED 保留行，但不再作为 OPEN 阻塞用户。
UPDATE attention_items
SET state = 'CANCELLED', resolved_at = now(),
    resolved_by = 'system:v16', updated_at = now()
WHERE state = 'OPEN' AND kind IN ('REVIEW', 'BLOCKED');

INSERT INTO session_events (
    event_id, tenant_id, principal_id, task_id, session_id, type, payload, occurred_at)
SELECT
    'evt-v16-' || attention_id,
    tenant_id,
    principal_id,
    task_id,
    COALESCE(session_id,
             CASE WHEN task_id IS NOT NULL THEN 'task-' || task_id
                  ELSE 'principal-' || principal_id END),
    'ATTENTION_CANCELLED',
    jsonb_build_object(
        'attentionId', attention_id,
        'producer', producer,
        'kind', kind,
        'by', 'system:v16',
        'reason', 'v16 migration'),
    now()
FROM attention_items
WHERE state = 'CANCELLED' AND resolved_by = 'system:v16'
ON CONFLICT (event_id) DO NOTHING;
