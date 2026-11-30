# 0004 · Agent 配置、Provider 目录与 Session 模型切换边界

- 状态：已接受（C3 所有者确认，2026-11-30）
- 日期：2026-11-30

## 背景

Agent 目前只有身份行；模型/provider/persona 在 CLI 全局参数里。Provider 只有小米一条硬编码路由，未来要接千问、DeepSeek。DSH 的 Web/Desktop 有 per-session 模型选择，但 Moss 使用的 SDK stdio profile 没有 `selectModel`/`/model` 线协议；插件市场也没有能直接接管 Moss SDK 会话的现成插件。

同时，Persona、skills、记忆、工作区指令分别属于不同层级；不先定“谁能配”，后面工具治理、记忆和渠道会各自长出一套。

## 决定

1. **Agent 配置归 domain/application**：`AgentDefinition` 只含默认 `provider/model/effort`、`personaPrefix`、`personaSuffix`；不含 baseURL、密钥、工具策略、skills 根目录。
2. **Provider 目录是构建期内置只读目录**：`ModelProvider` 描述 provider id、API 协议、baseURL、密钥环境变量名、模型清单；Agent 只能选 provider/model。K1 只内置 Xiaomi；新增 Provider 加描述并重新发版，不改 Agent/运行时。
3. **Session 模型选择是 Session 级事实**：保存在 Moss PG（`session_model_selections`），下一次 Runtime 启动时生效。第一期用“关闭 Runtime → 新 `initialize` + `session/resume`”实现；DSH 自己记录执行选择，Moss 记录用户意图。不做 Moss 侧模型路由。
4. **原地换模型不在一期**：没有可直接用于 Moss SDK 的现成插件；等成熟插件或运行入口换成 DSH Host 再评估。
5. **skills 用 DSH 原生根**：project `.dsh/skills`、`.agents/skills`；user `$DSH_HOME/skills`；deployment custom dirs。AgentDefinition 不新增 `skillsRoots`；Agent 级开关以后用 DSH agent preset。
6. **记忆只定归属**：属于 Principal、不跨 Principal；Agent 命名空间隔离；用户可读可纠正；存储/提取另立单元。DSH 本身没有内置长期记忆包。
7. **不做 CLI/HTTP 管理面**：K1 只提供应用服务；管理入口留给 K5。

## 理由

- 把 baseURL/密钥放在 Agent 配置里会让 Agent 变成 SSRF/凭据边界，且与“全局 Provider 目录”重复。
- 用 DSH 原生 skills 目录，避免第二套 skill 发现/优先级逻辑。
- SDK stdio 没有 selectModel；重启+resume 使用 DSH 已有的 session 持久化语义，不 fork、不改线协议；代价是一次进程重启。
- 模型选择存 Moss PG 是为了在 Runtime 关闭后仍能用正确路由重新 initialize；DSH session 记录是执行事实，两者在 K1 没有第二个客户端，不做双向同步。
- 不做 CLI 是因为它会引入新的入口/鉴权面，而当前目标是先把内核契约定稳。

## 后果

- 换模型有一次 Runtime 重启延迟；当前轮不受影响，下一轮生效。
- Agent 默认配置更新只影响之后启动的 Runtime；要立即作用于当前 Session，需要显式 Session 模型选择（触发下一次重启）。
- Provider 目录 K1 是构建期内置只读目录；新增 Provider 需要发版，后续再评估 PG/管理面。harness 只装配内置 `xiaomi`，默认命令下 `--provider` 非 `xiaomi` 时启动前拒绝，避免把其它 provider 的密钥发往小米端点；`--dsh-command` 注入不受此限。
- skills 的 Agent 级启用/禁用不在 K1；先用 DSH 原生目录与 preset。
- 真实 DSH 的跨模型验证需要第二个可用模型/密钥；没有时只记为部分/未执行。
