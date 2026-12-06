# 0014 · AgentPackage 与 Promotion 契约

- 状态：已接受（2026-12-06）
- 相关：[v13 契约版本](../versions/v13-agent-first/prd.md)、[个人工作台](0013-personal-workbench-contract.md)、[Agent Work Protocol 占位](#agent-work-protocol-占位)、[数据模型](../versions/v13-agent-first/data-model.html)

## 背景

个人工作台是共创环境。人在自己的 Workspace 里和 Agent 把一条营销流水线跑通后，需要把它变成可复用、可部署、可审计的东西。直接复制 prompt、聊天记录或整个 workspace 都不可行：没有版本、没有评测、没有 owner、没有回滚。

本 ADR 定义从 **人的 Workspace** 到 **共享 AgentInstance** 的中间契约。v13 只定契约，不实现部署。

## 决定

### 1. 四个层次，不混用

| 层 | 对象 | 不是什么 |
|---|---|---|
| 能力 | `SkillPackage` | 不是 AgentDefinition；可被多个 Package 引用 |
| 流水线 | `PipelineDefinition` | 不是运行时；是一段可版本化的步骤/子 Agent 组合 |
| 岗位 | `AgentDefinition` | 不是运行实例；不含 owner/UID/workspace |
| 交付物 | `AgentPackageVersion` | 不是 Principal；是 definition + skills + pipeline + evals + policy 的不可变快照 |

`AgentDefinition` 继续表示角色配置（prompt、model、默认技能、工具策略）；`AgentPackageVersion` 引用它，并补齐评测、来源和发布策略。

### 2. AgentPackage 是版本化的不可变包

`AgentPackage`（稳定身份）+ `AgentPackageVersion`（不可变版本）：

```text
AgentPackage
  package_id
  name
  owner_principal_id          # 业务 owner，不是开发者
  status                      # draft | published | deprecated
  created_at

AgentPackageVersion
  package_id + version        # 复合主键
  definition_ref              # AgentDefinition 版本
  skills[]                    # SkillPackage id + version
  pipeline_ref                # PipelineDefinition id + version
  workspace_template          # 初始 workspace 结构
  tool_policy                 # 默认 allow/ask/deny
  evals[]                     # EvaluationSuite 引用
  provenance                  # 来源 workspace / session / 共创记录
  manifest_sha256
  status                      # draft | evaluated | published | revoked
  created_by
  created_at
```

规则：

- 版本不可变；任何修改产生新版本。
- `published` 版本才能被 Promotion 或 Reuse。
- `revoked` 版本不能再部署，但已部署实例不回滚，除非显式 Release。
- 评测是发布前置：没有通过的 `EvaluationRun`，不能 `published`。

### 3. Promotion：Package → AgentInstance

`Promotion` 是唯一把 Package 变成运行实例的路径：

```text
Promotion
  promotion_id
  package_version
  target_instance_id          # 部署后生成
  mode                        # deploy | reuse
  environment                 # test | prod
  business_owner_id           # 必须是人类；不能留空
  requested_by                # 开发者/运营
  approved_by                 # owner/审批人
  evaluation_run_id           # 必须是通过的评测
  status                      # proposed | approved | deploying | active | failed | rolled_back
  rollback_to                 # 上一个 active 版本
  created_at / activated_at
```

规则：

- **没有 business owner 不能 Promotion。** 开发者可以代建，但所有权必须交给业务负责人。
- **test 先于 prod。** prod Promotion 必须引用 test 环境的评测通过记录。
- **部署可回滚。** `rollback_to` 指向上一 active 版本；回滚不删除旧实例。
- **Promotion 不是 Grant。** Promotion 产生实例；Grant 才决定谁能用这个实例。

### 4. Share 与 Reuse 分开

| 动作 | 对象 | 结果 |
|---|---|---|
| **Share** | `AgentGrant` | 同一个 AgentInstance，多个人用；有角色/范围/有效期 |
| **Reuse** | `Promotion(mode=reuse)` | 从同一个 PackageVersion 建一个**新的** AgentInstance；新 owner、新 UID、新 workspace |

- Share 不复制 workspace；Reuse 复制的是 Package，不是运行状态。
- Reuse 的实例有自己的评测/发布记录；不能共享原实例的会话或文件。
- Package 可以被发布到目录，供其他 owner Reuse；目录只展示 published 版本。

### 5. Pipeline 是包的一部分，不是新引擎

- `PipelineDefinition` 描述步骤、输入/输出、使用的 skills、失败/重试策略、人工审批点。
- v1 的 pipeline 由 DSH 的 agent loop / subagents / tools 执行；Moss 只保存定义和运行记录，不实现通用工作流引擎。
- Pipeline 里的跨 Agent 交接使用 [Agent Work Protocol](#agent-work-protocol-占位) 的 Handoff/Request；不直接调用别的 Principal。

### 6. 评测是发布门槛

`EvaluationSuite` + `EvaluationRun`：

- Suite 属于 PackageVersion；包含代表性输入、期望输出、检查项（事实、格式、工具使用、越权拒绝）。
- Run 记录：环境、模型、技能版本、通过/失败、证据、成本。
- Promotion 必须引用一个通过的 Run；失败/未执行的 Run 不能作为证据。
- 评测不是全量回归；v1 每个 Package 至少 5–10 个代表性 case。

### 7. 契约优先

v13 只定义对象、状态机、不变量和边界；不实现 Package 导出、Promotion 服务或 UI。实现从 v14 开始，任何偏离先改本 ADR。

## Agent Work Protocol 占位

v13 只留接口，不实现：

- `Handoff`：AgentInstance → AgentInstance，带 CaseSummary、范围、截止时间。
- `Request`：审批/输入/访问，带 approver、scope、expiry。
- `ChangeProposal`：后台 Agent 对 Package/Definition 的修改建议，带基线版本与证据。
- `Release`：批准后的新 PackageVersion → AgentInstance 版本。

这些对象在 v13 只出现在数据模型和后续 ADR 草案里；不作为 v13 的实现范围。

## 理由

- **共创在人的 Workspace，交付在 Package。** 直接复制 workspace 会把人的私有状态带进生产。
- **Package 是版本化的，Principal 是运行结果。** 把两者混在一起，会让“分享”和“复用”无法区分。
- **Promotion 有 owner/评测/回滚。** 没有这三样，Agent 部署就是一次不可审计的复制。
- **Pipeline 不另造引擎。** DSH 已经能跑 agent loop/subagents；v1 先包住它，等模式稳定再抽象。

## 后果

- v13 新增 `AgentPackage` / `AgentPackageVersion` / `EvaluationSuite` / `EvaluationRun` / `Promotion` 的契约；不写代码。
- v14 需要 Package 导出、Promotion 服务、AgentInstance 创建；这些会动 `core/domain` 与 `core/application/port` 共享面。
- Share/Reuse 的 UI 与权限在 v14+ 实现；v13 只定语义。
- 未决：Package 的 manifest 格式（YAML/JSON）、PipelineDefinition 的最小字段、评测运行环境、Reuse 的跨租户策略。
