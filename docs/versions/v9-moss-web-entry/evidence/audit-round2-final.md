# v9 Web 入口 · 循环审计终报（第 2 轮）

- 日期：2026-12-02
- 工作区：`/Users/lijinzhao/Developer/moss-v9-web-entry`（分支 `spike/dsh-desktop-reuse`）
- 审计范围：`main..工作区` 的 v9 Web 入口改动（core、web 插件、文档）
- 结论：**没有未解决的 blocker/high**。剩余是 P4/P5、部署单元和已列明的限制。

## 轮次

| 轮次 | 方式 | 结果 |
|---|---|---|
| 第 1 轮 | 五路（代码正确性、规格内部一致、规格 vs 代码、规格 vs 界面权威、文档事实与引用） | 发现并修复 blocker/high；medium/low 进入第 2 轮 |
| 第 2 轮 | 同一五路复审 | 无 blocker/high；6 medium、5 low，均为文档/口径问题，已修 |
| 第 3 轮 | 聚焦复审修复 delta | 外部子代理无进展被停止；主代理按同一清单人工复核关键代码与文档，未发现新 blocker/high |

## 已修复（代码）

- `moss-runtime-plugin`：`inject` 补 `sessions` 之外的依赖缺口；子会话只认
  `origin === 'subagent'`；side/fork 按 root 授权；未配置 Control 时注册
  fail-closed 的 `agent/pre-step`；`disposedRoots` 防止已结束会话被重新采纳；
  root 授权前补采纳。
- `moss-tool-guard`：`inject` 含 `sessions`；root 只沿 `origin === 'subagent'`
  的 parent 链上溯；guard on 但配置缺失时注册始终抛错的 `tools/execute`。
- `MossWeb`：`required` 文件隔离 fail-closed；Host 环境剥离 DB/云 secret；
  注入 `MOSS_TENANT_ID`；启动后轮询 Control `runtimeReady`，插件未就绪则 kill
  Host；启动超时可由 `MOSS_WEB_HOST_TIMEOUT_SECONDS` 覆盖。
- `MossWebControl`：拒绝原因区分 `E_SESSION_ENDED` / `E_IDENTITY_DISABLED` /
  `E_ACCESS_DENIED`；`(sessionId, dshTurn)` 确定性派生 turnId；
  `turn/end` 在内存映射未命中时按会话+轮次收口；`session/disposed` 校验 scope。
- `TenancyService`：授权前重新加载 Tenant/Principal/Workspace/Agent 并
  `requireRoutable`；结束会话校验 scope；新增 `ownsSession`/`ownedSessionStatus`。
- `SessionService` / `SessionStore` / `JdbcSessionStore`：采纳已 ENDED 的 DSH
  会话时复活；`findLatestMossResumable` 排除 `source='DSH'`。
- `WebTurnStore`：新增 `endedBySessionTurn`，修复 Control/Host 重启后补发
  `interrupted` 无法收口的问题。
- `ToolGuardService`：`tool_authorizations.path` 只落 workspace 内相对路径，
  越界或 `..` 逃逸落 `null`。
- `install-profile`：profile 名白名单，拒绝 `.`/`..`，防路径穿越。
- `cordis.patch.yml`：禁用 stock DeepSeek provider，模型目录只剩 MiMo。

## 已修复（文档）

- 新增 [ADR 0008](../../../decisions/0008-dsh-web-host.md)；ADR 0006/0007 加承接注记。
- PRD 升 v2：DSH 执行 Turn、采纳 `session-...`、旧会话保留、V4/V5、Workspace 与
  Session 术语分开；A1 改为“只允许回环地址”，A2 去掉 token→Principal 映射语义，
  A6 拆出 guard on / guard off。
- interface 升 v2：单一 Workspace 渲染、DSH 历史会话、访问模式边界改为
  Tool Guard + 路径策略，per-Principal UID 标为部署目标。
- technical-design 升 v2.5：§7.1/§7.2 改为 `origin` 语义；§10 状态集为 DSH
  `reason.kind` 原样大写；§8.1.1 作为共享面唯一增量清单；§6.2 旧会话保留定案。
- test-plan 升 v2.5：新增 T4b（guard off 对照）；T6 拆分启动前/运行中停用；
  T7 补历史会话与单 Workspace；T8 镜像 §8.1.1；PG 用例口径改成本机 PG16。
- architecture-v2.html 升至 v2.5，Workspace 标为部署目标，Tool Guard 注明
  token 按 Principal。
- `docs/architecture/overview.md`、`code-map.md`、根 `README.md` 补 v9 指针。

## 验证

- `mvn -B -f core/pom.xml verify`：Tests run 243，Failures 0，Errors 0，Skipped 24。
- `node --test web/test/*.test.mjs`：11 项通过（runtime 8 + tool guard 3）。
- `python3 scripts/check_docs.py`：通过。
- 最新代码 UAT（2026-12-02 21:08）：
  - `runtimeReady=true`；无 token 401；带 token 303。
  - DSH 注册表与界面侧栏都只有 1 个 Workspace；4 条历史会话可重开。
  - 新会话“你好”完成；`read README.md` ALLOW + dispatch；`bash pwd` DENY
    `E_TOOL_NOT_GRANTED` 且未执行。
  - PG `web_turns`、`tool_authorizations`、`sessions` 均落行；界面模型只有 MiMo。
  - 证据见 `uat-auto-verify.txt` 与 `uat-live-*.png`。

## 未复审 / 未覆盖

- T4b guard off 对照尚未执行；A6 只对 guard on 部分签收。
- 真实 DSH 子 agent 的工具调用仍未实测；只有 Node 契约测试与代码路径。
- T5–T8（多客户端、错误映射、UI 收敛、回归清单）随 P4 执行。
- per-Principal UID / `DSH_HOME` 未实现；`required` 下 `moss web` fail-closed，
  本地 UAT 显式 `--file-isolation off`。
- 审批（ask）未启用；`--web-tool-guard-allow` 只授 READ 风险。
- 第 3 轮外部聚焦审计子代理未产出报告，由主代理人工复核关键 delta；未再跑
  独立的模型复审。

## 一处未采纳的建议

第 2 轮曾建议把 `grantRole`/`grantTool` 改成 `ON CONFLICT DO NOTHING`（不覆盖已有
授权）。这与 v7 的契约和回归测试冲突：测试期望重新授权可以更新风险上限或重新
激活角色。当前保留 upsert（`DO UPDATE`），并在 `MossAssembly` 启动时按
`--web-tool-guard-allow` 幂等授予；是否禁止“重启复活已停用角色”属于权限管理单元，
不在 v9 改。

## 工作区状态

- 未提交、未推送、未开 PR。
- 证据文件均在 `docs/versions/v9-moss-web-entry/evidence/`；不包含 token、Cookie、
  消息正文或工具参数原文。
