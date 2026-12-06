# v13 · 个人工作台与 Agent 契约

> 状态：2026-12-06 已接受；**contract-only，不写代码。**
>
> 本版只交付契约：个人工作台、AgentPackage/Promotion、Session/存储。实现从 v14 开始。

## 这一版要做什么

先把「个人工作台」定成 **HumanPrincipal 的 Runtime**（不是新的 AgentPrincipal），再把从个人 Workspace 到共享 Agent 的出口定成契约：

```text
个人 Workspace 共创
  → AgentPackage（Definition + Skills/Pipeline + Evals + Policy）
  → Promotion（test/prod AgentInstance，business owner）
  → Share（grant 同一实例） / Reuse（从 Package 建新实例）
```

v13 不创建 Principal、不写代码、不共享、不接外部客户、不触发 CI/CD。

## 契约

| 契约 | 权威 | 定什么 |
|---|---|---|
| 个人工作台 | [ADR 0013](../../decisions/0013-personal-workbench-contract.md) | HumanPrincipal + DSH Host + Workspace + Session；对话/文件/工具/记忆/技能/定时/通知/产物；不建 AgentPrincipal |
| AgentPackage 与 Promotion | [ADR 0014](../../decisions/0014-agent-package-and-promotion.md) | Package/Version、评测、Promotion、Share vs Reuse、business owner、回滚 |
| Session 与存储 | [ADR 0015](../../decisions/0015-session-and-storage.md) | PG 元数据、NFS 字节、Case/Customer、lease、Artifact、NFS 约束 |

## 为什么是现在

- 每个员工已经有 HumanPrincipal + DSH Host + Workspace；不需要先造 AgentPrincipal。
- 个人 Workspace 是共创环境；没有它，AgentPackage 没有来源。
- 共享/网络是 Package 的出口；先把 Package/Promotion 定清楚，后续才可扩展。
- 生产 Tool Guard 仍未启用；这是 v14 实现的前置，不在 v13 代码范围。

## 交付流程

- [x] 第 1 关 需求 —— 契约范围与 A1–A8
- [x] 第 2 关 界面 —— 无界面，跳过
- [x] 第 3 关 技术设计 —— 三份 ADR + 数据模型
- [x] 第 4 关 测试方案 —— C1–C10 契约用例（未执行）
- [x] 第 5 关 实现 —— 只写文档/契约，无代码
- [x] 第 6 关 验证 —— docs-only：`check_docs.py`、HTML/SVG 结构、无代码 diff；未跑 Maven/code-audit
- [ ] 收口 合并后收工作区 —— 需所有者确认

## 本版不做什么

- 不写 Java/TS，不改 `core/`、`deploy/`、`.github/workflows/`。
- 不创建 AgentPrincipal/AgentInstance，不做 Grant/Handoff/Release。
- 不做外部客户、A2A、完整前端、通用 Pipeline 引擎。
- 不触发 staging/online 部署；docs-only PR。

## 已确认的决定

1. 个人助理 = HumanPrincipal 的 Runtime，不单独建 AgentPrincipal。
2. 共创在个人 Workspace；中间产物是 AgentPackage，Principal 是部署结果。
3. Share 是 Grant；Reuse 是新实例；两者分开。
4. Promotion 必须有 business owner + 通过的评测 + 回滚点。
5. PG 管事实，NFS 管字节；DSH JSONL 不是审计真相；跨 Host 用 lease。
6. v13 只定契约；实现从 v14 开始。

## 文档

| 文件 | 内容 | 状态 |
|---|---|---|
| [`prd.md`](prd.md) | 范围、验收 A1–A8 | 已接受 |
| [`technical-design.md`](technical-design.md) | 契约地图、不变量、v14 映射 | 已接受 |
| [`test-plan.md`](test-plan.md) | 文档检查 + C1–C10 契约用例 | 已接受；C1–C10 未执行 |
| [`product-architecture.html`](product-architecture.html) | 主会话 / 工作项 / 会话的产品模型、业界与学界调研 | 调研稿；v14 输入 |
| [`capability-map.md`](capability-map.md) | 现有能力盘点、目标映射、冲突点与嫁接路径 | v14 输入 |
| [`data-model.html`](data-model.html) | Definition / Instance / Session / Case + 契约 | 讨论稿 |
| [`architecture-status.html`](architecture-status.html) | 现状 / v14 目标 / 差距 / 路线 | 规划稿；保留早期 Task 分层图 |
| [`research.html`](research.html) | 现状/目标架构与调研 | 调研输入 |

## 发布交接

- PR 只含 `docs/`；不触发 CI/CD 部署。
- 合并后由所有者决定是否打 tag；本版不产生运行时 release。
- 工作区回收需所有者确认，只用 `git worktree remove`。
