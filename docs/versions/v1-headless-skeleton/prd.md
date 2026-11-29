# v1 headless 走通骨架

- 状态：已交付（2026-11-29）
- 交付单元：`v1-headless-skeleton`

## 做什么

在没有飞书、没有 PostgreSQL、没有真实 DSH 的情况下，把
`Tenant → Principal → Workspace → Agent → Session → Runtime` 这条链路用可测试的代码走通：

- 领域模型与归属规则；
- 应用层端口与用例；
- Runtime seam（`KernelPort` / `KernelRuntime` / `KernelRuntimeFactory` / `SessionKernelRegistry`）；
- harness 的内存实现与契约测试；
- 仓库开发 SOP、文档权威位置与 CI 校验。

## 不做什么

- DSH 真实进程（`adapters/dsh` 只有 `package-info`）；
- PostgreSQL 持久化与 Flyway；
- 每 Principal UID 的文件隔离、目录权限、setuid；
- Tool Guard、审批、账本；
- 飞书渠道、管理后台、SubAgent 调度；
- Maven Central 发布。

## 验收

| # | 验收标准 | 证据 |
|---|---|---|
| 1 | 账号进入后得到完整归属链 | `HeadlessWalkingSkeletonTest.accountGetsFullOwnershipChain` |
| 2 | 重复进入复用同一 Principal / Workspace / Agent / Session | `HeadlessWalkingSkeletonTest.secondEntryReusesPrincipalWorkspaceAgentAndSession` |
| 3 | 两个 Principal 不共享 Workspace / Agent / Session / UID | `HeadlessWalkingSkeletonTest.twoPrincipalsNeverShareWorkspaceAgentOrSession` |
| 4 | 伪造上下文在启动 Runtime 前被拒绝 | `HeadlessWalkingSkeletonTest.forgedContextIsRejectedBeforeRuntimeStarts` |
| 5 | 停用租户 / Principal 无法进入 | `suspendedTenantIsRejected`、`disabledPrincipalCannotReenter` |
| 6 | 同一 Session 复用 Runtime，不同 Principal 不共享 | `sameSessionReusesOneRuntime`、`differentPrincipalsGetDifferentRuntimes` |
| 7 | 并发首次进入只产生一个 Principal / Workspace | `concurrentFirstEntryYieldsOnePrincipalAndOneWorkspace` |
| 8 | 超时 / 中断会关闭 Runtime | `TurnServiceFailureTest` |
| 9 | 依赖方向由 ArchUnit 守住 | `ArchitectureTest` |

未覆盖：文件 `EACCES`、Tool Guard、账本；见「不做什么」。
