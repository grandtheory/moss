# v1 测试方案

## 环境

JDK 25 + Maven 3.9+；无外部服务，无数据库。

## 命令

```bash
python3 scripts/check_docs.py
python3 scripts/next_number.py --claim 0002
mvn -B -f core/pom.xml verify
```

## 用例映射

| 验收 | 测试 |
|---|---|
| 完整归属链 | `TenancyRulesTest`、`HeadlessWalkingSkeletonTest.accountGetsFullOwnershipChain` |
| 重复进入复用 | `HeadlessWalkingSkeletonTest.secondEntryReusesPrincipalWorkspaceAgentAndSession` |
| Principal 隔离 | `HeadlessWalkingSkeletonTest.twoPrincipalsNeverShareWorkspaceAgentOrSession` |
| 伪造上下文拒绝 | `HeadlessWalkingSkeletonTest.forgedContextIsRejectedBeforeRuntimeStarts` |
| 停用主体拒绝 | `TenancyRulesTest`、`HeadlessWalkingSkeletonTest.suspendedTenantIsRejected`、`disabledPrincipalCannotReenter` |
| Runtime 复用 | `HeadlessWalkingSkeletonTest.sameSessionReusesOneRuntime`、`differentPrincipalsGetDifferentRuntimes` |
| 并发首次进入 | `HeadlessWalkingSkeletonTest.concurrentFirstEntryYieldsOnePrincipalAndOneWorkspace` |
| 超时 / 中断 | `TurnServiceFailureTest` |
| Runtime 失败语义 | `SessionKernelRegistryTest` |
| 依赖方向 | `ArchitectureTest` |

## 未覆盖与原因

- 文件 `EACCES`：没有文件适配器与 UID 切换。
- Tool Guard allow / deny / ask：没有实现。
- PostgreSQL 持久化：未接入。
- 真实 DSH 一轮：`adapters/dsh` 未实现。

## 证据

本机执行 `mvn -B -f core/pom.xml verify`：`Tests run: 34, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`。CI 会复跑同一命令。
