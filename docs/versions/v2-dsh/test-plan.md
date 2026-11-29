# v2 测试方案

## 环境

- JDK 25 + Maven 3.9+。
- CI 不访问真实 DSH、不注入密钥；依赖从 Maven Central 拉取。
- 真实一轮需要 `npx`、一个包含 `profiles/moss-poc` 的共享 DSH_HOME、以及 `XIAOMI_API_KEY`，只在服务器手动执行。

## 命令

```bash
python3 scripts/check_docs.py
mvn -B -f core/pom.xml verify
```

## 测试层次

| 层 | 测什么 | 位置 |
|---|---|---|
| JSON-RPC | 换行帧、请求/应答、通知、超时、EOF 失败 pending | `JsonRpcConnectionTest` |
| 事件映射 | completed / error / interrupted / aborted / 未知 kind / 重复终态 / 跨轮迟到 | `TurnBridgeTest` |
| 进程与工厂 | 脚本化 DSH 一轮、错误终态、握手后事件、resume（缺失/被拒）、崩溃、慢握手、压缩、崩溃后替换 | `DshTurnContractTest` |
| 启动模型 | patch 内容与幂等、`--patch` 命令、profile bundle/key 预检、内置 profile 放行边界 | `DshRuntimeFactoryTest` |
| 环境 | 白名单继承、HOME/TMPDIR 重定向、密钥只按名字注入 | `DshEnvironmentTest` |
| 路径 | 归属链 → 绝对路径；停用 Principal / 结束会话 / 错配 Workspace 被拒绝 | `SessionRuntimeLocatorTest` |
| CLI | `MossHarness` 成功/失败退出码 | `MossHarnessTest` |
| 架构 | 依赖方向 | `ArchitectureTest` |

## 脚本化 DSH

`FakeDshMain` 读 stdin、写 stdout，场景由第一个参数决定：

| 场景 | 行为 |
|---|---|
| `happy` | `turn/start` → `assistant/message` → `turn/end completed` |
| `error` | `turn/end error`，原因在 `reason.error.message` |
| `crash` | 收到 prompt 应答前退出 |
| `crashAfterStart` | 发 `turn/start` 并回应答后退出 |
| `hang` | 回应答但不发终态 |
| `slowInit` | `initialize` 延迟 2 秒 |
| `ackFirst` | 先回应答，再异步发事件 |
| `requireResume` | 没收到 `session/resume` 就以错误终态收口 |
| `resumeMissing` | `session/resume` 返回 `session "…" not found` |
| `resumeBroken` | `session/resume` 返回其它业务拒绝（被占用） |

`DshSettings.commandOverride` 注入上述进程，CI 不依赖 npx。

## 验收映射

| 验收 | 用例 |
|---|---|
| 1 一轮返回正文与终态 | `DshTurnContractTest.happyPathReturnsFakeDshText`、`missingHistoryOnResumeStillStartsTheTurn` |
| 2 事件映射与失败收口 | `TurnBridgeTest` 全部；`DshTurnContractTest.errorTurnSurfacesAsFailedResult` |
| 3 超时 / 中断 / 崩溃 | `hangTimesOutAndClosesRuntime`、`crashAfterPromptAckFailsTheTurnWithoutWaitingForTimeout`、`crashedProcessFailsPromptAndRestartsNextTime`、`crashedRuntimeIsReplacedBeforeTheNextTurn`、`slowInitializeFailsAndClosesProcess`、`nonMissingResumeRejectionFailsStartup`；中断关闭见 `TurnServiceFailureTest.interruptionShutsDownRuntime` |
| 4 CLI 退出码 | `MossHarnessTest` |
| 5 环境白名单 / 密钥 | `DshEnvironmentTest`；脱敏逻辑（stderr）由代码评审确认 |
| 6 真实 DSH 一轮 | 已通过：2026-11-29 本机 xiaomi/mimo-v2.6-flash |
| 7 v1 回归 | 全量 `mvn verify` |

## 未覆盖

- 真实 DSH 只验证了单轮与工具清单；多轮续跑、真实 resume、真实压缩、崩溃恢复仍只有脚本化证据。
- stderr 脱敏没有自动化断言（依赖代码评审）。
- PG、UID 文件隔离、Tool Guard、并发多轮：不在本单元。

## 证据

```text
$ mvn -B -f core/pom.xml verify
domain:  Tests run: 12, Failures: 0, Errors: 0
harness: Tests run: 67, Failures: 0, Errors: 0
合计 79，BUILD SUCCESS
```

压缩的 `compaction/end`、`session.query.completed` 兜底与 error 分支分别由
`compactCompletesFromCompactionEnd`、`compactCompletesFromQueryCompletedWhenNoCompactionEnd`、
`compactErrorSurfacesAsFailure` 覆盖。

真实 DSH 一轮（本机，2026-11-29）：

```text
$ java -cp <classpath> io.github.grandtheory.moss.harness.MossHarness \
    --tenant t_default --account acct_alice --storage-root <临时目录> \
    --dsh-home ~/.config/moss/dsh-poc --provider xiaomi --model mimo-v2.6-flash \
    --api-key-env XIAOMI_API_KEY --prompt "用一句话介绍你自己"
我是一名运行在 DeepSeek Harness 中的编程智能体，可以帮你读写代码、执行命令、分析文件并完成各种软件开发任务。
exit=0
```

同一次会话里另跑一轮工具清单，DSH 报出 27 个模型工具（`read`/`write`/`edit`/`bash`/`subagent`/`workflow` 等），作为 v2.1 工具面基线的证据。
