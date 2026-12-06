# 0015 · Session 与存储契约

- 状态：已接受（2026-12-06）
- 相关：[v13 契约版本](../versions/v13-agent-first/prd.md)、[个人工作台](0013-personal-workbench-contract.md)、[AgentPackage 与 Promotion](0014-agent-package-and-promotion.md)、[ADR 0001 安全边界](0001-security-boundary.md)、[ADR 0012 profile overlay](0012-principal-profile-overlay-and-home.md)

## 背景

当前存储是「PostgreSQL 管归属，NAS 存 Workspace 文件与 DSH JSONL」，目录为 `tenants/<t>/principals/<p>/workspace|sessions|...`。这套结构对「每个 Principal 一个 Workspace」是成立的，但面向多个客户、多个 Agent、跨 Host 恢复时，还缺三样东西：

1. Session 没有 `case/customer/initiated_by/surface/authority_mode` 维度；它只是 Principal 绑定。
2. DSH JSONL 的 writer 锁是 `flock`；DSH 文档明确提醒 NFSv3 咨询锁不可靠，SQLite 更不适合 NFS。
3. 没有跨 Host 的 lease/fencing；多个 Runtime 可能同时写同一个 Session。

本 ADR 冻结存储契约；v13 不实现。

## 决定

### 1. 三个存储平面

| 平面 | 放什么 | 权威 |
|---|---|---|
| **PostgreSQL** | Session/Case/Lease/Artifact 元数据、归属、权限、审计、用量 | 唯一事实源：谁拥有、谁能看 |
| **NAS（NFS）** | Workspace 文件、DSH JSONL 字节、已发布产物 | 字节存储；不做权限判断 |
| **本地热存储（可选）** | 活跃 Session 的 DSH JSONL | 低延迟、可靠本地 `flock` |
| **OSS（可选）** | 结束会话的冷归档、备份 | 低成本归档 |

规则：**PG 管事实，NFS 管字节，本地管热写。** 不把 NFS 当数据库，不把 DSH JSONL 当审计真相。

### 2. 目录布局

```text
/srv/moss/prod/storage/
  tenants/<tenant>/
    principals/<principal>/
      workspace/                     # cwd / 私有记忆
      sessions/                      # DSH JSONL 根（每个 Session 一个子目录）
        <project>/<session-id>/
          session.v3.jsonl.zstd
      cases/<case_id>/               # 产品层案件数据
        artifacts/
        summaries/                   # 给后台 Agent 的脱敏摘要
      tmp/ home/ .dsh-home/
    teams/<team_id>/
      knowledge/                     # 团队 playbook / 品牌资料
      artifacts/
  artifacts/sha256/<ab>/<cd>/<sha>   # 内容寻址的已发布产物
```

- `principals/<principal>` 仍是唯一的文件边界；`Workspace.relativePath` 保持 `tenants/<t>/principals/<p>`。
- `cases/<case_id>/` 是产品层案件数据，不是 DSH sessions 根；Session → Case 的映射在 PG。
- 共享 Agent 实例如果服务多个客户，所有客户 Session 在同一个 `sessions/` 下、同一个 UID；NFS 不隔离客户，只有产品层可见性。
- 需要硬隔离时，用「每客户一个 AgentInstance」：`principals/<agent-instance>` 本身就是客户边界，复用现有布局。

### 3. Session 模型

Session 是产品对象，不是 DSH 的内部绑定。至少需要：

```text
sessions
  session_id            PK
  tenant_id
  principal_id          # 人，或 AgentInstance 的 Principal
  workspace_id
  agent_instance_id     # 个人工作台为 null
  case_id               # 内部临时会话可为 null
  customer_id           # 外部客户可为 null
  initiated_by_type     # human | customer | agent
  initiated_by_id
  surface               # personal | service | build | team
  authority_mode        # self | agent_own | delegated_user | resource_grant
  dsh_session_id
  storage_key           # sessions/<project>/<session-id>
  status
  started_at / last_active_at / ended_at
  lease_id
```

规则：

- `surface=personal` 时 `agent_instance_id=null`、`authority_mode=self`。
- `surface=service` 时必须绑定 `agent_instance_id`；`customer_id` 可为 null（内部同事）。
- `Session` 正文仍在 DSH JSONL；PG 只存元数据，不复制正文。
- 需要 UI 投影/搜索时，单独建 read model（`session_messages` / `session_summary`），不从授权路径读 JSONL。

### 4. `session_leases` 是跨 Host 的唯一写者闸门

```text
session_leases
  session_id            PK
  holder_host_id
  fencing_token         # 单调递增
  expires_at
  status                # active | released | expired
```

- Host 启动/恢复 Session 前先获取 lease；没有 lease 不得写。
- 同一 Session 同时只有一个 active lease；旧 token 的写入被拒绝。
- DSH 自己的 `flock` 只防同机/同后端实例；**不能当跨 Host 锁**。
- 单机 v13 可以先不实现 lease，但契约必须留位；多 Host 前必须实现。

### 5. NFS 约束

- **NFSv3 的 `flock` 不可靠**；DSH JSONL 文档已提醒。跨 Host 单写者必须靠 `session_leases`。
- **SQLite 不放在 NFS 上**；SQLite provider 的 WAL/锁不适合网络文件系统。需要 SQL 查询时，用本地 SQLite 或 PG read model。
- NFSv4 也要实测 `flock`、`fsync`、`rename`，不能假设和本地盘一致。
- 写文件用「同目录临时文件 + rename」；不跨目录 rename。
- 一个 Session 一个目录，避免单目录海量文件；保留策略按 case/时间归档。
- NAS 必须支持 UID 映射（`no_squash` 或预 chown）；`root_squash` 下要验证 Host UID 能写自己的目录。
- 生产单机可以继续用 NAS 存 JSONL；多 Host 前建议「本地热 JSONL + 结束后归档到 NAS」，PG 记 `storage_key` 与校验和。

### 6. Artifact 契约

- `artifacts` 表：`artifact_id`、`case_id`、`task_id`、`session_id`、`sha256`、`size`、`media_type`、`storage_key`、`visibility`、`producer`。
- 文件放 `artifacts/sha256/<ab>/<cd>/<sha>`；内容寻址，不可变。
- 删除是产品层 tombstone + 后台 GC；不直接改文件内容。
- `visibility`：`private | case | team | published`；授权检查在 API 层，文件层仍由 UID/POSIX 兜底。

### 7. 保留与删除

- DSH JSONL 没有删除接口，日志会累积；必须由 Moss 做保留策略（按 case / 天数 / 容量）。
- 归档/删除前先写 `Artifact` 或 `SessionSummary`；不能只删字节导致审计断链。
- 生产默认保留期由所有者定；v13 只写契约，不设数值。
- 备份同时覆盖 PG 与 NAS；恢复顺序：PG 元数据 → NAS 字节 → lease 失效。

### 8. 契约优先

v13 只定义对象、字段、约束和 NFS 前提；不写 schema 迁移、不改 `SessionRuntimeLocator`、不实现 lease。实现从 v14 开始。

## 理由

- **PG 是事实，NFS 是字节。** 把可见性/租约/索引放 NFS 会得到不可审计的分布式状态。
- **每 Principal 布局已经能承载「每客户一个实例」。** 不急着发明 per-case POSIX ACL；先选对拓扑。
- **DSH JSONL 是执行日志。** 它不是审计真相，也不是产品 Session；复制它做授权会漂移。
- **NFS 锁不能假设。** DSH 文档已经给出 NFSv3 的反例；lease 是跨 Host 的唯一可靠方案。

## 后果

- v13 新增 Session/Lease/Artifact/StorageKey 契约；不写代码。
- v14 需要 PG 迁移、`SessionRuntimeLocator` 扩展、lease 服务、归档任务；会动 `core/domain` 与 `core/application/port` 共享面。
- 现有单机 NAS 布局保持兼容；共享 Agent 试点可以继续用 `principals/<agent>/sessions`。
- 外部客户服务必须选「每客户一个 AgentInstance」或接受产品层弱隔离；本 ADR 不承诺同 UID 内的 NFS 客户隔离。
- 未决：NAS 的 NFS 版本/挂载参数、保留期数值、是否引入本地热存储、Artifact GC 策略。
