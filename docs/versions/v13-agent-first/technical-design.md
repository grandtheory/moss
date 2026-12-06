# v13 个人工作台与 Agent 契约 · 技术设计

> 状态：契约版本；**无代码实现**。范围以 [`prd.md`](prd.md) 为准；决策权威是 ADR 0013/0014/0015。

## 1. 契约地图

| 契约 | 权威 | 定什么 |
|---|---|---|
| **个人工作台** | [ADR 0013](../../decisions/0013-personal-workbench-contract.md) | HumanPrincipal + DSH Host + Workspace + Session；对话/文件/工具/记忆/技能/定时/通知/产物；不建 AgentPrincipal |
| **AgentPackage 与 Promotion** | [ADR 0014](../../decisions/0014-agent-package-and-promotion.md) | Package/Version、Skill/Pipeline、评测、Promotion、Share vs Reuse、business owner、回滚 |
| **Session 与存储** | [ADR 0015](../../decisions/0015-session-and-storage.md) | PG 元数据、NFS 字节、Session/Case/Customer、lease、Artifact、NFS 约束 |

数据模型：[`data-model.html`](data-model.html)。现状与 v14 目标：[`architecture-status.html`](architecture-status.html)。个人助理产品模型（主会话 / 工作项 / 会话）：[`product-architecture.html`](product-architecture.html)；ADR 0016 待所有者确认后写。测试契约：[`test-plan.md`](test-plan.md)。

## 2. 三层边界

```text
Build plane（个人工作台）
  HumanPrincipal + DSH Host + Workspace
  └─ 共创 pipeline → AgentPackageVersion

Delivery plane（Package/Promotion）
  AgentPackageVersion + EvaluationRun
  └─ Promotion → AgentInstance（test/prod）
       ├─ Share: AgentGrant（同一实例）
       └─ Reuse: 新 AgentInstance（独立 owner/UID/workspace）

Run plane（Agent 网络，后续）
  AgentInstance + Session/Case + Handoff/Request/ChangeProposal/Release
```

v13 只定义前两层的契约；第三层只留接口占位。

## 3. 不变量

1. 个人工作台的身份是 HumanPrincipal；没有 AgentPrincipal、没有 owner/grant。
2. `PersonalWorkspace` / `PersonalSession` 是现有 `Workspace` / `Session` 的视图，不是新表。
3. AgentPackage 是不可变版本；Principal 是部署结果，不是共创产物。
4. Promotion 必须有 business owner 和通过的评测；没有 owner 不能上线。
5. Share 是 Grant；Reuse 是新实例；两者不能混。
6. PG 管事实，NFS 管字节；DSH JSONL 不是审计真相。
7. 同一 Session 只有一个 writer；跨 Host 必须用 `session_leases`。
8. 本版不改 `core/`、`deploy/`、`.github/workflows/`。

## 4. 未来实现映射（v14+）

| 契约对象 | 未来落点 | 共享面？ |
|---|---|---|
| Personal Workbench view | `core/portal` 产品壳 + `core/application` 查询 | 是 |
| SkillInstallation / Schedule / Notification | `core/domain` + PG 表 + portal API | 是 |
| AgentPackage / Version / Evaluation | `core/domain` + PG 表 + package exporter | 是 |
| Promotion | `core/application` 用例 + PG 表 + HostManager | 是 |
| Session/Case/Customer/Lease | `core/domain` + PG 迁移 + `SessionRuntimeLocator` | 是 |
| Artifact | PG 元数据 + NFS 内容寻址 | 是 |

实现时先跑 `python3 scripts/next_number.py` 取迁移号；本版不取号。

## 5. 契约测试（未来）

- C1–C10 在 [`test-plan.md`](test-plan.md) 中定义，当前全部标记「未执行 — v13 无代码」。
- 实现版本必须逐条把「未执行」改成「通过/失败」，失败附证据。
- 本版只跑文档/链接/HTML 结构检查。

## 6. 风险与未决

- **NFS 锁**：DSH JSONL 用 `flock`；NFSv3 咨询锁不可靠，SQLite 不适用于 NFS。跨 Host 必须先有 lease。
- **Hermes 能力范围**：对话/工具/记忆/技能/定时/通知/文件/产物是参照，不是全部克隆；最终清单待所有者确认。
- **Package/Promotion 实现成本**：Package 导出、评测、Promotion 都会动共享面；v14 需要单独技术设计与测试方案。
- **个人工作台 UI**：是否复用 portal 壳、是否暴露 DSH 原生 UI，v14 再定；本版只把能力契约定住。
- **共享/外部客户**：v13 不承诺；外部客户必须走每客户实例或显式接受弱隔离。
