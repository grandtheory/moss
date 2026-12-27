-- v27: 项目描述承接原目标与验收
--
-- 1. tasks 增加 description；NULL = 未填写。
-- 2. 已有数据按“目标 + 空行 + 验收”回填；两者都空时保持 NULL。
-- 3. goal / acceptance 保留一个版本，新代码不读不写。

ALTER TABLE tasks ADD COLUMN description TEXT;

UPDATE tasks
SET description = NULLIF(
    left(btrim(concat_ws(E'\n\n',
        NULLIF(btrim(goal), ''),
        NULLIF(btrim(acceptance), ''))), 8000),
    '');

ALTER TABLE tasks ADD CONSTRAINT tasks_description_length
    CHECK (description IS NULL OR length(description) <= 8000);
