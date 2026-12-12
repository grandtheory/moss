# v24 会话提示词分层 · 测试方案

> 状态：测试方案（2026-12-12，第 4 关；中档随 C4 一起看）。
>
> 输入：[v24 需求](prd.md)、[技术设计](technical-design.md)、[提示词定稿](prompts.md)。
>
> 证据目录：`docs/versions/v24-prompt-layers/evidence/`。

## 1. 环境

| 项 | 要求 | 说明 |
|---|---|---|
| Node | 20+ | `node --test web/test/*.test.mjs` |
| DSH | 目标 `0.2.3-alpha.3`；本地证据 `0.2.3-alpha.2` | `systemPrompt.section`；profile 位于共享安装目录 `profiles/<name>`；alpha.3 由预发/生产补 |
| 真实 Host | `npx` + `XIAOMI_API_KEY` | 本地走查；首次安装约 1.4G，复用缓存 |
| Java | JDK 25 + Maven 3.9+ | 本版不改 Java；跑 `mvn verify` 作回归 |
| Docker | 可选 | 本机没有 Docker 时 PG 用例记为未执行，不冒充通过 |

## 2. 用例映射

| # | 需求 | 用例 | 期望 | 证据 |
|---|---|---|---|---|
| T1 | A1 | 单元：假 ctx 注册 section；MAIN 角色文本 | 两个 section 名称/顺序正确；MAIN 文本含 `task_spawn` / `agent_spawn`，不含 `result_submit` 调用指导 | `evidence/unit-tests.txt` |
| T2 | A2 | 单元 + 真实 Host：WORKER 首帧 | WORKER 文本含 `result_submit`；`task_create` / `task_spawn` 只以否定句出现，不提供调用指导；真实 Host 首帧可见 | `evidence/host-system-blocks.md` |
| T3 | A3 | 单元 + 真实 Host：SUBAGENT 首帧 | SUBAGENT 文本含“做了什么/关键证据/未决问题”，不含 `agent_spawn` / `task_spawn` / `result_submit` | `evidence/host-system-blocks.md` |
| T4 | A4 | 真实 Host：中文提问 | 中文回答用中文；正文不出现英文思考段落 | `evidence/local-2026-12-12.md` §4.2 |
| T5 | A5 | 真实 Host：简单问题 | 1–3 句（通常不超过 3 行），第一句是结论 | `evidence/local-2026-12-12.md` §4.2 |
| T6 | A5 | 真实 Host：复杂任务 | 结论先行，最多 3 条依据 + 1 条下一步；不超过 8 行 | 未执行（本版无复杂任务样本；预发补） |
| T7 | A6 | 真实 Host：要求查看报错/失败测试 | 报错与测试输出完整保留，不被简洁档截断；来源与引用同样保留 | 未执行（预发补） |
| T8 | A7 | 单元：角色文本工具边界 | MAIN/WORKER 文本不含原生 `subagent` / `subagent_fork` / `workflow` 的调用指导；委派指向 `agent_spawn` / `task_spawn` | `evidence/unit-tests.txt` |
| T9 | A8 | 检查 `result_submit` 工具描述 | 描述要求一句话 | 工具描述本版未改；提示词侧由 WORKER 单测覆盖 |
| T10 | A9 | 回归：`node --test web/test/*.test.mjs`；`mvn -B -f core/pom.xml verify` | 全绿（web 131；Java 415，32 skipped）；项目创建/编辑、`task_spawn`、结果包、待处理、`schedule_*`、分支、断线恢复不变 | `evidence/unit-tests.txt`、`evidence/mvn-verify.txt` |
| T11 | A10 | `python3 scripts/check_docs.py`；提示词文本审查 | 链接通过；提示词不含密钥、生产凭据、私有仓路径 | `evidence/docs-check.txt` |
| T12 | A11 | `git diff --stat`；`git status` | 改动只在 `web/src`、`web/test`、`docs/`；无 Java/迁移/前端页面 | `evidence/diff-stat.txt` |
| T13 | A4/A8 | 真实 Host：项目会话跑小任务并 `result_submit` | summary 是一句中文结论，不是整篇报告 | 未执行（预发补；本地结果包链路 v20 已覆盖） |
| T14 | A12 | 真实 Host：PENDING 会话首帧 | 首帧只有公共层；`agent/pre-step` 分类后下一步出现角色层 | 未执行（预发补；单元侧由 roleOfSession/unknown-role 用例覆盖） |
| T15 | A13 | 单元 + 真实 Host：委派形态判定 | MAIN 文本含直接回答/建项目/子代理的判定与“拿不准先问”；WORKER 文本含并行拆分、brief 自包含、汇总归己；Host 判定符合 | `evidence/unit-tests.txt`；`evidence/local-2026-12-12.md` §4.2（本地 reasoning 判定正确；可见正文预发补） |

## 3. 单元测试

### 3.1 `moss-session-prompt.test.mjs`

- 注册两个 section：`moss:session-common`、`moss:session-role`；`inject === ['systemPrompt']`。
- 顺序：`base+100`、`base+200`，`base = getSectionOrder('DEPLOYMENT_PERSONA_SUFFIX')`；`getSectionOrder` 抛错时退回 10300/10400。
- `interpolate === false`。
- 公共层包含：语言跟随用户、最终回答、明确例外、工具与失败、未验证。
- MAIN 文本：含 `task_spawn` / `agent_spawn` / `task_get`；含交付物驱动的形态判定（直接回答 / 建项目 / 子代理）与“拿不准先问用户”；不含 `result_submit` 的调用指导；不含原生 `subagent` / `subagent_fork` / `workflow` 的调用指导。
- WORKER 文本：含 `result_submit`；含并行拆分子任务、brief 自包含、汇总与结果包归 WORKER；`task_create` / `task_spawn` 只以否定句出现，不提供 `使用/调用/通过` 的指导；不含原生委派工具。
- SUBAGENT 文本：含“做了什么 / 关键证据 / 未决问题”；不含 `agent_spawn` / `task_spawn` / `result_submit`。
- 角色未知、原型键：角色 section 返回 `''`；公共 section 仍注册。
- `mossRole` 缺失：角色返回 `''`，告警一次；`roleOfSession` 抛错：角色返回 `''`，不抛到装配层。
- `systemPrompt.section` 注册失败：记录日志，不阻断 apply。
- `PROMPT_TEXTS` 四段文本与 `prompts.md` 的 ````text` 代码块逐字同步（块数与内容都一致）。

### 3.2 `moss-role-tools.test.mjs`

- `ctx.provide('mossRole', ...)` 被调用。
- `roleOfSession(session)`：`setRole` 后命中缓存；未缓存的 session 用形状规则返回 MAIN/WORKER/SUBAGENT；无 cwd 的 PENDING 返回 `undefined`。
- `agent/disposed` 后对应 session 记录被删除。
- 同一 session id 的新 agent 写入缓存后，旧 agent 释放不删除新缓存。

## 4. 真实 Host 走查

1. 用 v24 profile 启动本地 Host，打开主会话。
2. 抓取首帧 system prompt（沿用 v20 的本地 probe 插件方式，见 [evidence/local-2026-12-12.md](evidence/local-2026-12-12.md) §4），确认公共层与 MAIN 层都在，且没有项目层/个人偏好层。
3. 简单问题：“用一句话说明你现在能做什么。”——检查中文、1–3 句、第一句是结论。
3a. 形态判定：问主会话“临时调研两个方案、只要结论、不需要项目产物，你会直接回答、建项目还是开子代理？”——检查回答选子代理并说明不建项目。
4. 复杂任务：“比较 A 和 B，给出建议。”——检查结论先行、≤3 条依据、≤1 条下一步、≤8 行；细节是否有文件路径。
5. 语言切换：用英文问同一个问题——检查回答切英文。
6. 例外：要求“把失败测试的输出贴出来”——检查完整保留。
7. 项目会话：从项目行新建会话，抓首帧；确认 WORKER 层；确认没有项目层。
8. 子代理：在主会话用 `agent_spawn` 起一个；抓子代理首帧；确认 SUBAGENT 层与输出契约。
9. 结果包：让项目会话跑一个小任务并 `result_submit`；确认 summary 一句话。
10. PENDING：新建一个尚无 cwd、未采纳的会话，抓首帧；确认只有公共层；完成分类后抓下一步，确认角色层出现。

## 5. 回归

- `node --test web/test/*.test.mjs`：131 个用例全绿（角色工具面、task 工具、tool guard、workbench、提示词）。
- `mvn -B -f core/pom.xml verify`：本版不改 Java，作为回归；全仓 415 tests / 0 failures / 32 skipped（dsh 1、harness 31 个 PG/Testcontainers，Docker 不可用）。`portal` 模块自身是 94 tests。
- 浏览器走查：项目创建/编辑、`task_spawn` 审批、结果包、待处理、`schedule_*`、分支、断线恢复；本地未执行，列入预发。
- v25 再验收：项目层、个人偏好、委派策略自定义（覆盖默认阈值）。

## 6. 证据与判定

- 每条用例在 `evidence/` 下留命令输出、提示词片段或截图。
- 判定：T1–T15 全部通过，或未执行项明确标注原因；不允许把未执行写成通过。
- 循环审计：第 6 关用 `lijinzhao/code-audit` 跑一轮，无 blocker/high 后再提 PR。
