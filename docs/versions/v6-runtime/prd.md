# v6 运行入口与生命周期 · 需求

- 状态：需求已确认（所有者，2026-11-30）；按“收窄 v6”基线
- 上级：[架构总览](../../architecture/overview.md)、[代码地图](../../architecture/code-map.md)
- 安全边界：[ADR 0001](../../decisions/0001-security-boundary.md)
- 入口分层：[ADR 0005](../../decisions/0005-remote-access-boundary.md)
- 上一单元：[v5 Agent 配置](../v5-agent/prd.md)

## 用户与场景

Moss 的所有者/运维者要把内核当成一个**长期运行的服务**来用：进程启动后不再退出，不同 Principal 的会话可以同时跑；部署或重启时不能把在途回答丢掉，也不能留下孤儿 DSH 进程；空闲会话不能一直占着 Runtime，用户点 Stop 或会话结束时 Runtime 要能干净退出。

现在只有 `MossHarness`：账号进入 → 起 DSH → 跑一轮 → 退出。每轮都要重新装配、重新启动进程，不能承载渠道、不能并发、没有 idle/stop/优雅停机。渠道单元如果直接接在它上面，入口层写完就要重写。

本单元先把“宿主”做出来：一个可嵌入的 `MossServer`，以及一个长驻的 `moss serve` 进程；渠道、定时任务、管理面后续都接在它上面，而不是各自造一套 Runtime 注册表。

## 复用边界（先定死，避免重造 DSH）

| 能力 | 归谁 | 本单元怎么做 |
|---|---|---|
| 会话持久化、resume、历史、压缩、投影 | DSH | 直接用；Moss 不建会话存储、不做压缩 |
| 审批、权限预设、沙箱 | DSH | K3 接 `approval/request` 与 permission presets；v6 不造审批 |
| 定时任务、后台作业 | DSH `dsh-schedule` / `dsh-jobs` | 以后复用；v6 不造队列/调度器 |
| 多租户身份、归属链、PG 元数据、每 Principal UID | Moss | 本单元继续由 Moss 拥有 |
| 进程何时起/停、idle 回收、SIGTERM 收尾、渠道入口 | Moss | **本单元唯一新增的内核能力** |
| 长驻 Web Host / HTTP API / SSO | 暂不做 | DSH Web Host 是单 owner、进程 token、Typert 内部协议，没有 Java 客户端；接入需先 spike，不在 v6 |

为什么不是“每 Principal 起一个 DSH Host”：DSH Host 的远程 API 是给它自己的 Web/Desktop 客户端用的，鉴权是单进程 token，不是多租户身份；Moss 是 Java，接 Typert 要么写协议客户端，要么加 Node sidecar。更关键的是，SDK 的 `initialize` 只有一条模型路由，`session/resume` 会把它写成该 Session 的选择；要做到 v5 的 per-Session 模型选择，只能一个 Session 一个进程。因此 v6 保留 SDK stdio 适配器，只补 SDK 缺的进程生命周期。

## 入口边界

本单元**不暴露公网 HTTP、不做前端、不做管理 UI**。运行入口是一个进程内应用服务：

```text
渠道 / CLI / 将来的 HTTP 适配器
        ↓ 调用
TurnGateway（application）
        ↓
TenancyService → TurnService → SessionKernelRegistry → DSH
```

`moss serve` 是宿主进程的外壳：装配 `MossServer`、安装信号处理、输出生命周期日志；它不监听公网端口。渠道单元再决定是进程内嵌入 `MossServer`，还是加一个传输层适配器。

远程访问（个人电脑通过鉴权访问云端 Agent）不在本单元：按 [ADR 0005](../../decisions/0005-remote-access-boundary.md)，它放在 v8，用 HTTPS + SSE、异步 turn、OIDC/设备码映射到 Principal；v6 保持 `stop`/`endSession` 与终态语义独立，v8 在网关外增加 turnId/事件流，不重写宿主。

## 范围

### 做

1. **TurnGateway 应用服务**：`submit` 完成“账号身份 → Tenant/Principal/Workspace/Agent/Session → 一轮 DSH”，返回 `TurnResult`；`stop(context)` 关闭 Runtime 但不结束 Session；`endSession(context)` 结束 Session 并关闭 Runtime。v6 只做阻塞实现，不落 turnId/事件存储。
2. **MossServer 宿主**：持有 `TenancyService`、`TurnGateway`、`SessionKernelRegistry`、`IdleRuntimeReaper` 与健康探针；提供 `start`、`submit`、`stop`、`endSession`、`health`、`close(grace)`。stores 由 `MossAssembly` 持有，并在 server 关闭后释放；不再单独增加 `SessionLifecycle` 层。
3. **`moss serve` 长驻进程**：从参数/环境装配 PG（或内存回退）、storage root、DSH 设置；处理 SIGTERM/SIGINT，按宽限期优雅停机；输出结构化生命周期日志。
4. **空闲回收**：Runtime 空闲超过配置阈值（默认 30 分钟）后关闭；不回收正在跑一轮的 Runtime；下一轮按原 session resume。回收只关进程，不删 Session。
5. **显式 stop**：按 context 关闭 Runtime，不结束 Session；在途轮次以 `TurnResult.Status.STOPPED` 收口；下一轮重新启动并 resume。
6. **会话结束闭环**：`endSession` 先标记 Session ENDED，再关闭 Runtime 并清掉该 Session 的 runtime/generation/idle 元数据；admission lock 只在宿主 `close` 时统一移除。结束后的 Session 不能续跑。
7. **健康与可观测**：`MossServer.health()` 返回 stores 可用性、Runtime 数、在途 turn 数、closing 状态；turn 日志带 sessionId/runId/status，Runtime 生命周期日志带 sessionId；`moss serve` 周期性输出 health。
8. **v5 遗留三件**：清理 `runtimeGenerations` 启动失败残留；patch 测试加真实 YAML 解析；PG 迁移测试补“已有 sessions 在重复 migrate 后仍在”。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 公网 HTTP/管理 UI/前端 | 传输层与鉴权是独立一层；v6 先把宿主契约定稳 | v8 远程访问 / 管理面单元（见 ADR 0005） |
| DSH Web Host / Typert API 接入 | 单 owner、进程 token、无 Java 客户端；先 spike 再定 | 远程入口 spike 或 v8 评估 |
| 自造 session 存储/压缩/历史 | DSH 已封装；Moss 只存归属与用户意图 | 永不重复实现 |
| 自造审批/权限/沙箱 | DSH 已有 `approval/request` 与 permission presets | K3 接入 |
| 自造定时任务/作业队列 | DSH `dsh-schedule` / `dsh-jobs` 已有 | 调度单元复用 |
| 远程访问的 OIDC/设备码、SSE、配额 | 属于 v8 远程入口；v6 只保留接缝 | v8 |
| 飞书/其他渠道 | 宿主先稳定，渠道接在 `MossServer` 上 | 渠道单元 |
| 工具白名单、审批、审计账本 | 属于工具治理，需要审批 UI 一起设计 | K3 |
| 长期记忆 | DSH 没有内置记忆包，存储另立单元 | 记忆单元 |
| 多实例 lease/fencing | v6 单实例；多实例需要租约与 fencing token | K4/部署多实例时 |
| 崩溃后的孤儿 DSH 进程清理 | 需要可靠的进程身份/租约；v6 只保证优雅停机无孤儿 | K4 |
| 每 Principal 多 Runtime 并行（同一 Session 多轮并行） | 一个 Session 一个在途轮次是现有契约 | 有明确需求时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/application/TurnGateway.java`（新增） | **是**（application） | harness、渠道、未来入口 |
| `core/application/port/TurnResult.java`（新增 STOPPED）、`KernelPort`/`KernelRuntime`（stop 语义） | **是**（共享端口） | 所有 Runtime 实现 |
| `core/application/SessionKernelRegistry.java`（idle 元数据、stop、reapIdle） | **是**（共享行为） | TurnService、生命周期 |
| `core/adapters/dsh/DshRuntime.java`、`TurnBridge.java`、`DshKernelRuntime.java`（stop 收口） | 否 | DSH 适配器 |
| `core/harness/MossServer.java`、`MossAssembly.java`、`IdleRuntimeReaper.java`、`MossServe.java`、`MossConfig.java`（新增） | 否 | 运维/渠道宿主 |
| `core/harness/pom.xml`、`logback.xml`、`logback-test.xml`（运行时日志后端） | 否 | 宿主/CLI 日志 |
| `core/harness/MossHarness.java`（改用共享装配，保持一次性 CLI 行为） | 否 | 既有 CLI |
| `core/harness/src/test/` 生命周期与并发用例 | 否 | 测试 |
| `docs/versions/v6-runtime/`、`docs/architecture/`、`docs/decisions/` | 否 | 文档 |
| v5 遗留：`SessionKernelRegistry.java`、`DshSessionPatchTest` + dsh 测试依赖、`PostgresMigrationTest` | 部分是（注册表） | 测试/运行时 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 一个 `MossServer` 连续服务两个 Principal 的多轮请求，结果与各自 Agent 配置一致 | 两个 Principal 的 reply/patch 不串；provider/model 分离由 v5 的 `AgentConfigurationTest.twoPrincipalsKeepTheirOwnDefaults` 覆盖 | T1 |
| A2 | 两个 Session 的 turn 可并行；同一 Session 的第二个并发 turn 在第一个结束前按 busy 拒绝 | 并发提交，断言时间重叠与错误类型 | T2 |
| A3 | Runtime 空闲超过阈值后被关闭；下一轮启动新 Runtime 并 resume 同一 session；正在跑的 turn 不被回收 | 短阈值 + 脚本化 DSH，断言 shutdown/新 initialize/resume | T3 |
| A4 | 显式 stop 关闭 Runtime：在途 turn 以 `STOPPED` 结束，Session 未结束；下一轮 resume 成功 | 停一个空闲/在途 session，分别断言 | T4 |
| A5 | SIGTERM 走 shutdown hook 后不再接受新 turn；在途 turn 在宽限期内完成；宽限期后 Runtime 全部关闭、资源释放；正常停机无 DSH 子进程残留 | 进程级 SIGTERM 用例 + 宿主级 `close(grace)` 用例，检查退出码、收尾日志与进程表 | T5 |
| A6 | health 返回 stores/Runtime/在途 turn 状态；turn 日志含 sessionId/runId/status，Runtime 生命周期日志含 sessionId | 断言 health 字段与日志行 | T6 |
| A7 | v5 三件遗留关闭：generation 不残留、patch YAML 可解析、旧 sessions 迁移后仍在 | 对应单测/迁移用例 | T7 |
| A8 | `MossHarness` 一次性 CLI 的 stdout、已文档化参数语义与退出码不变；未知 `--*` 参数仍 fail-closed；stderr 新增生命周期日志；v1–v6 现有测试全绿 | 现有回归 + `mvn verify` | T8 |

## 依赖与前置

- v5 已合并：`SessionKernelRegistry` 的 admission lock、`isBusy`、Agent 配置与 Session 模型选择可用。
- DSH 0.2.3-alpha.2 的 `session/resume`、`shutdown` 语义；SDK 没有逐会话关闭/取消，stop 仍是关闭进程。
- DSH SDK 的 `initialize` 只有一条模型路由，`session/resume` 会把它写成 Session 选择；per-Session 模型选择决定了一个 Session 一个进程。
- PG 与内存 stores 已就绪；`moss serve` 无 DB 配置时回退内存，仅用于开发。
- 文件隔离仍按 v4：单实例、每 Principal UID；`moss serve` 不改变 UID 模型。
- 运行时只新增日志后端 `logback-classic`（health/生命周期日志输出到 stderr）；不引入 HTTP 服务、调度器、租约组件。YAML 解析只加测试依赖。
- v8 远程入口按 [ADR 0005](../../decisions/0005-remote-access-boundary.md)：HTTPS + SSE、异步 turn、OIDC/设备码。v6 的 `TurnGateway` 保持阻塞实现，但身份解析、stop 与终态语义独立；v8 在它外面加 turnId/事件/传输，不重写宿主。v6 验收不覆盖网络鉴权。
