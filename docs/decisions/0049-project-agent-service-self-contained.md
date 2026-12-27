# 0049 · Project Agent 自包含迁入 services 并通过已发布 Lattice SDK 接入网络协议

- **状态**：已接受（2026-12-27，所有者确认范围与开放问题后实现落地）；其中决策 1 中复制 core 源码/资源与 core 暂留重复的部分、决策 2 中零 core Maven 坐标与 service POM 资源映射/迁移打包方式、决策 5 中 portal 构建源路径描述、决策 6 中“后续 core 删除与重复源码清理另立单元”以及后果中的重复源码描述由 [ADR 0050](0050-core-shared-kernel-and-two-services.md) 取代（2026-12-27，v46 PR #91 返工）；决策 1 中迁入 `services/project-agent`、决策 2 中 Spring Boot parent/artifactId/主类/version 与 `web/src` 单一来源、决策 3（SDK 1.2）、决策 4（契约/兼容差异）、决策 5 的凭据注入原则与决策 6 对 ADR 0047 的契约语义替代继续有效
- **日期**：2026-12-27
- **相关**：[ADR 0047](0047-project-agent-instance-boundary.md) · [v44 需求](../versions/v44-project-agent/prd.md) · [v44 技术设计](../versions/v44-project-agent/technical-design.md) · [v46 需求](../versions/v46-project-agent-sdk/prd.md) · [v46 技术设计](../versions/v46-project-agent-sdk/technical-design.md)

## 背景

ADR 0047 把 v44 Project Agent 放在 `core/project-agent/`，以 `moss-harness`/`moss-application` 等 core Maven 坐标复用内核，并自带 `GatewayClient` 维护入站协议（WSS、hello/心跳/重连、epoch、catalog、command、事件）。随后：

1. 所有者计划最终删除 `core/`，Project Agent 不能继续依赖 core 模块或与 core 同一反应堆构建；
2. Lattice 独立仓库已把 Agent Network 协议（含 v44 适配所需能力）沉淀为 Java SDK；2026-12-27 发布的 `cn.grandtheory:lattice-sdk:1.2.0` 提供 `LatticeNode`、`CommandDecision`/`beforeAck`、严格 `event_ack`、完整命令帧校验与 `error` 帧处理；
3. 继续在 Moss 维护一份自研 Gateway 协议客户端会与 Lattice 协议实现漂移。

需要决定：Project Agent 的源码归属与构建边界、入网协议实现来源、与既有 v43/v44 外部契约的关系，以及过渡期 core 与源码重复的处理方式。

## 决定

1. **Project Agent 迁入 `services/project-agent/` 并自包含**。`core/project-agent/` 的 `src/main`、`src/test` 与资源整体迁到 `services/project-agent/`；同时在 service 内复制运行所需的 core `src/main` 源码与资源（`domain`、`application`、`adapters/{dsh,filesystem,postgres}`、`harness`），保持原包名 `io.github.grandtheory.moss.*`。不复制 core 既有测试类。`core/project-agent` 模块从 `core/pom.xml` 移除；`core/domain`、`application`、`adapters`、`harness`、`portal` 暂时保留一份重复源码，供 portal 使用，后续由所有者另立单元删除/迁移。
2. **service 独立构建，零 core Maven 坐标**。`services/project-agent/pom.xml` 以 `org.springframework.boot:spring-boot-starter-parent:4.1.1` 为 parent，不继承 `moss-parent`，不依赖任何 `io.github.grandtheory:moss-*` 制品；可执行 jar artifactId 仍为 `moss-project-agent`，主类仍为 `ProjectAgentMain`，version `0.1.0-SNAPSHOT`。DSH 插件 `moss-model-router.mjs` 仍以 `web/src` 为单一来源，由 service POM 的资源映射打入 classpath `dsh/`；数据库迁移 SQL 随搬入的 postgres 源码打包，资源脚本留在各自唯一家。（零 core Maven 坐标、资源映射与迁移打包方式已由 ADR 0050 取代：现依赖同版本 core 制品，资源由 core jar 提供；parent/artifactId/主类/version 与 `web/src` 单一来源继续有效。）
3. **入网协议只消费已发布的 Lattice Java SDK 1.2.0**。通过 Maven 仓库 `https://maven.pkg.github.com/grandtheory/lattice`（id `github`）解析 `cn.grandtheory:lattice-sdk:1.2.0`，不复制/fork SDK 源码、不加 submodule、不修改 Lattice 仓库。删除 Moss 自研 `GatewayClient`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound`、`JdkWebSocketTransport` 及旧协议测试；`CatalogResponder` 实现 `CatalogHandler`，`CommandDispatcher` 实现 `CommandHandler`（用 `beforeAck` 的 `RESULT_ONLY`/`ACK_ONLY`/`ACK_AND_HANDLE` 对齐终态重投、执行中重投与关闭窗口语义），`EventPublisher` 实现 `EventReplayHandler` 并经 `LatticeNode.publish` 统一发送实时与回放事件，`HealthServer` 读取 `LatticeNode` 状态，`ProjectAgentRuntime` 装配 SDK `LatticeNode` 并保持既有优雅关闭顺序。若后续发现通用能力缺口，在 Lattice 仓库按标准流程立项发版，不在 Moss 内 fork/patch。
4. **v43/v44 对外契约与业务语义保持不变**。`agentType=moss.project-agent`、L0/L1 hello 字段（不发送 `listed`，`capabilitySummary`/`capabilities` 同值）、L2 固定顺序 14 个 operation 与 `sourceRef` 可见性策略、L3 14 个 operation/错误信封/幂等/deadline/每会话串行/DSH 取消与恢复、事件先持久化再发送/每流 sequence 递增/订阅游标重放/跨进程重启恢复、`--agent-*`/`MOSS_PROJECT_AGENT_*` 配置与受保护凭据文件规则、回环 `/healthz` 均沿用。SDK 1.2 带来的协议边界差异已由所有者接受并记录在 v46 技术设计：非法 `deadlineAt`/畸形命令帧返回 `error E_VALIDATION` 而非 ack+result、非对象 `headers` 由 SDK 前置拒绝、关闭窗口失败改用 `resultOnly`、失败 result 顶层 `error` 附带 `retryable`、gateway URL 回环判定与路径归一对齐 SDK（仅 `localhost`/四段 `127.*`/`::1` 可 `ws://`，空/`/` 路径归一为 `/ws/agent-gateway`）、catalog 不可用由 SDK 返回 `operations: []` 与 `E_UNAVAILABLE`、结果帧预算预留 1KiB headroom、`StreamEvent` 身份字段 trim、SDK pending 上限 10,000（超窗 oldest 驱逐后本进程内不再补发，DB 重放受 Gateway 已有 seq 约束）、4403 与 `hello` 阶段 `E_UNAUTHORIZED`/`E_NOT_FOUND`/`E_UNSUPPORTED` 一样 fatal 停止重连。
5. **凭据只经环境/受保护配置注入**。本地通过 `~/.m2/settings.xml` 的 server id `github` 提供具 `read:packages` 的 token；CI 通过仓库 secret `LATTICE_PACKAGES_TOKEN`（缺失时回退 `github.token`，job 权限含 `packages: read`）配置 Maven server；token 不入库、不写日志、不出现在错误或健康响应中。`ci.yml` 新增 `services/project-agent` 独立构建与 PostgreSQL 测试执行断言；`staging-build.yml` 分别构建 portal（core）与 project-agent（service），jar 断言/上传改到 `services/project-agent/target/`；部署目标目录与启动脚本不变。（其中 portal 构建源路径已由 ADR 0050 改为 `services/portal`；凭据注入原则继续有效。）
6. **对 ADR 0047 的替代范围**。ADR 0047 决策 1 中“Project Agent 位于 `core/project-agent`、依赖 `moss-harness`/core Maven 坐标并与 core 同反应堆”的部分由本 ADR 替代；ADR 0047 关于对外契约、`sourceRef` 最小策略、事件先持久化、会话/事件业务事实归属 core 模型与 v44 业务语义的决定继续有效（搬入 service 后源码语义保持一致）。后续 core 删除与重复源码清理另立单元（已由 ADR 0050 取代）；`.dev-sop/profile.md` 的验证命令补充 `services/project-agent` 由所有者更新（agent 只提议）。

## 理由

- 自包含 service 让 Project Agent 可独立构建/发布/测试，为后续删除 `core/` 解除阻塞；只搬 main 源码避免把 core 既有测试维护两份，service 自身测试继续守 v44 契约。
- 直接消费版本固定、已发布到 GitHub Packages 的 Lattice SDK，入网协议（WSS/hello/心跳/重连/epoch fencing/严格 ack/帧校验）归属协议实现方，Moss 只保留实例业务与薄适配，减少双份协议漂移。
- 用 `CommandDecision.beforeAck` 表达既有 v44 的终态/在途重投语义，无需 Moss 再维护 ack 发送和结果帧协议；事件统一经 `publish` 交由 SDK 管理 pending 与重连补发，避免回放/实时两条通道在重连时倒序。
- 先保留 core 中重复源码并由 `ProjectAgentArchitectureTest` 守门（内层不依赖 `projectagent` 或 Lattice SDK、legacy Gateway 类已删除），使迁移可独立验证，不把 core 删除与 portal 迁移混入同一单元。

被否掉的方案：

- **继续留在 `core/project-agent` 或依赖 core Maven 坐标**：与所有者最终删除 core 的计划冲突，且 service 无法脱离 core 反应堆独立构建；
- **把 core 源码做成 jar 依赖或 git submodule 给 service**：仍引入 core 坐标或构建耦合，无法达到“完全去掉 core 依赖”；
- **把 Lattice SDK 源码复制进 Moss 或 fork/patch**：违反公开代码与单一协议事实源，SDK 能力缺口应在 Lattice 仓库发版；
- **继续维护自研 GatewayClient 只替换部分协议**：双份协议实现易漂移，已发布 SDK 1.2 已覆盖所需边界语义。

## 后果

- `services/project-agent/` 成为 Project Agent 唯一源码家；`core/` 内 domain/application/adapters/harness 暂时保留一份重复源码供 portal 使用，删除 core 时不再影响 Project Agent。（重复源码已由 ADR 0050 消除，portal 已迁至 `services/portal`。）
- 构建与流水线：`mvn -B -ntp -f services/project-agent/pom.xml verify` 独立运行；`mvn -B -ntp -f core/pom.xml verify` 回归 core 保留模块；CI/staging-build 增加 GitHub Packages 凭据配置与 service 构建；未配置 `LATTICE_PACKAGES_TOKEN` 且 `github.token` 无 `read:packages` 时 service 构建无法解析 SDK，属已知部署前置。
- 对外契约零变更；兼容性差异（非法帧/headers 校验/关闭窗口结果帧形状、catalog 不可用 `operations: []`、结果预算 headroom、pending 上限与驱逐边界、fatal 关闭码集合及 hello error fatal）由适配测试与已知问题记录覆盖，调用方按既有 HTTP/WS 契约无需改动。
- 已知 SDK 1.2 边界（记录在 [v46 技术设计](../versions/v46-project-agent-sdk/technical-design.md) 的「SDK 1.2.0 已知边界」，不在本仓 fork/patch SDK）：pending 10k 驱逐后不能同进程 DB 补发；重连 `flushPendingEvents` 与 `publish` 存在低概率时序竞争可能丢事件；`flushPendingEvents` 在传输接收线程同步发送并持锁；Gateway `event` error 帧会移除 pending，Moss 不自动重试。后续如需修复，在 Lattice 仓库另立版本发布。
- 安全边界不变：凭据只经环境/受保护文件注入；`sourceRef` 仍只信任网络层注入的顶层原值；健康端点仍仅回环、不返回凭据；`.dev-sop` 验证命令提议交付所有者确认。
