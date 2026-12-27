# v4 文件隔离 · 需求

- 状态：已确认并实现（2026-11-30）
- 相关：[ADR 0001 安全边界](../../decisions/0001-security-boundary.md)、[v3 PG 持久化](../v3-pg/prd.md)、[架构总览](../../architecture/overview.md)

## 用户与场景

运维者在一台 Linux 主机上跑多租户 Moss。每个 Principal 有自己的 Workspace、Session 和 DSH Runtime；Principal A 的 Agent 可以用 `read`/`write`/`bash` 直接访问文件系统。

v3 只做到「网关路由不串」：DSH 子进程仍继承网关的 UID，A 的 `bash` 可以读写 B 的目录。本单元把文件层边界闭合为 **每 Principal 一个非 root UID + POSIX 权限**：A 的 Runtime 以 `uid_A` 运行，B 的目录对 `uid_A` 返回 `EACCES`，不依赖 Tool Guard，也不依赖 Container。

## 范围

### 做

1. **目录与权限**：按归属链 provision `<storage.root>/tenants/<t>/principals/`（711；2026-12-13 hotfix 后为 0755）与每个 Principal 子树（700，owner=`os_uid`），覆盖 `workspace/`、`sessions/`、`storages/`、`tmp/`、`.dsh-home/`、`home/`；重复 provision 幂等，并修正 v3 遗留的 owner/mode。
2. **执行身份**：DSH Runtime 启动时切换到该 Principal 的 `os_uid`，不得继承网关 UID，不得以 root 运行；启动失败必须 fail-closed。
3. **私有运行环境**：子进程的 `HOME`、`TMPDIR`、`DSH_HOME` 指向该 Principal 的 700 目录；共享的只读 profile 单独链接，npm 缓存私有。用户可以把自己的密钥写进 `workspace/.env`（本人可见可编辑）；平台/共享密钥只通过进程环境注入，不写进 workspace 或 DSH_HOME。
4. **隔离开关**：默认要求隔离；只有显式关闭时才允许同 UID 运行，并在启动时明确警告「本次没有文件隔离」。
5. **验收工具**：提供可重复的 Linux 验证路径（CI 或容器），证明跨 Principal 读写被内核拒绝、Runtime 身份正确；macOS 本机同 UID 不计入验收。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| Tool Guard、审批、审计账本 | 文件隔离由 UID/POSIX 负责；Tool Guard 是另一层策略面 | C2 工具治理单元 |
| 网络、进程、资源隔离（cgroup/rlimit） | ADR 0001 明确文件层够用，运行层不是完整沙箱 | 需要配额或多租户共享主机时 |
| Container 沙箱 | 不是文件隔离的前提 | 需要网络/挂载/快速清理时 |
| NAS/NFS 部署与 `no_squash` 配置 | 属于部署面，需要真实主机 | v5 部署单元 |
| Agent 级 UID/子树 | 同一 Principal 的多个 Agent 共享 Workspace/UID | 出现 Agent 级隔离需求时 |
| 租户/Principal 管理 API、目录回收 | 当前只有启动时自动 provision | 运营面单元 |
| 飞书适配器 | 先把安全底座闭合 | 下一个渠道交付单元 |
| secret broker / 密钥管理 UI | v4 只约定 `workspace/.env` 文件；平台密钥不进用户目录 | 需要集中轮换/审计时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| 新增 `core/application/port/WorkspaceFiles.java` | **共享面**（文件 provision 契约） | application、filesystem adapter、harness、测试 |
| `core/application/port/RuntimeLocationLookup.java`、`SessionRuntimeLocator.java` | **共享面**（Runtime 路径与 owner 信息） | DSH adapter、harness |
| 新增 `core/adapters/filesystem/**`（POSIX provision、权限校验、私有目录） | 新适配器 | harness 装配 |
| `core/adapters/dsh/DshRuntimeFactory.java`、`DshRuntime.java`、`DshSettings.java` | 适配器契约变化（启动身份、私有 HOME/TMPDIR/DSH_HOME） | harness、真实 DSH |
| `core/harness/MossHarness.java`（隔离开关、launcher 装配、启动顺序） | 组装根 | CLI |
| `core/harness/**` 测试、`ArchitectureTest` | 测试与架构约束 | CI |
| 新增 ADR 0003（launcher/`setuid` 机制） | **决策权威** | 所有实现 |
| `docs/architecture/overview.md`、`code-map.md`、`README.md` | 文档 | 所有人 |
| `docs/versions/v4-isolation/**` | 文档 | 所有人 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | provision 后 `principals/` 为 711（2026-12-13 hotfix 后为 0755），每个 Principal 根及 `workspace/ sessions/ storages/ tmp/ .dsh-home/ home/` 为 700，owner 等于该 Principal 的 `os_uid`；重复执行不改结果，并能修正 v3 遗留的 owner/mode | Linux 上以具备 `CAP_CHOWN` 的身份跑 provision 测试，逐项 `stat`；重复两次结果一致 |
| A2 | 以 `uid_A` 运行的进程可以读写 A 的子树，但对 B 的子树读、写、列目录都得到 `EACCES`；`principals/` 在 711 验收时不可列目录但可按已知路径穿越（2026-12-13 hotfix 后为 0755，可列目录名，Principal 根仍 0700 不可读列） | 在同一 Linux 环境分别以 `uid_A`/`uid_B` 运行探测脚本，断言返回码与 errno |
| A3 | DSH Runtime 以该 Principal 的 `os_uid` 运行，不是网关 UID，也不是 root；启动失败（无法切 UID）时拒绝启动 | Runtime 内执行 `id -u` 与 `stat` 写文件，断言 UID；无权限场景断言启动失败 |
| A4 | 子进程 `HOME`、`TMPDIR`、`DSH_HOME` 都指向该 Principal 的 700 目录；除共享只读 profile 与受控 npm 缓存外，不暴露其他可写目录 | 捕获子进程环境与目录 owner/mode；跨 Principal 写共享目录应失败 |
| A5 | 无法 chown/chmod（非 root、UID 不存在、NFS `root_squash`）时 fail-closed，给出可操作错误，不留下“看似成功但无隔离”的目录 | 注入失败的文件系统操作与权限不足场景，断言启动失败且无放行 |
| A6 | Workspace 路径含 `..`、符号链接或指向 `storage.root` 之外时被拒绝，不跟随逃逸 | 单元测试路径规范化与符号链接用例；provision/Runtime 启动都拒绝 |
| A7 | 同一 Principal 跨重启保持同一 `os_uid` 与目录 owner，不重新分配 | 两次 provision + 两次启动，比较 `os_uid` 与 `stat` |
| A8 | 默认配置要求隔离；显式关闭隔离才允许同 UID 运行，并输出明确警告；内存/无数据库模式仍可跑，但不宣称隔离 | CLI 用例分别验证默认拒绝、显式关闭、警告文本 |
| A9 | 依赖方向不变：application 不依赖 filesystem/DSH 适配器；全量回归与 `ArchitectureTest` 通过 | `mvn verify`，含 `ArchitectureTest` |
| A10 | `workspace/.env` 为 600、owner=`os_uid`，本人可读写；DSH 启动时加载它，但不能覆盖 `HOME/TMPDIR/DSH_HOME` 等受保护变量；Moss 的启动路径不把平台注入的密钥写入 workspace/DSH_HOME | 以 `uid_A` 写 `.env` 并启动，检查子进程环境与目录内容；真实 DSH 自身是否落盘另列已知问题 |

## 依赖与前置

- v3 已合并（`e84a65b`）：`principals.os_uid` 已存在且跨重启稳定，`principal_uid_seq` 从 30000 起。
- `.env` 的格式只支持 `KEY=VALUE` 与 `#` 注释；不执行 shell 展开。平台密钥名与受保护变量清单进技术设计。
- 验收环境：Linux + root/`CAP_CHOWN` + 可切换 UID 的 launcher（`setpriv` 或等价机制）；CI 的 Linux runner 或容器是权威环境。macOS 本机同 UID 只能验证路径与目录结构，不能证明隔离。
- 共享 DSH profile 的只读复用方式、launcher 具体命令、失败语义进技术设计；不在需求里锁实现。
- 现有 v3 目录由网关 UID 创建；v4 首次启动必须能修正，不能要求手工迁移。
