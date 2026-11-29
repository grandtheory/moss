# moss · 审计标准

> **一个规范一套审计标准。** 这一份对应 [`profile.md`](profile.md)；规范改了，这里跟着改。
> 判据在 `code-dev-sop` 的 `stages/`（什么算过）；这里只写**用哪条命令证明**。

| 关 / 时机 | 跑什么 | 期望 | 人/机 |
|---|---|---|---|
| 1 需求 | 范围里有「不做」；每条验收能映射到用例；全流程改动的 `docs/versions/vN-主题/` 三份文档齐 | 过一遍 | 人 |
| 2 界面 | core 无 GUI，整关跳过；渠道界面在 channel 仓另定 | — | — |
| 3 技术设计 | `python3 scripts/check_docs.py`（相对链接） | 退出 0 | 机 |
| 4 测试方案 | 照 `profile.md`「环境」一节实际起一遍 | 起得来 | 人 |
| 5 实现 | `python3 scripts/check_docs.py`；`git status` 无 `target/` 等生成物入库 | 退出 0 | 机 |
| 5 实现 | 新 ADR 编号：`python3 scripts/next_number.py --claim NNNN` | 退出 0 | 机 |
| 6 验证 | `mvn -B -f core/pom.xml verify` | 全绿 | 机 |
| 6 验证 | 用 `lijinzhao/code-audit` 跑一轮（入口：`skmr skill invoke lijinzhao/code-audit`） | 无 blocker / high | 人/机 |
| 收口 | CI 绿；PR 模板五节齐（改了什么 / 关卡清单 / 证据 / 没做什么 / 已知问题） | 绿 | 人/机 |

## 不抄数值

阈值、编号、允许清单，一律看脚本本身；这里只写命令。

## 豁免

| 不跑的检查 | 为什么 | 什么时候补 |
|---|---|---|
| 全量回归 | 默认只验改动面 | 所有者指令 |
| Maven Central 发布签名 | 尚未对外发布 | 首次发布前 |
| 跨仓集成验证 | 本仓目前只有 core | 接入 agents / channels 后 |
