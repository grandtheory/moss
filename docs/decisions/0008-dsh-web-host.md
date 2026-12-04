# 0008 · DSH Web Host 作为每 Principal 的 Agent Runtime

- 状态：已接受（所有者确认统一 Host 架构，2026-12-02）
- 日期：2026-12-02
- 关联：[ADR 0001](0001-security-boundary.md)、[ADR 0005](0005-remote-access-boundary.md)、[ADR 0006](0006-dsh-reuse-boundary.md)、[ADR 0007](0007-tool-guard-contract.md)
- 取代：ADR 0006 决策 1、4，以及决策 6 中“每 Principal 一个 DSH Host 待 spike”的部分；ADR 0007 决策 3 中“每个 DSH Runtime 绑定一个 session”的表述
- 共享面增量：见 [v9 技术设计](../versions/v9-moss-web-entry/technical-design.md) §8.1.1

## 背景

ADR 0006 选择 DSH SDK stdio 作为集成面，并要求一个 Session 一个 DSH 进程。v8 spike 证明 stock DSH Web Host（`dsh-base` + `dsh-web-app`）可以被外部进程启动，Web UI、会话、历史、工具投影都由 DSH 标准实现负责。v9 要在不 fork DSH 前端和 session/workspace controller 的前提下，把浏览器接入 Moss 的身份、会话、Turn 授权与 Tool Guard。

## 决定

1. **Web 的集成面是 DSH Web Host**：使用 stock `dsh-base` + `dsh-web-app`，Moss 不替换 session/workspace controller，不改 DSH Web 协议。
2. **一个 Principal 一个 Host**：Host 启动时由 Moss 固定 Tenant/Principal/Workspace/Agent；浏览器只能连这个 Host，不能自报 Principal。多 Principal 通过多个 Host + 控制面路由扩展。
3. **一个 Host 可以有多个 DSH Session**：Session 由 DSH 标准 controller 创建，Moss 采纳 `session-...` 作为 ledger id；新建会话保留旧会话历史，旧会话可重新打开。Moss 不再为 Web 生成 `s_...`。
4. **Turn 由 DSH 执行**：Moss 通过 `agent/pre-step` 授权、通过 DSH 事件审计；Web 的 `TurnGateway` 不参与执行。飞书/CLI 迁移到同一 Host 前仍走现有执行链。
5. **Tool Guard 按 Principal 服务**：一个 Host 一个 Control service token；session 归属由 Moss 采纳 ledger 校验，不再要求 token 绑定单个 session。allow/deny/审批/审计语义沿用 ADR 0007。
6. **文件隔离仍靠 Principal UID + POSIX 权限**：生产部署每个 Principal 独立 UID 与 `DSH_HOME`。v9 在 macOS 的 UAT 用同一 UID、共享 `DSH_HOME`、`--file-isolation=off`，只验证链路，不作为隔离验收。

## 后果

- Web 与飞书/CLI 在迁移完成前存在两条执行链；Web 不再经过 `TurnGateway`。
- DSH 版本升级可能改变 `agent/pre-step`、`tools/execute`、session 事件契约；锁版本并保留契约测试。
- 多 Session 单 Host 需要新的会话审计约束（`sessions.source`、`web_turns`）；V4/V5 迁移属于本决策。
- per-Principal UID/`DSH_HOME` 是部署必做项，未完成前不能把 v9 的 macOS UAT 当作文件隔离验收。
