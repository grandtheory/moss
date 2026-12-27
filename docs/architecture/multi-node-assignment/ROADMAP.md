# Moss · 多任务 Assignment 与多节点 · 全局路线图

> 仓库位置：`docs/architecture/multi-node-assignment/`
> 本地工作镜像：`/Users/lijinzhao/Developer/moss-roadmap/`（本文件仓库版为权威，镜像滞后时以仓库为准）
> 建立：2026-12-24
> 状态：已评审并作为 v37 目标基线；服从现有 `docs/architecture/overview.md` 的架构基线。
> 用途：跨版本的全局路线图与设计记录；版本 PRD / 技术设计 / 测试方案仍在各自的 `docs/versions/vN-*`。

## 当前状态

- **产品目标**：一个主会话管理所有项目、任务与会话；支持服务器与本地 Mac 等多个 Node 接入；用户只处理决定与验收。
- **架构方向**：Session-centric + Control 持有的 A2A Task 风格 Assignment 账本；**不建 WorkItem 层级，不建工单级工作区**；项目/会话/Assignment 绑定 `node_id`；本地 Node 主动出站 WSS；files/DSH JSONL/模型 key 留在节点。**只存控制事实，不存聊天正文**；Assignment 是内部账本，不暴露为用户明细。
- **当前阶段**：v37 已合并并上线生产（main `9c0e3ef`，PR #73）；v38（M2）PR #78 保持 Draft，作为节点入网资产记录；v39 暂停；v40 已完成/基线；**v41–v45 让给 Agent 协作架构重构（见 [`docs/architecture/agent-collaboration/ROADMAP.md`](../agent-collaboration/ROADMAP.md)）；其中 v42 网络服务、v43 发现协议、v44 Project Agent 已交付，Main Agent UI 聚合与跨 Principal 授权留待后续；原 v41 M4 后移 v47+（v46 为 Project Agent 独立服务化）**。
- **下一步建议**：按 [`docs/architecture/agent-collaboration/ROADMAP.md`](../agent-collaboration/ROADMAP.md) 推进 v41 → v42 → v43 → v44/v45；v46 为 Project Agent 独立服务化；v47+ 再按新会话模型重排 M3/M4。

## 全局架构与设计文档

| 文件 | 内容 |
|---|---|
| [`architecture-target.html`](architecture-target.html) | 总览版：目标架构、数据边界、一次 Assignment 时序、四阶段里程碑 |
| [`node-architecture-deep-dive.html`](node-architecture-deep-dive.html) | 深潜版：Ollama / Kubernetes / Nomad / Ray / Temporal / GitHub Actions / Buildkite / Coder / Orca / Super-agent / Claude Code 对比；节点协议、调度、A2A Task 账本（事实 / 派生状态 / 消费 / 数据模型）、失败矩阵、M1–M4 路线图 |

打开：

```bash
open docs/architecture/multi-node-assignment/architecture-target.html
open docs/architecture/multi-node-assignment/node-architecture-deep-dive.html
```

## 版本队列（按顺序清）

### [ ] S1 · 本地节点连通性 Spike

- **类型**：风险验证，不是正式版本；1–2 周；可与 v37 并行。
- **目标**：证明最难的链路：
  - `moss node` 出站 WSS 连接 Portal Node Gateway（配对 / 心跳 / 命令 ack）；
  - 本地 stock DSH Host（`127.0.0.1`）+ Node Bridge；Portal 能把 Prompt 经隧道送入本地会话并收到 turn 事件；
  - Portal 反代一个本地会话的 DSH HTTP/WS/SSE，浏览器能打开并交互；
  - 本地 SQLite 交付账本 + 重连 probe 一次。
- **闸门**：DSH 前端多 Host 切换、WS/SSE 反代与背压可用；否则先定 Portal 工作台壳 + 单 Host 视图方案，再动调度器。
- **状态**：已提交 PR #74（OPEN，本地 `spike/s1-local-node`）；待评审。
- **关联**：深潜页 `S1 · Spike` 章节。

### [ ] v37 · M1 · Assignment 地基

- **对应**：M1；单节点（内置 `server` 节点）先跑通全部语义。
- **前置**：S1 可并行；v37 需求已按新架构重写并锁定第 1 关（2026-12-24）。
- **范围**：
  - Node-aware 模型：内置 `server` 节点；`Project/Session.node_id`；`assignments` / `assignment_deliveries` / `assignment_reports`；`attention_items.assignment_id`；`session_events` 加 `assignment_id` / `source` / `message_id`；PG 迁移 + 内存契约。
  - 内部 `Moss Agent Envelope v1`（A2A 风格）；`session_continue` / `session_spawn` / `session_dispatch` 在 prompt 前建 Assignment；同 requestId 幂等；停止/清队/投递失败写 cancel 事实；Report 按 Assignment 幂等保存，不覆盖同 Session 其它委托；Attention 关联。
  - 事实 + 读取时派生 stage（不落 `status` 状态机）：QUEUED / DISPATCHING / RUNNING / WAITING_INPUT / REPORTED / CANCELLED / UNKNOWN；单节点内置适配器可立即 ack；重启对账；Control 读写接口；**v37-E 聊天流信封 block 展示层**（只见于既有聊天流，不新增页面/侧栏入口/引用回复）。
- **完成判据**：同 Session 两笔 Assignment 报告互不覆盖；重复 requestId / messageId / turn 事件幂等；取消事实正确；重启后 delivery / report / 迟到事件对账；旧 v27/v33/v34/v35 行为回归；聊天流仅对「旧前缀 + 末尾 canonical 信封」渲染 ASSIGNMENT/REPORT 卡片并隐藏内部 ID；无 WorkItem、无工单目录、无 Assignment 明细 UI。
- **当前工作区（临时）**：`/Users/lijinzhao/Developer/moss-v37-delegation-core`，分支 `feat/v37-delegation-core`。
- **状态**：PRD 与界面已锁定（2026-12-24）；v37-A/B/C/D/E 已实现并提交 PR #73（OPEN），第 6 关循环审计修复与全量验证见 PR。

### [ ] v38 · M2 · Node 入网与本地执行

- **对应**：M2；把 S1 生产化，本地 Mac 正式可用。
- **范围**：
  - 配对码、node token（只存哈希）、Node Registry、心跳、能力/版本/允许根上报、撤销；出站 WSS Node Gateway。
  - Node Agent + SQLite 交付账本/outbox；Node Bridge（本地回环兼容层）；stock DSH Host；本地 keys/tools/skills/浏览器。
  - `Principal × Node` workspace binding；Project/Session/Assignment `node_id`；Portal 经 Node Gateway 派发；Portal DSH Proxy 按 Session 路由。
  - 基础文件能力：只读列出/读取/下载允许根内项目与产物；不做自动同步。
- **完成判据**：Mac 配对后创建本地项目；服务端 MAIN 向本地 Session 派发并收到 Report；文件不出 Mac；浏览器从 Portal 打开本地会话；断线重连/撤销/内置 server 节点回归；版本不兼容 fail closed；越界路径拒绝并审计。
- **状态**：PR #78 保持 Draft（2026-12-25 决定不合并）；作为节点入网/Registry/确认/目录/文件 RPC 资产；新架构 v42 从 main 复用相关模块，不复用 iframe/本地 JSONL 真相假设。

### [ ] v39 · M3 · 并行调度与主会话总台（暂停）

- **对应**：M3；多任务、多节点真正可用。
- **范围**：
  - 持久化 Assignment 队列；每节点槽位、每 Principal 预算、人工优先槽、同 Session 串行、lease/ack/心跳；节点离线排队或 UNKNOWN。
  - MAIN 只协调不跑长任务；结构化 Report（ready / blocked / failed / dropped）与 Attention；Outbox 先落库再唤醒；审核/返工在同一 Session 新建 Assignment。
  - Portal 聚合项目/会话列表（节点徽标、本地/远端筛选）；活跃 Assignment 视图；待处理与审核闭环；coding skill 可选 worktree。
- **完成判据**：跨节点 3+ 并行 Assignment 按容量运行；同 Session 串行、队列、停止、取消可观察；Attention 回答恢复同一 Session；Report 恰好投递一次；重启不重复唤醒；worktree 仅 coding skill 启用。
- **状态**：暂停；等后续 Main Agent UI 聚合与跨 Principal 授权完成后，再按新会话模型决定是否重排到 v47+。

### [ ] v47+ · M4 · 可靠性与多端收口（原 v41，后移）

- **对应**：M4；断网、休眠、撤销、升级和多端通知都能解释。
- **范围**：
  - 节点休眠/崩溃/撤销、Portal 离线、重复命令、过期 lease、UNKNOWN 重连 probe；节点本地 outbox 补传。
  - Node 文件 RPC 下载/预览；git remote/branch 流转；跨节点不自动同步。
  - Android/Web 通知覆盖本地与远端任务；协议版本/最低版本、升级/回滚；指标、审计、恢复演练；`moss web` 单机兜底。
  - 安全加固：必要时 mTLS/节点证书轮换、限流、文件审计；仍无任意远程 shell。
- **完成判据**：双节点并行、单节点离线/重连、Portal 中断恢复用例通过；无重复执行；本地/远端任务都能通知到手机；跨节点取文件有审计；版本不兼容 fail closed；升级与恢复演练有记录。
- **状态**：未开始。

## 架构定案（已定方向）

1. **一个控制面**：Portal + PG；不做多控制面同步。
2. **节点主动出站**：Node Agent 主动 WSS 连 Portal；不要求 Tailscale / SSH / 公网端口。
3. **固定节点**：项目/会话绑定 Node，不自动迁移；离线时排队或待对账。
4. **Session-centric**：不建 WorkItem；Assignment 是持久追踪单位；worktree 由 coding skill 按需启用。
5. **中央调度 + 本地准入**：Portal 发 lease，节点持久化后 ack；心跳 + 重连 probe；不自动重发已投递任务。
6. **stock DSH**：节点仍跑原版 DSH Host；Node Bridge 只绑定回环地址；Portal 不改 DSH 内核。
7. **Control 拆两半**：Portal 管控制状态；节点管 DSH 会话/本地文件/运行事件；节点不直连 PG，Portal 不读节点磁盘。
8. **文件与密钥不出节点**：代码走 git，产物走 Node 文件 RPC；不做共享文件系统或自动双向同步。
9. **A2A Task 账本归 Control**：Control 是确定性系统代码，不是 Agent；委托方看状态、被委托方更新进度，双方经 Control 写同一份账本。内部信封 A2A 风格，外部 A2A Gateway 以后再做。
10. **内容与账本分离**：PG 只存 Assignment / Delivery / Report 等控制事实与摘要引用；聊天内容、消息卡和完整 Report 正文留在 DSH JSONL / artifact。人类直接聊天不建 Assignment，人工活动摘要 best-effort。

## 仍需拍板的细节

- [ ] 新项目默认节点：本地优先还是每次显式选择？（建议显式选 + 记住上次；本地在线默认本地，长任务选服务器）
- [ ] 默认槽位：每节点 2–3、每 Principal 3–5？（建议起步值，实测调整）
- [ ] 允许目录根：单个根还是多个根；本地 `moss node` 暴露哪些根？
- [ ] 本地节点多 Principal：建议首版一个本地节点只绑定一个 Principal；服务器节点继续 UID/POSIX 隔离
- [ ] 离线 TTL：QUEUED 长期等待还是超时提示？（建议可见、可取消、不自动改派）
- [ ] 升级策略：先手动升级 + 最低版本 fail closed；自动更新后续再做

## 清理规则（一个一个清）

- 每个正式版本 **一个 worktree / 分支 / PR**；开工前从 `origin/main` 建工作区，并在开工单写明路径。
- 版本 PRD、技术设计、测试方案随该 worktree 开发；合并后进入仓库 `docs/`，工作区回收。
- 合并、部署、审计、工作区回收都完成后，才在本文把对应项勾成 `[x]`，补日期与 PR 号。
- 本文件与 `architecture/` 的仓库权威副本在 `docs/architecture/multi-node-assignment/`；全局目录 `/Users/lijinzhao/Developer/moss-roadmap/` 作为工作镜像保留，镜像滞后时以仓库为准。
- 工作区删除必须经所有者确认（`git worktree remove`）。

## 备注

- `v36` 目前被本地分支 `feat/v36-workspace-files-export` 占用（无独有提交、无 PR、无远端分支；指向已在 `origin/main` 的提交）；`v38` 也有本地分支 `feat/v38-local-deployment`（领先 `origin/main` 多笔本地方案/实现提交，尚无 PR）；本路线图版本号按实际发布节奏可调整，是否继续或回收这些分支由所有者决定。
- 旧 v37 PRD 草稿（单节点 Delegation / 显式状态机）已被新的 A2A Task 账本设计取代；仅作历史参考，不能按旧稿开工。旧稿仅本地存档于 `/Users/lijinzhao/Developer/moss-roadmap/archive/v37-prd-draft-2026-12-24.md`，不入库。
- 在线 Artifact 发布受当前会话认证限制，未生成公网链接；本地 HTML 已完整可用。

## 调研参考

- Ollama：[FAQ](https://docs.ollama.com/faq) · [issue #9147](https://github.com/ollama/ollama/issues/9147) · [#6729](https://github.com/ollama/ollama/issues/6729)
- [Kubernetes · Cluster Architecture](https://kubernetes.io/docs/concepts/architecture/)
- [Nomad · Architecture](https://developer.hashicorp.com/nomad/docs/architecture)
- [Ray · Architecture](https://docs.ray.io/en/latest/ray-core/architecture.html)
- [Temporal · How Temporal works](https://docs.temporal.io/encyclopedia/architecture/how-temporal-works)
- [GitHub Actions · Self-hosted runners](https://docs.github.com/en/actions/reference/runners/self-hosted-runners)
- [Buildkite · The Buildkite agent](https://buildkite.com/docs/agent)
- [Coder · Architecture](https://coder.com/docs/admin/infrastructure/architecture)
- [Orca · Remote Orca Servers](https://orca.dev/docs/remote-servers) · [Ways to run Orca](https://orca.dev/docs/ways-to-run)
- [dsh-superagent-prototype](https://github.com/deepseek-ai/dsh-superagent-prototype)
- [Claude Code · Run agents in parallel](https://code.claude.com/docs/en/agents) · [Worktrees](https://code.claude.com/docs/en/worktrees)
- [A2A Protocol Specification](https://a2a-protocol.org/latest/specification/) · [A2A v1.0 Builder's Guide](https://aaif.io/blog/a2a-v1-0-a-builder-s-guide-part-1-discovery-tasks-and-clients)
