# 0001 安全边界：Principal 授权主体、Tool Guard 与每 Principal UID 隔离

- **状态**：已定（方向，2026-11-29 所有者同意：文件隔离采用每 Principal 一个 UID；Container 降为可选，不作为文件隔离前提）
- **修订**：2026-12-13（`storage/` 与 `principals/` 从 711 改 755，见 §3.1；Principal 根仍 700）
- **编号**：本仓 ADR 从 0001 重新起号；下文提到的旧仓编号（0005/0007/0008/0010/0011）不占用本仓序列
- **日期**：2026-11-29
- **相关**：旧仓（moss-backup）的 0005 限界上下文、0007 内核无状态、0008 身份独立于渠道、0010 DSH SDK 接入、0011 上下文预算；这些 ADR 未迁入本仓，本文自包含
- **上游**：`docs/architecture/overview.md`

## 背景

迁移前的原型已经把 Principal/Workspace/Agent/Session 的归属写进 PG，并把 Runtime 启动收口到 `KernelRuntimeFactory`。但当时的安全边界只到「网关路由不串」：

- 入口按 account/Principal 解析，会话行带 scope；A 的私聊不会被路由到 B 的 Workspace。
- Runtime 启动时 `WorkspaceService.findSession` 会校验会话归属和 Workspace 状态。
- **但 DSH 是独立子进程**，`read/write/edit/bash` 直接走 POSIX 权限；cwd 和 `--patch` 不是访问控制。
- 网关已有 `/moss/tools/authorize` 和 `/moss/tools/dispatched` 骨架，但判定仍是 account/turn 维度；DSH 侧没有插件调用，DM 的工具清单也是空的。
- 没有 Container/UID/mount 隔离，没有 lease/fencing。

因此，现在不能宣称「用户的文件/Session 只能被自己读写」。本 ADR 冻结三层边界：**文件系统**（每 Principal 一个 UID，主方案）、**工具策略**（C2 Tool Guard）、**审批/审计**。Container 只在需要网络/进程/资源隔离时启用，不是文件隔离的前提。

## 决定

### 1. 授权主体

所有工具/文件/审批决策的身份统一为：

```text
(tenant_id, principal_id, workspace_id, session_id, agent_id)
```

`user_id`/`account_id` 只用于渠道认证，不再作为资源授权主体。`principal_roles` 是 Principal 权限的唯一来源；`account_roles` 只用于认证阶段的账号级能力，不进入工具/文件判定。

### 2. Tool Guard 契约（C2 实现）

> **现行契约以 [ADR 0007](0007-tool-guard-contract.md) 为准。** 本节保留 C2 早期的请求体草案：其中“身份/风险由请求体携带”“turn_id 由客户端上报”“write/internal 可 ask”等规则已被 ADR 0007 取代（身份来自 token 绑定、turn 由服务端解析、ask 只来自 `CROSS_PRINCIPAL`/`EXTERNAL`）。本节关于文件边界与 `bash` 不可拦截的结论仍然有效。

DSH 每次工具执行前，`moss-tool-guard` 插件同步调用网关：

```http
POST /moss/tools/authorize
{
  "tenant_id": "t_default",
  "principal_id": "p_...",
  "workspace_id": "ws_...",
  "session_id": "s_...",
  "agent_id": "main@p_...",
  "turn_id": "t_...",
  "tool": "read|write|edit|bash|...",
  "risk": "read|write|internal|external|irreversible",
  "path": "relative/or/absolute",       // 有路径参数时必填
  "args_digest": "sha256:..."
}
→ { "decision": "allow|deny|ask", "reason": null|"E_..." }
```

规则：

1. **归属一致**：`principal/workspace/session/agent` 必须与 PG 中的会话行一致；`turn_id` 必须属于该 `session_id`。
2. **路径策略**：`path` 先 `normalize` 再 `toRealPath`（存在时），必须落在该 Principal 的 `workspace/` 内；拒绝绝对路径、`..`、符号链接逃逸。没有路径参数的工具不能做路径检查，按风险策略处理。
3. **工具权限**：`principal_roles` 必须允许该工具；未知工具默认 deny。
4. **风险与审批**：`read` 可 allow；`write/internal` 按配置 allow 或 ask；`external/irreversible` 必须 ask；未知风险 ask。
5. **fail-closed**：网关不可达、响应不合法、超时，一律 deny。
6. **派发标记**：allow 之后、执行之前调用 `POST /moss/tools/dispatched`，写 `turn_id + tool_call_id`；崩溃恢复据此区分「已派发」与「从未派发」。
7. **审计**：每次 allow/deny/ask、审批结论、派发都落审计；不记录完整敏感参数，只记 digest/摘要。

局限：`bash` 可以执行任意命令，工具级路径检查无法穷尽。因此 Tool Guard 不能作为 `bash` 的隔离手段；`bash` 的文件边界由第 3 节的 UID/权限负责。

### 3. 文件隔离：每 Principal 一个 UID（主方案）

采用 POSIX 权限作为 `bash`/任意工具的文件硬边界。文件隔离不引入 Container。

#### 3.1 目录与权限

```text
<storage.root>/tenants/t_default/principals/        755（可穿越、可列目录名）
<storage.root>/tenants/t_default/principals/p_A/    700，owner = uid_A
  workspace/                                        700，owner = uid_A
  sessions/                                         700，owner = uid_A
  .dsh-home/                                        700，owner = uid_A
  tmp/                                              700，owner = uid_A
```

- `storage/` 与 `principals/` 用 `755`：允许内核按已知路径穿越，也允许列目录名；
- `p_A/` 及其子树用 `700`，owner 固定为 `uid_A`；
- Gateway 创建目录后立即 `chown` 到 `uid_A`，并校验/修正 mode；重复 provision 幂等。

> 2026-12-13 修订：中间层从 711 改 755。DSH 附件库持久化时会对 Principal home 的每一级祖先做 `open(O_RDONLY)` + fsync；711 会让 Principal UID 在 `open(principals)` 处 `EACCES`，图片/文件上传全部失败。755 只额外暴露 tenant/principal 目录名；`p_A/` 仍是 700，进入/读取其他 Principal 仍被内核拒绝。

#### 3.2 执行身份

- `principals`（或 `workspaces`）新增 `os_uid` 列：唯一、非 root、稳定，建议从 `30000` 起分配；
- `DshRuntimeFactory`（规划）启动 DSH 前必须切换到 `uid_A`；不能继承网关的 UID，更不能以 root 运行；
- 生产由 launcher/init 完成 `setuid/setgid`（或等价机制）；本地开发如果同 UID，则**没有隔离**，不能作为验收；
- 同一 Principal 的多个 Agent 共享一个 Workspace/UID；要 Agent 级隔离，需要独立子树/UID，属于另一个模型。

#### 3.3 运行环境

- `HOME`、`TMPDIR`、`DSH_HOME` 都指向 `p_A/` 下的私有目录，mode `700`；不共享可写目录。隔离模式下 `HOME` 具体指向 `p_A/workspace`（`~` 即该 Principal 自己的空间），缓存/XDG 状态留在 `p_A/home`；见 [ADR 0012](0012-principal-profile-overlay-and-home.md)；
- `bash` 访问 `p_B` 时由内核返回 `EACCES`，不需要网关参与；
- 每个 Runtime 用独立进程组/session，Stop/超时/崩溃按进程组清理；
- 至少设置 `RLIMIT_NPROC`、`RLIMIT_NOFILE`、`RLIMIT_AS`；有 cgroup 时再加内存/CPU 限制。

> v4 只落地文件权限与私有 `HOME`/`TMPDIR`/`DSH_HOME`；独立进程组与 rlimits 属于运行沙箱单元，尚未实现。

#### 3.4 NAS 前提

- NAS 必须支持 UID 映射：`no_squash` 或预 chown；`root_squash` 下 root 进程会被压成 nobody，自己的目录也可能写不了；
- 需要验证 NFSv3/NFSv4、非 root UID、容器/主机挂载的组合；
- 权限组/安全组只放行 Moss 的 VPC，不把 NAS 暴露给公网。

#### 3.5 这层保证什么、不保证什么

| 能力 | 每 Principal UID + 700 |
|---|---|
| `bash` 读写其他 Principal 的文件 | 保证拒绝（`EACCES`） |
| 读取/进入其他 Principal 的目录 | 保证拒绝（`p_A/` 700） |
| 列出 tenant/principal 目录名 | **不保证**（中间层 755；仅暴露名字） |
| 网络外联 / 访问 localhost 服务 | **不保证**；需 VPC/安全组/网络策略 |
| 进程可见性（`ps`） | **不保证**；共享 PID namespace |
| fork bomb / 内存耗尽 | **部分**；靠 rlimits/cgroup |
| 共享 `/tmp`、全局缓存 | **需逐项收口**；用私有 HOME/TMPDIR/DSH_HOME |
| 谁尝试访问了什么 | **不保证**；靠 Tool Guard 审计或 OS audit |

结论：**文件层够用；运行层不是完整沙箱。** 只要把威胁模型限定为「Agent 不能读写其他 Principal 的文件」，每 Principal UID 是足够且更轻的方案。

#### 3.6 运行沙箱（后续建设，可共用）

如果后续需要网络隔离、资源配额、进程/挂载命名空间或快速清理，再引入运行沙箱。**沙箱可以共用，不要求一 Principal 一 Container。**

```text
共享或按需的 Sandbox
  - 每个 Principal 的 Runtime 仍以 uid_A 运行
  - 只挂载该 Runtime 的 workspace/ 与 sessions/
  - DSH_HOME 放该 Runtime 的私有目录
  - 非 root UID；NAS no_squash 或预 chown
  - rootfs 只读；无 host network；cgroup v2 整组清理
```

- 共用沙箱只增加运行隔离（网络/资源/进程/挂载），**不替代文件权限**；
- 如果共用沙箱里的多个 Runtime 使用同一个 UID，文件隔离会退化，不能这么做；
- 一 Principal 一 Container 不是默认，也不是文件隔离的前提。

沙箱不违背存算分离：存储仍在 NAS，沙箱只是计算侧的隔离手段。

### 4. Lease 契约（C2/多 Runtime 前置）

- 启动 Runtime 前，按 `session_id` 获取 `session_leases` 的 active 行；`fencing_token` 单调递增。
- Runtime 的每次写入/派发携带 token；旧 token 的写入被拒绝或标记为 stale。
- Stop/超时/崩溃释放 lease；过期由 worker 收口。
- 同一 Session 同时只有一个 writer；多 Runtime/多实例时靠 lease 防止双写。

### 5. 审批契约

- 风险 `external/irreversible` 必须阻塞等待人工决定；`write/internal` 可配置。
- 超时默认 deny，并写审计；不静默 allow。
- 审批结论与工具执行之间必须原子关联：审批 ID、turn、tool、args digest。
- 飞书审批卡是 C2 的交付；旧仓原型有 `ApprovalService`，本仓 core 尚未迁入，渠道通知与回调闭环也缺。

### 6. 三层职责：文件系统硬边界、Tool Guard 策略、cwd 仅默认路径

| 层 | 解决 | 不能解决 |
|---|---|---|
| 文件系统：每 Principal UID + 700（主）；Container 可选 | `bash` 与任意 POSIX 操作的硬隔离；越权得到 `EACCES` | 工具级策略、审批、审计语义 |
| Tool Guard | 每次工具调用的归属、路径预检、工具权限、审批、审计 | **不能沙箱 `bash`**；allow 后仍直接访问文件系统 |
| cwd / `--patch` | 默认目录与 Session 根 | 不是访问控制，不能单独作为边界 |

结论：**每 Principal UID + 文件权限是 `bash` 的主边界；Container 是可选的运行沙箱。Tool Guard 负责策略、审批与审计，是纵深防御，不是文件沙箱。不要用 Tool Guard 去拦截 `bash` 作为隔离手段。**

## 理由

- **先有主体再有策略**：如果授权仍按 `user_id`，C2 会把 Principal 模型绕过去，后续再改成本更高。
- **fail-closed 是审计前提**：网关不可达时 allow 会让审计出现盲区；deny 让失败可见。
- **路径 canonicalize 必须做**：只比较字符串前缀会被 `..`/符号链接绕过。
- **文件系统权限是 `bash` 的硬边界**：内核按 UID/mode 拒绝，不需要枚举 shell 命令；Container 是更强的运行沙箱，但不是文件隔离的前提。
- **lease 是多 Runtime 的前提**：没有 fencing，两个 Runtime 可能同时写同一 Session，审计和文件都会坏。

## 影响

- **C2 范围变大**：需要 `moss-tool-guard` 插件、Principal 维度授权、路径预检、审批卡、审计；不再只是「工具清单注入」。
- **文件隔离前移**：C2 前置做每 Principal UID + 目录权限 + 私有 HOME/TMPDIR/DSH_HOME；这是文件隔离的最小交付。
- **运行沙箱降为后续可选项**：只在需要网络/进程/资源隔离时启用；可以共用，不作为文件隔离的前置，也不默认一 Principal 一 Container。
- **口径收紧**：当前 core 是架构基线，不是隔离能力版本；文档不能宣称「用户隔离已完成」。
- **测试新增**：Tool Guard 契约（allow/deny/ask/fail-closed/路径逃逸；C2a 以 `ToolGuardServiceTest`/`ToolGuardHttpServerTest` 落地）、文件隔离（当前由 `PosixWorkspaceFilesTest` 与 Linux `IsolationProbe` 覆盖 A 的 bash 读写 B → `EACCES`、UID/目录/私有 HOME）、`LeaseContractTest`（双写拒绝，规划）。
- **兼容**：旧的无 workspace 回退路径必须逐步退出；退出前不能用于生产。

## 备选方案

| 方案 | 结论 | 原因 |
|---|---|---|
| 只做网关鉴权 | 拒绝 | `bash` 可绕过，文件层无边界 |
| 只做 Container | 拒绝 | 缺工具级策略、审批、审计 |
| 只用 cwd 限制 | 拒绝 | cwd 不是沙箱，绝对路径/`..` 可逃逸 |
| 用 Tool Guard 拦截 `bash` | 拒绝 | shell 命令无法枚举，路径检查可绕过 |
| 每 Principal 一个 OS 用户 + 700 | **采用（主方案）** | 文件隔离成立，依赖 UID/NAS 映射；网络/进程/资源隔离需另补 |
| 一 Principal 一 Container 作为默认 | 拒绝 | 文件隔离不需要它；编排/镜像/启动成本高；需要运行沙箱时再按需启用 |
| 现在就把 Tool Guard/沙箱塞进 bootstrap | 拒绝 | 范围与验证环境不匹配；先冻结契约，再按 C2/UID/可选沙箱实现 |

## 实施顺序

1. 本文评审通过，更新 `docs/architecture/overview.md` 与路线。
2. C2 前置：`principals.os_uid`、目录 711/700、私有 HOME/TMPDIR/DSH_HOME、launcher 切换 UID、NAS UID 映射验证。
3. C2：Principal 授权 + `moss-tool-guard` + 路径预检 + 审批卡 + 审计。
4. C2/多 Runtime：lease/fencing。
5. 后续按需：需要网络/进程/资源隔离时，再引入共享/专用运行沙箱 + cgroup。
6. 验收：A 的 `bash`/`read` 无法访问 B 的 Workspace/Session；审计能回答「谁在哪个 Session 对哪个工具做了什么」。

## 未决

- `principals.os_uid` 的分配范围、回收与复用策略；NAS NFSv3/v4 的 UID 映射实测。
- `bash` 是否默认 deny，还是只允许审批后执行。
- 路径预检由插件还是网关做 canonicalize（建议网关做，插件只传原始 path）。
- 外部服务 Session（EndUser）是否复用同一 lease/审批模型。
- 何时需要运行沙箱、共用还是专用：以网络外联、资源配额、进程清理的实际需求为准，不预先绑定。
