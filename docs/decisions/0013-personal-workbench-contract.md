# 0013 · 个人工作台契约

- 状态：已接受（2026-12-06）
- 相关：[v13 契约版本](../versions/v13-agent-first/prd.md)、[数据模型](../versions/v13-agent-first/data-model.html)、[ADR 0001 安全边界](0001-security-boundary.md)、[ADR 0012 profile overlay](0012-principal-profile-overlay-and-home.md)、[AgentPackage 与 Promotion](0014-agent-package-and-promotion.md)、[Session 与存储](0015-session-and-storage.md)

## 背景

Moss 当前的入口是「一个门户 + 每个 HumanPrincipal 的 DSH Web Host」。人类已经有一个私有 Workspace、一个 Host 和多个 DSH Session，但这些能力没有产品契约：哪些是个人助理、哪些是共享 Agent、哪些只是 DSH 内部状态，边界不清。

v13 只交付契约，不写代码。第一个契约必须先把**个人工作台**定下来，因为：

- 它是每个员工已经有的东西，不需要先造一个新的 AgentPrincipal；
- 它是共创环境：营销流水线先在人的 Workspace 里跑通，才有东西可以固化成 Package；
- 它是采用入口：员工先用起来，才会需要分享、复用和网络。

Hermes 0.23 是一个能力参照，不是要复制的实现。个人工作台要有类似能力：对话、工具、记忆、技能、定时任务、通知、文件和产物；但内核仍是 DSH，产品层是 Moss。

## 决定

1. **个人工作台的身份就是 HumanPrincipal。**
   - 不创建 `PrincipalKind.AGENT`，不创建 AgentInstance，不需要 owner/grant。
   - 1:1 绑定现有 `Workspace` 和 DSH Host；`osUid`、`DSH_HOME`、`workspace/` 不变。
   - 个人工作台不共享、不对外服务、不能被其他 Principal 直接调用。
   - 未来如果需要「人离线也自主工作」的独立助理，另建 `AgentInstance(service_scope=personal, owner=human)`；那是 AgentPackage/Promotion 的事，不是本契约。

2. **复用现有对象，不新增 `Personal*` 表。**
   - `PersonalWorkspace` 是 `Workspace` 的产品视图，不是新实体。
   - `PersonalSession` 是 `Session` 的产品视图：`surface=personal`、`initiated_by=human`、`authority_mode=self`。
   - 个人工作台本身是 `Principal + Workspace + Host + Session` 的聚合视图，不落一张 `personal_workbench` 表。
   - 这样个人工作台和未来的共享 Agent 共用 Session/Workspace 语义，不会出现两套会话模型。

3. **个人工作台的能力契约**：

   | 能力 | 契约对象 | 必须成立 |
   |---|---|---|
   | 对话 | `Session` | 多会话并存、可恢复；`surface=personal`；正文在 DSH JSONL，元数据在 PG |
   | 文件 | `Workspace` + 文件 API | 只访问自己的 workspace；不提供整台服务器的文件浏览器 |
   | 工具 | Tool Guard + `tool_authorizations` | 默认最小权限；高风险动作走 Request；拒绝可审计 |
   | 记忆 | workspace 内的 memory/notes | 人和 Agent 都可读写；不进共享工作区，除非显式发布 |
   | 技能 | `SkillInstallation` | 版本化安装、可停用/回滚；权限随技能声明 |
   | 定时 | `Schedule` | durable、可见、可暂停；以人的身份执行；失败通知 |
   | 通知 | `Notification` | 渠道适配（飞书后续）；不假设渠道在线 |
   | 产物 | `Artifact` | 内容寻址、不可变、带 provenance；可下载/发布 |
   | 模型 | `SessionModelSelection` | 每 Session 可选；默认继承人的设置 |

4. **会话契约。**
   - PG 存 Session 归属与元数据；DSH JSONL 是执行日志，不是审计真相。
   - `Session` 必须能回答：谁发起、在哪个 workspace、哪个 Host、哪个 surface、什么 authority mode、当前状态、存储键。
   - 多会话可以并行；一个 Session 只有一个活跃 writer；跨 Host 的 writer 由 `session_leases` 约束（ADR 0015）。
   - 个人 Session 不能被其他 Principal 读取；这不是产品设置，是 `osUid + POSIX` 的硬边界。

5. **技能契约。**
   - 技能是能力包（指令 + 工具 + 资源），不是 AgentDefinition。
   - `SkillInstallation` 记录：技能 id/version、安装到哪个 Principal/workspace、启用状态、授权工具、批准人。
   - 安装/升级/停用/回滚都是显式动作；生产技能升级要 owner/operator 批准。
   - 技能不能静默扩大工具权限；工具权限仍由 Tool Guard 检查。

6. **定时与通知契约。**
   - `Schedule` 是产品对象，不是 DSH 内部 jobs 的别名；DSH jobs 是执行细节。
   - `Schedule` 记录：cron/一次性、时区、下一次运行、状态、发起人、最近结果、通知目标。
   - 定时任务以人的身份执行，不能越过人的权限；需要审批的动作仍走 Request。
   - `Notification` 记录渠道、目标、状态、去重键；飞书是后续 adapter，不是 core。

7. **个人工作台是 build plane。**
   - 人在自己的 Workspace 里与 Agent 共创一条流水线；产物可以是 prompt、skills、pipeline 草稿、评测样例。
   - 固化/导出走 [ADR 0014](0014-agent-package-and-promotion.md) 的 AgentPackage；个人工作台本身不创建 AgentInstance，也不发 grant。
   - 个人工作台的 Session 不能直接当作生产 Agent 的 Session；Package 必须带评测与 provenance。

8. **契约优先，v13 不写代码。**
   - 本 ADR 的对象、字段、状态机和不变量是后续实现的权威。
   - 实现偏离契约时，先改 ADR，再改代码。
   - v13 的验收是契约自洽与未来实现可映射，不是功能可用。

## 理由

- **先有个人工作台，再有共享 Agent。** 没有真实的个人使用，共享 Agent 只会变成演示。
- **不把助理变成 Principal。** 个人助理是人的 Runtime；单独建 Principal 会引入第二套身份、owner、grant、审计，收益很小。
- **复用 Session/Workspace。** 个人和共享 Agent 用同一套会话/存储语义，后续 Package/Promotion 不需要迁移会话模型。
- **Hermes 是能力清单，不是架构。** 复制 Hermes 的渠道/工具细节会把 DSH 内核绑死；先定能力边界，再选实现。

## 后果

- v13 只新增文档、ADR、数据模型与契约用例；不改 Java/TS，不新建 Principal/Host，不触发部署。
- v14 起的实现需要新增 `SkillInstallation`、`Schedule`、`Notification`、`Artifact` 的产品面，并复用现有 `Session`/`Workspace`。
- 个人工作台的 UI 可以是 Moss 产品壳，不必暴露 DSH 原生 Web UI；DSH 仍是执行内核。
- 个人助理不共享；共享 Agent 的能力来自 Package/Promotion，而不是把人的 Host 借给别人。
- 未决：Hermes 能力清单的最终取舍、飞书 adapter 的接口、`Schedule` 的持久化粒度、记忆文件的格式与保留策略。
