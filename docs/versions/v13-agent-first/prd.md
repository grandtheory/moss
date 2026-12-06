# v13 个人工作台与 Agent 契约 · 需求

> 状态：已接受（2026-12-06）。**contract-only：本版只交付契约，不写代码。**
>
> 契约权威：[ADR 0013 个人工作台](../../decisions/0013-personal-workbench-contract.md)、[ADR 0014 AgentPackage 与 Promotion](../../decisions/0014-agent-package-and-promotion.md)、[ADR 0015 Session 与存储](../../decisions/0015-session-and-storage.md)。
>
> 数据模型：[`data-model.html`](data-model.html)；调研输入：[`research.html`](research.html)。

## 用户与场景

**现在**：每个员工已经有一个 HumanPrincipal、一个 DSH Host、一个 Workspace 和多个 Session；但个人工作台没有产品契约，员工只能用 DSH 原生界面，能力边界（个人助理 / 共享 Agent / 技能 / 定时任务）不清。

**本版要解决**：先把「个人工作台」定成一个人的 Runtime，而不是一个新的 AgentPrincipal；再把从个人 Workspace 到共享 Agent 的出口（AgentPackage / Promotion / Share / Reuse）定成契约。这样后续实现可以扩展，不会把个人工作台的假设写死。

**典型场景**：

1. 员工在自己的 Workspace 里和 Agent 共创一条营销流水线，跑通后固化成 AgentPackage。
2. Package 带评测，Promotion 成 test AgentInstance，业务 owner 接手。
3. 同事通过 Grant 使用同一个实例，或另一个 owner 通过 Reuse 建自己的实例。
4. 后台 Agent 提案改进，人批准后 Release 新 PackageVersion。

## 范围

### 做

1. **ADR 0013 · 个人工作台契约**：HumanPrincipal + DSH Host + Workspace + Session；对话、文件、工具、记忆、技能、定时、通知、产物；明确不建 AgentPrincipal、不共享、不对外。
2. **ADR 0014 · AgentPackage 与 Promotion 契约**：AgentPackage/Version、SkillPackage、PipelineDefinition、EvaluationSuite/Run、Promotion、Share vs Reuse、business owner、评测门槛、回滚。
3. **ADR 0015 · Session 与存储契约**：PG 元数据 / NFS 字节 / 本地热写；Session 字段、Case/Customer 维度、`session_leases`、NFS 锁约束、Artifact 内容寻址、保留策略。
4. **数据模型更新**：`data-model.html` 增加个人工作台、Package/Promotion、契约索引；现有 Definition/Instance/Session/Case 图保持可读。
5. **版本文档收口**：PRD/TD/test-plan/README 与本契约一致；`test-plan.md` 写未来实现的契约测试用例，标记「未执行 — v13 无代码」。
6. **发布交接**：docs-only PR；不触发 staging/online 部署；不运行 CI/CD 发布流程。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 写 Java/TS 代码 | 本版只定契约；先把边界和可扩展性定下来 | v14 起 |
| 创建 AgentPrincipal / AgentInstance | 个人工作台是 HumanPrincipal 的 Runtime；先不引入第二套身份 | v14 Package/Promotion 实现时 |
| 共享 / Grant / 外部客户 | 先把个人工作台和 Package 出口定清楚 | v14+ |
| Agent Work Protocol 实现 | 先在 v13 留接口占位，不实现 Handoff/Request/Release | v14+ |
| 克隆 Hermes 全部能力 | Hermes 是能力参照；复制渠道/工具细节会把内核绑死 | 按真实需求逐项补 |
| 触发 CI/CD / 部署 | 本版无代码、无运行时变更 | 后续实现版本 |
| 通用 Pipeline 引擎 | v1 复用 DSH agent loop/subagents；先包住，不另造运行时 | 模式稳定后 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/decisions/0013-*`、`0014-*`、`0015-*` | 否 | 本版契约权威 |
| `docs/versions/v13-agent-first/`（PRD/TD/test-plan/README/data-model） | 否 | 本版交付 |
| `docs/versions/v13-agent-first/data-model.html` | 否 | 讨论与后续实现输入 |
| `core/domain`、`core/application/port` | **是**（未来实现才会动） | v14+；本版不改 |
| `core/portal`、`core/harness` | **是**（未来实现才会动） | v14+；本版不改 |

本版**不修改** `core/`、`deploy/`、`.github/workflows/`。

## 多面对应

本版没有用户界面，也没有 API 实现；只有文档面。

| 操作 | 文档面 | 未来实现面 |
|---|---|---|
| 定义个人工作台 | ADR 0013 + data-model §08 | v14 Personal Workbench |
| 定义 Package/Promotion | ADR 0014 | v14 Package/Promotion |
| 定义 Session/存储 | ADR 0015 | v14 schema/lease/archive |
| 契约验证 | test-plan 的 C1–C10 | v14 契约测试 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 三份 ADR 已接受、互相链接、与 `docs/decisions/` 编号不冲突 | `ls docs/decisions/0013-* 0014-* 0015-*`；链接检查 |
| A2 | 每个契约对象都有身份、owner、生命周期、权限、存储归属 | 对照 ADR 与 data-model 检查 |
| A3 | 个人工作台 / AgentPackage / AgentInstance 三层边界不混 | 文档中不出现「个人助理 AgentPrincipal」；Package 不是 Principal |
| A4 | Share 与 Reuse 语义分开；Promotion 必须有 business owner 与评测 | ADR 0014 检查 |
| A5 | Session/存储契约覆盖 PG/NFS/lease/Case/Customer/Artifact | ADR 0015 检查 |
| A6 | 未来实现能一一映射到 v14，不留下核心对象的 TBD | TD 的映射表 |
| A7 | docs-only：无代码变更、无 CI/CD 部署触发 | `git diff --stat` 只含 docs；PR 说明 |
| A8 | `python3 scripts/check_docs.py` 退出 0 | 仓库根执行 |

## 依赖与前置

- 所有者确认「个人工作台 = HumanPrincipal，不单独建 AgentPrincipal」。
- Hermes 能力清单的最终取舍（对话/工具/记忆/技能/定时/通知/文件/产物）。
- NFS 版本与挂载参数的实测（NFSv3/v4、flock、fsync、UID 映射）；本版只写契约，不阻塞。
- ADR 0013/0014/0015 的评审与接受。
- 发布：docs-only PR，由所有者合并；不触发 staging/online 部署。
