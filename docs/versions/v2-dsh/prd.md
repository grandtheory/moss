# v2 真实 DSH 接入

- 状态：已实现；真实 DSH 一轮已在本机跑通（2026-11-29）
- 交付单元：`v2-dsh`
- 上游：v1 headless 骨架、[ADR 0001 安全边界](../../decisions/0001-security-boundary.md)

## 做什么

把 `FakeKernelRuntime` 换成真实 DSH 子进程，让一轮请求从 CLI 进入、经归属链、由 DSH 执行、再把终态返回。

范围：

1. `adapters/dsh`：进程启动、stdio JSON-RPC、`initialize` 握手、`session/prompt`、`session/resume`、`session/query`（`/compact`）、`shutdown`。
2. `DshKernelRuntime`：实现 `KernelRuntime`（begin / reset / prompt / compact / shutdown），把 DSH 事件收成 `TurnResult`。
3. 启动上下文：Runtime 需要按 Principal 解析 cwd、sessions 根与 patch 文件；`DSH_HOME` 使用共享 baseHome（profile 不复制到每个 Principal）。现有 `KernelRuntimeFactory.start(sessionId)` 不带上下文，v2 通过新增查询端口解决，不改已合并的工厂签名。
4. `harness`：可运行的 `MossHarness` CLI，命令行参数给出租户、账号、DSH 版本/profile、共享 DSH_HOME、存储根，跑一轮并打印结果。
5. 测试：脚本化的假 DSH 子进程，覆盖握手、事件、超时、崩溃、重启；真 key 的手动一轮在服务器上做。

## 不做什么

- PostgreSQL 持久化与 Flyway（v3）。
- 每 Principal UID 的文件隔离、目录权限、setuid（v4）。
- Tool Guard、审批、账本。
- 飞书渠道、管理后台、SubAgent 调度。
- 流式 UI / 卡片；v2 只返回终态。
- 同一 Session 的并发多轮、lease / fencing。
- 正式部署与 CI/CD。

## 验收

| # | 验收标准 | 证据形式 |
|---|---|---|
| 1 | 脚本化 DSH 下，一轮返回正文与终态 | 契约测试 |
| 2 | 事件映射覆盖 `turn/end`、错误、用量；无终态时由 `TurnService` 超时收口，传输断开时以 FAILED 结果收口 | 契约测试 |
| 3 | 超时 / 中断 / 子进程崩溃会关闭进程并摘除 Runtime，下一轮重新启动 | 契约测试 + 真实进程强杀验证 |
| 4 | CLI 跑一轮成功退出 0，失败退出非 0 并打印原因 | 手动 + 测试 |
| 5 | 子进程只继承白名单环境变量，密钥不写日志 | 契约测试 / 代码评审 |
| 6 | 真实 DSH + key 跑通：单轮、多轮、resume、compact、崩溃重启 | 本机真实进程已通过（2026-11-29，xiaomi/mimo-v2.6-flash） |
| 7 | v1 的 34 个测试与 ArchUnit 约束仍全绿 | CI |

## 关键约束

- DSH 线协议没有单轮 cancel：Stop/超时都是 `shutdown`，下一轮由新 Runtime + `session/resume` 恢复。
- 一个 Session 一个 Runtime 进程；进程异常退出后注册表必须摘除。
- DSH 版本固定（当前 `0.2.3-alpha.2`），升级单独成单，不随 v2 漂移。
- 真实一轮需要 `XIAOMI_API_KEY`；CI 只跑脚本化假进程，真实一轮由人工在具备 key 的机器上执行。

## 风险

| 风险 | 影响 | 应对 |
|---|---|---|
| DSH 线协议随版本变化 | 适配器返工 | 固定版本；协议差异集中在 `adapters/dsh` |
| `npx` 首次拉包需要网络 | 本地/CI 起不来 | CI 用脚本化进程；真实环境预装，npm cache 放在共享 baseHome 下预热 |
| 事件终态不完整 | 一轮悬挂 | 超时 + 连接关闭时以 FAILED 收口 |
| 启动上下文解析错误 | Runtime 跑错目录 | 由应用层按 `(tenant, principal, workspace)` 解析，适配器只接收绝对路径 |
| 共享 baseHome 只读 | npx 写 cache、DSH 自动初始化内置 profile 都会失败 | 部署时保证服务用户对 baseHome 可写；只读安装目录不能直接当 `--dsh-home` |
| 内置 profile 与默认 provider 不配套 | `sdk`/`sdk-minimal` 只有 deepseek-official，默认 xiaomi 会在 `initialize` 被拒 | 用内置 profile 时显式传 `--provider deepseek-official --api-key-env DEEPSEEK_API_KEY`；`acp`/`web`/`headless` 直接拒绝 |

## 交付边界

到「CI 绿的 PR」为止；真实 key 的一轮证据附在 PR 里，未取得时在 PR 的「已知问题」里标明。部署、PG、UID 都不在本单元。
