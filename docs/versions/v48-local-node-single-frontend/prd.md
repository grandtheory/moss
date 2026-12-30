# v48 · 本地节点与单前端本地会话 · 需求

> 状态：已确认（第 1 关，2026-12-28）
>
> 基线：`main` `f0088df`（含 v37 Assignment 账本、v44 会话标题/已读、v46 core/services 拆分）。可只读复用 `feat/v38-local-deployment`（PR #78）已验证的节点协议与执行实现，但本交付单元不继续携带其 iframe/独立节点 origin 方案。
>
> 目标：把服务器的 Control/Portal/数据面与本地 Mac 的 DSH 算力合起来，让主会话像调度服务器项目一样调度本地项目，同时让本地项目/会话在 Portal 中像服务器项目/会话一样被管理和打开。

## 用户与场景

- **谁在用**：在 Moss Web 中使用个人工作台的 Principal（服务器上有固定 MainSession，本机 Mac 上有本地项目和本地模型/工具）；以及负责 Portal、Control、Node Agent 与安全审计的维护者。
- **场景**：用户在本机运行 `moss node` 并完成一次性配对；在 Portal 中创建绑定到本机的项目和会话；在服务器的 MainSession 中把任务派发给本地项目会话并收到结果；在 Portal 工作台里直接打开本地会话、继续对话、停止当前轮、查看产物文件；Mac 离线、休眠、重连或被撤销时，工作台能解释发生了什么；项目文件、密钥、skills/tools、DSH JSONL 留在本机。
- **现在的问题**：
  - v37 只有内置 `server` 节点；没有 Node Registry、配对/撤销、心跳与出站 WSS 通道，本地 Mac 的算力不能正式接入。
  - v38 只完成了草稿级验证，且用 iframe + 独立节点 origin 在服务器上重新渲染本地 stock DSH 前端；在受限带宽下需要经隧道搬运完整前端资源，并引入 localStorage/多 Host 状态隔离与独立子域成本。这不是本版的目标形态。
  - v47 的 Lattice/Agent Network/Project Agent 方案引入了第二套项目/会话数据模型与只读接入，偏离“服务器统一控制与数据、只用本机算力”的原始目标，已归档，不在本版复活。
- **现在用什么替代**：服务器单节点（v37）；或本地手动开 DSH、SSH 到本机操作（产品不把 SSH/Tailscale/公网入站端口作为方案）。

## 产品定位（本版必须坚持）

1. **一个控制面、一个数据源**：Portal + Control PG 是项目/会话/Assignment/事件/审计的唯一事实源；本地节点不是第二控制面，不直连 PG，不另建一套本地项目/会话数据模型。文件、DSH JSONL、运行态、本地 skills/tools/浏览器与模型密钥留在节点。
2. **本地只提供算力与执行**：本地 Node Agent 主动出站 WSS；浏览器不直接访问本机节点；本地 DSH 仍跑 stock 实现并只监听 `127.0.0.1`。
3. **单一 Portal 前端**：本地项目/会话与服务器项目/会话共用同一个 Portal 工作台入口、项目树、会话视图与交互；不使用 iframe、独立节点域名或独立 DSH 前端壳，也不经隧道搬运本地 DSH 前端静态资源。
4. **本地节点首版绑定一个 Principal**：一个本地节点只服务一个 Principal；多 Principal 继续只用服务器节点（每 Principal UID + POSIX 隔离）。越权访问拒绝并审计。
5. **生产级鉴权与 fail closed**：浏览器走 Portal 既有 Principal 会话；节点走一次性配对码换取的 node token（Portal 只存哈希，Node 本机 0600 保存）；协议/最低版本不兼容、节点撤销、跨 Principal、跨节点、越界路径全部拒绝。
6. **绑定与幂等**：Project/Session/Assignment 固定绑定 `node_id`，不自动迁移、不静默改派；v37 Assignment/Report/Cancel 事实保持权威；节点 SQLite 只是本地交付账本/outbox，重复命令不重复执行/报告。
7. **主会话可控发起**：MainSession 创建项目/创建会话以及派发本地任务必须遵守既有确认/审计语义；不能绕过确认或把不可用节点伪装成可用。
8. **断线可解释**：本地节点离线/重连/重启/断网时，不静默丢单、不自动重放已终态任务；Portal 状态与错误可读，重连后按 probe 与迟到 Report 对账。

## 范围

### 做

1. **Node Registry、配对、凭证、心跳与撤销**
   - PG 持久化节点注册表、一次性短 TTL 配对码、token 哈希、`Principal × Node` workspace 绑定、默认节点偏好；在线/离线/不兼容/已撤销为派生状态而不是落库状态列。
   - 已认证 Principal 可生成/复制配对码，在本机运行 `moss node` 通过真实出站 WSS `/node-gateway` 完成 `node.hello` 配对，换取 `nodeId` + `nodeToken`；Portal 只存哈希，Node 保存 0600 凭据文件。
   - 节点列表、撤销、心跳、lastSeen、Moss 主目录只读展示与版本/能力上报；撤销立即断开并拒绝后续连接；协议/最低版本不兼容 fail closed；内置 `server` 节点保持既有行为。
   - 节点状态在心跳超时/断开/重连/撤销/版本变化后更新；`设置 → 节点` 可查看节点、生成配对码、撤销节点和保存默认新建项目节点偏好。

2. **本地 Node Agent 与 stock DSH 运行时（`moss node`）**
   - 本地启动入口：读取/写入本机凭据与节点配置（`Moss 主目录` 默认 `~/Moss`，仅节点本地可改；首次配对时在终端提示配置或由 `--moss-home` 指定，支持 `~` 展开；目录须为绝对路径、空目录或已有 `projects/` 的 Moss 主目录，拒绝系统目录/用户 home 本身及上级/与运行目录重叠；加入后固定，已配对节点缺失目录不自动重建），实际规范化路径随 hello/心跳上报 Portal 只读展示；连接 Portal、断线重连与心跳。
   - 启动并管理仅监听 `127.0.0.1` 的 stock DSH Host；本地回环 Bridge 使用每次运行随机 Bearer 秘密并拒绝未鉴权请求；不 fork/patch DSH。
   - 本地 SQLite 交付账本/outbox：命令先落账再 ack/执行；同一幂等键重复命令不重复执行；事件收到 ack 后才完成，重连补传未 ack 事件；重启后保留凭据/账本/outbox。
   - 只接受白名单命令（配对/心跳、派发、probe、会话/事件、隧道代理、只读文件 RPC 等），不开放任意远程 shell。
   - 本地模型密钥、skills、tools、浏览器、DSH JSONL、项目文件不向 Portal 上传或写入日志。

3. **统一的本地项目/会话模型与目录规则**
   - Project（Task）、Session、Assignment 继续保存在 Portal PG 并通过 `node_id` 区分服务器/本地；本地项目额外保存相对节点 `Moss 主目录` 的 `projectDir`。
   - 新建本地项目时目录按项目名称自动生成 `projects/<slug>`（保留中文/字母/数字，空白与标点转 `-`、连续合并、去首尾 `-`、最长 40 字符，空则 `project`；同节点冲突追加 `-2`、`-3`…），不提供用户目录输入；Node 校验相对路径在 `Moss 主目录` 内（拒绝绝对路径、`.`/`..` 段与符号链接逃逸）并自动创建缺失目录。
   - 新建项目节点优先级为「显式指定 > 默认节点偏好 > 服务器」；偏好节点不可用时提示并要求另选，不静默回退。已有项目/会话节点不因偏好变化而改变；本地项目/会话不自动迁移。
   - 本地项目/会话与服务器项目/会话共用同一套列表、状态、标题、已读、归档/删除/重命名等管理视图与接口语义；本地仅执行位置不同。

4. **MainSession 调度本地项目与本地执行**
   - 服务端 MainSession 通过既有 v37 Assignment/Control 语义向本地项目会话派发任务：prompt 前创建 Assignment，经 Node Gateway 下发 `assignment.dispatch`；Node 落账并 ack 后由本地 DSH 执行；turn 事件、Report、取消事实回传 Portal 并写入 v37 事实/事件归因。
   - 只做**在线定向派发**：节点离线、不兼容、已撤销或校验失败时返回明确错误，不创建等待执行的排队 Assignment、不改派；已派发后节点断线通过重连 probe 与迟到 Report 对账，不静默丢单、不重复执行/报告。
   - 同一 Session 多笔 Assignment 的 Report 互不覆盖；重复 `requestId`/`messageId`/命令幂等。
   - 本地人类用户直接停止当前轮（`aborted`/`user`）时以 `dropped` Report 收口本地 Assignment；服务端 v37 行为不变。
   - 本地会话在 Portal 可见最近轮次、运行中/待处理状态与完成简报，MainSession 可据此继续调度或唤醒。

5. **单一 Portal 前端与本地会话交互**
   - 工作台侧栏沿用现有「主会话 + 项目」树；本地项目与服务器项目并列，不新增顶层「本地 Agent」入口或第二套列表；项目行沿用现有单行结构，以图标/状态角标表达本地节点在线、离线、不兼容、已撤销、未知与服务器内置节点。
   - 点击本地项目会话不离开 Portal 工作台、不打开独立节点域名/iframe：在主工作区打开本地会话视图，能加载会话历史、发送 Prompt、接收流式回复/事件、停止当前轮、执行会话重命名/已读等会话管理；打开与切换时（服务器 ↔ 本地节点、本地节点 A ↔ B）不串上一个 Host 的会话状态、不落欢迎页。
   - 本地会话的历史与事件权威仍来自 Portal/Control 数据面；实时会话/轮次接口经 Portal 后端按 `sessionId → nodeId` 路由到本地 DSH，浏览器不接触 node token/DSH cookie，也不经隧道加载本地 DSH 前端静态资源。
   - 节点离线/不兼容/已撤销/未知时，项目/会话入口和本地会话视图显示可读状态与原因，禁用不可用操作但不隐藏项目、不假装在线；状态按 Principal/绑定权限隔离。
   - MainSession 创建本地项目/创建本地会话必须先出确认卡片（展示项目名称、描述、运行节点/所属项目与本次任务），用户可改可取消，确认前不创建项目/会话/Assignment；确认时再次校验节点在线与项目/任务合法；凭服务器一次性确认凭证执行，模型不能自行确认。

6. **只读本地文件面板**
   - 在项目目录（`Moss 主目录` + 相对 `projectDir`）内，对绑定该节点的项目/会话提供只读列目录、打开文件预览/流式读取；不提供写入、上传、删除、重命名或自动同步。
   - 拒绝 `..`、符号链接逃逸、绝对路径越界、主目录外路径、未绑定/跨 Principal 访问并审计；不把文件内容持久复制到 Portal。

7. **断线重连、恢复、审计与可观测**
   - Node Agent 重启、断网重连后能使用本地 token 重连、补传未 ack 事件、回答 probe；Portal 按 v37 事实对账，不自动重发已终态命令、不改派。
   - 配对成功/失败、在线/离线、撤销、派发接受/拒绝、重复命令命中、outbox 待补传数、probe 结果、隧道请求/字节/错误、文件 RPC 允许/拒绝等写入结构化日志/审计；不含 prompt 正文、文件内容、密钥与 token。
   - 更新 `docs/versions/v48-local-node-single-frontend/{prd,technical-design,test-plan}.md`、新 ADR、`docs/architecture/{overview,code-map}.md`、路线图与 README；生产部署与私有配置不在本版。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| Lattice、Agent Network、Project Agent 入网/发现/独立数据模型，或 v47 的 read-through 方案 | 本版坚持单一控制面与单一项目/会话事实源；v47 已归档为远端参考分支 | 若未来需要跨组织 Agent 网络，另立交付单元 |
| 旧 v38 的 iframe、独立节点 origin、embed ticket、NodeAssetCache、经隧道搬运本地 DSH 前端静态资源/postMessage 方案 | 新方向是单一 Portal 前端，只把会话/轮次/文件等后端能力路由到本地节点；避免重渲染第二套前端和带宽/状态污染问题 | 不作为本版方案；除非单前端技术方案被否决并重新决策 |
| 在服务器 Storage 保存本地 DSH JSONL 正文副本、自动双向文件同步、共享挂载 | 文件与 DSH JSONL 留在节点；只提供按需只读访问 | v40+ 文件流转若提出新需求 |
| 文件写入/上传/删除/重命名、git 自动推送、任意远程 shell/SSH/Tailscale/公网入站端口 | 安全边界与 v38 一致；节点只接受白名单命令 | 不适用或另行安全设计 |
| 本地节点多 Principal 共用、把模型密钥/skills/tools/浏览器状态上传 Portal | 首版一个节点绑定一个 Principal；个人 Mac 边界清晰 | 有多用户 Mac 需求时另行设计 |
| v39 调度器：持久化队列、每节点槽位、并发预算、优先级、lease 调度、离线排队、自动改派/自动重试 | 本版只做在线定向派发与单节点执行；队列与调度是独立复杂度 | 后续调度器版本 |
| 把 MainSession 移出服务器、节点间 Session 迁移/resume、`moss web` 单机兜底改造 | 主会话固定在服务器；项目绑定节点不自动迁移 | 后续版本视需要 |
| 替换或删除 v37 Assignment/Delivery/Report 事实模型、`SESSION_*`/`ResultPack`/`lastTurn` 既有读面 | v37 已锁定；本版只增量接入节点语义 | 读模型收敛时另行评估 |
| DSH 内核 fork/patch、修改 `@deepseek-ai/*`、强制每任务 worktree | 节点必须跑 stock DSH；worktree 由 coding skill 按需启用 | 不适用 |
| 自动升级/回滚、mTLS 证书轮换、限流、完整多端通知（Android dismiss/免打扰等） | 首版手动升级 + 最低版本拒绝；可靠性收口另立 | 后续可靠性版本 |
| 生产部署、preview/online 流水线、正式 DNS/证书与密钥变更 | 本仓开发到绿 PR；部署与密钥在私有仓/所有者流程 | 按发布流程由所有者决定 |
| 新增独立任务总台、Assignment 明细页、WorkItem/工单目录/第二控制面 | 保持现有工作台与 Session-centric 模型 | 后续总台需求另行评审 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain/...`：Node、Node 凭证/配对、workspace binding、Node 状态/能力/版本、确认提案/默认节点偏好等值对象与事件类型 | **是**（domain 共享面） | Control、Portal、Node Gateway、适配器、测试 |
| `core/application/...` 与 `port/`：NodeRegistryService、NodeGateway/NodeStore/NodeBindingStore、NodeAssignmentService、NodePreferenceService、ConfirmationService、MainWakeupService 等用例与端口 | **是**（application / port 共享面） | Portal、Control、适配器、测试 |
| `core/adapters/postgres/`：节点/配对/绑定/偏好/确认/唤醒 JDBC 实现与 `V15__nodes.sql`（以及必要的标题约束等后续迁移） | **是**（PG 存储/迁移） | 生产/预发部署、契约测试 |
| `core/harness/`：`MossWebControl` 本地会话元数据/运行态/标题/已读/待处理接入、Host 生命周期与相关测试 | **是**（harness 共享入口） | Portal/BFF、Host 插件、测试 |
| `services/portal/...`：`/node-gateway` Node Gateway、节点/配对/撤销/偏好/确认 API、按 `sessionId → nodeId` 的本地会话 HTTP/WS/SSE 后端路由、单前端工作台入口、只读文件 RPC、鉴权与审计 | **是**（Portal 共享面） | Portal 用户、Host 插件、节点 |
| `node-agent/`：`moss node` 入口、本地配置/凭据、出站 WSS 客户端、SQLite 账本/outbox、Bridge 鉴权、stock DSH Host 生命周期、项目目录校验/自动创建、隧道代理、文件 RPC 与测试 | 否（新组件，协议与 Control/Portal 对齐） | 本地 Mac、用户/运维 |
| `web/src/moss-workbench-client/`、`web/src/moss-runtime-plugin.mjs` 及相关 `web/src/moss-*.mjs`、`web/test/`：本地项目/会话列表与节点状态、单前端本地会话视图、确认卡片、默认节点偏好 | **是**（前端/Host 插件共享面；触及既有文件时按文件串行） | 所有 Principal |
| `docs/versions/v48-local-node-single-frontend/{prd,technical-design,test-plan}.md`、新 ADR `0052`、`docs/architecture/{overview,code-map}.md`、`docs/architecture/multi-node-assignment/ROADMAP.md`、`README.md` | 是（架构/决策/交付文档） | 所有人 |
| `core/adapters/dsh/`、`@deepseek-ai/*`、Android/TWA、`web/src/moss-notifications-client/` | 否（本版不改） | 不适用 |

## 多面对应

本版是多面产品：Portal Web、本机 `moss node`、Node Gateway/Control API、本地 DSH/Bridge/文件 RPC。每处操作对应如下（不改 Android/TWA 通知客户端）：

| 操作 | Portal Web UI | `moss node` / 本地 Node Agent | Control API / Node Gateway | 本地 DSH Host / Bridge / File RPC |
|---|---|---|---|---|
| 生成配对码、配对本地节点 | `设置 → 节点` 显示一次性配对码、节点列表、状态 | `moss node` 输入/读取配对码，出站 WSS `node.hello`，保存 0600 凭据 | 配对码/节点查询/撤销 API；`/node-gateway` 握手与心跳 | 启动 stock DSH Host、Bridge ready；不上传密钥 |
| 查看在线状态、版本、撤销节点 | 节点设置、项目行图标、本地会话视图显示状态/原因；可撤销 | 心跳、版本/能力/`Moss 主目录` 上报；撤销后断开 | 节点 API、hello/心跳校验、fail closed、审计 | 停止/拒绝本地命令；不暴露入站端口 |
| 新建/查看本地项目 | 新建项目弹窗选择运行节点；本地目录自动生成；项目树与服务器项目并列 | 校验相对路径在 `Moss 主目录` 内并自动创建目录 | 保存 Project/Session `node_id`、`projectDir`、偏好；拒绝越界/跨节点 | 仅只读/管理项目目录内容；不自动同步 |
| MAIN 向本地会话派发任务 | 现有聊天/确认卡流程；显示派发结果/失败原因 | 接收 `assignment.dispatch`，先落 SQLite 再 ack，经 Bridge 执行；outbox 回传 turn/Report | 创建 v37 Assignment、按 nodeId 路由命令、写 Report/事件并幂等 | stock DSH 执行 turn、产生事件；本地执行留在 Mac |
| 浏览器打开本地会话并交互 | 同一 Portal 工作台内打开本地会话：历史、Prompt、流式回复、停止、重命名/已读 | 经同一出站 WSS 承载会话/轮次/代理隧道到本地 DSH | 按 `sessionId → nodeId` 路由 HTTP/WS/SSE；鉴权/归属/离线错误 | stock DSH 127.0.0.1 提供会话后端；不搬运本地 DSH 前端静态资源 |
| 查看本地项目文件 | 本地会话右侧只读文件面板：DSH 风格标签栏（`文件` 标签 + 文件预览标签），目录行展开/收起、文件行点击打开预览标签（与线上 DSH 一致） | 本地文件 RPC 仅读取项目目录；越界/符号链接拒绝 | 校验归属/node，审计允许/拒绝 | 只读访问 `Moss 主目录` + `projectDir` 内文件；不写入 |
| 断线重连/恢复/对账 | 节点状态、会话错误与恢复提示清晰 | token 重连、outbox 补传、回答 probe、重启保留账本 | 标记 online/offline、probe 对账，不自动重发/改派 | 重启后 DSH/凭据/账本保持；不重复执行 |
| 版本不兼容/撤销/越权 | 明确状态/错误，不泄露节点内容 | 被拒后停止/断开重试，日志脱敏 | 最低版本/协议拒绝、撤销断开、审计 | 不执行未授权/越界命令 |

## 验收与指标

> 每条验收均可判定；用例编号在第 4 关测试方案展开，每条验收至少映射一个用例，测试计划必须逐条覆盖。

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 已认证 Principal 可生成一次性、短 TTL 配对码；`moss node` 通过真实出站 WSS 完成配对；Portal 只保存 token 哈希，Node 凭据文件 0600；心跳维护 online/offline/lastSeen/`Moss 主目录`/版本/能力；过期/重复配对码、错误/缺失 token、已撤销节点均拒绝；版本不兼容 fail closed；`server` 节点不受影响 | 配对/认证/撤销/版本 API 与 WSS 集成测试、文件权限与存储断言 | T1–T5 |
| A2 | `moss node` 启动 stock DSH Host 仅监听 `127.0.0.1`；Bridge 无鉴权请求被拒；不 fork/patch DSH；本地密钥/skills/JSONL 不出现在 Portal 存储或日志；无公网入站端口 | 进程/端口断言、Bridge 鉴权测试、日志/存储扫描、真实 Host 冒烟 | T6–T8 |
| A3 | `Principal × Node` workspace binding 生效，一个本地节点只绑定一个 Principal；本地项目相对 `Moss 主目录` 保存 `projectDir`，留空按 `projects/<slug>` 自动生成并在冲突时追加 `-2` 等；Node 在 `Moss 主目录` 内自动创建目录；绝对路径、`.`/`..`、符号链接逃逸、跨 Principal/跨节点、主目录外路径均拒绝；Project/Session/Assignment 的 `node_id` 一致且不自动迁移 | 领域/Control/Node 契约测试、路径/越界负向测试、自动创建测试 | T9–T12 |
| A4 | 服务端 MAIN 向本地项目/会话派发任务：prompt 前创建 v37 Assignment，经 Node Gateway 下发；Node 先落 SQLite 再 ack，本地 DSH 执行，turn/Report 回传并写入 v37 事实/事件归因；同 Session 多笔 Assignment Report 互不覆盖；`requestId`/`messageId`/命令重试幂等；节点离线/不兼容/已撤销时返回明确错误且不排队、不改派 | 真实节点端到端、PG/内存契约、插件/Node 幂等测试、离线负向测试 | T13–T18 |
| A5 | 派发中节点断线后重连，Portal 自动 probe，Node 返回账本状态并按 v37 事实派生 `UNKNOWN`/`REPORTED`，不静默丢单、不重复执行；未 ack outbox 重传；Node Agent 重启后凭据/账本/outbox 仍在并可对账 | 断线/重连/重启集成测试、outbox/probe 幂等测试 | T19–T22 |
| A6 | 本地项目/会话与服务器项目/会话出现在同一个 Portal 工作台项目树与列表中，本地项目单行内用设备图标+状态角标表达节点状态，不新增顶层「本地 Agent」入口；新建本地项目/会话、默认节点偏好、MainSession 创建项目/会话强制用户确认（确认前不创建对象、确认后一次性凭证执行、不可绕过/重放）均可用且可判定 | 前端交互测试、确认卡片/偏好契约测试、真实浏览器走查 | T23–T27 |
| A7 | 用户能在 Portal 工作台内打开本地会话并交互：加载历史、发送 Prompt、接收流式回复/事件、停止当前轮、重命名/已读；全过程不跳转独立节点域名、不出现 iframe/独立 DSH 前端壳；浏览器网络请求不经隧道加载本地 DSH 前端静态资源；服务器 ↔ 本地节点、不同本地节点间切换不串会话状态、不落欢迎页、无 console/log error | 真实浏览器（服务器 + 至少两个本地 Host/节点）走查、网络/路由断言、前端状态隔离测试 | T28–T31 |
| A8 | 本地会话与服务器会话共用同一管理语义：标题修改/已读推进/归档/删除/最近轮次与运行状态在 Portal 可见；本地人类停止当前轮产生 `dropped` Report 并回传；本地节点离线/不兼容/已撤销时入口显示可读状态与原因、禁用不可用操作但保留项目可见；不泄露其他 Principal 的节点/会话信息 | Portal API/契约测试、浏览器状态测试、断线/撤销/不兼容集成测试、未授权测试 | T32–T36 |
| A9 | 只读文件 RPC 支持本地项目目录内文件树列目录、读取/流式加载预览（点击文件在右侧标签打开预览）；`..`、符号链接逃逸、绝对路径越界、主目录外路径、非绑定项目/跨 Principal 访问被拒绝并审计；不提供写入/上传/删除/重命名，不做自动同步或持久复制到 Portal | 文件 RPC 集成测试、越界/符号链接/审计断言 | T37–T39 |
| A10 | Portal API、本地会话路由、文件 RPC 均校验 Principal 会话、节点绑定与资源归属；Node Gateway 校验配对/token；敏感操作（配对/撤销/认证失败/越界拒绝/文件 RPC 允许拒绝/派发拒绝）写入审计且不含 prompt 正文/文件内容/密钥/token；节点只接受白名单命令 | 鉴权/审计负向测试、日志脱敏扫描、白名单测试 | T40–T42 |
| A11 | 内置 `server` 节点既有 v27/v33/v34/v35/v37 行为回归通过；本地节点离线不影响 server 节点；`moss web` 单机路径不被破坏；无 v39 调度器/离线排队/独立任务总台/第二套本地项目数据模型；文档与 ADR 同步 | 全量回归测试、`python3 scripts/check_docs.py`、范围/架构审查 | T43–T45 |

**观测指标（不设硬性数字门槛，只看可追踪）**：配对成功/失败数、在线/离线切换数、心跳延迟、派发接受/拒绝数、重复 requestId/messageId/命令命中数、outbox 待补传数、probe 对账结果、Portal 本地会话路由请求/字节/错误数、文件 RPC 允许/拒绝数、鉴权失败数。

## 依赖与前置

- **基线**：`main` `f0088df`（v37 Assignment 账本、v44 会话标题与已读、v46 `core`/`services/portal`/`services/project-agent` 结构）。本分支从 main 新开，不直接合入 `feat/v38-local-deployment`；PR #78 只作只读代码来源，PR #74 的 S1 证据只作参考。
- **已归档决策**：v47 Lattice/Agent Network/Project Agent 方案在远端 `archive/v47-portal-agent-onboarding`，本版不依赖其运行服务、数据或配置；v38 旧 iframe/独立 origin 方案不复用。
- **编号与迁移**：ADR 下一个编号 `0052`（`python3 scripts/next_number.py` 已确认）；Flyway 在 main 的 `V14__session_title_and_read.sql` 之后使用 `V15__nodes.sql`（节点相关表与列），如技术设计需要标题约束等再顺延 `V16`。
- **现有能力**：Portal OIDC/session 鉴权、DSH Host 管理/代理、`web/src/moss-workbench-client`、v35 通知与 v37 Assignment/Report 插件接入保持兼容；本地 stock DSH 版本兼容范围由技术设计核对。
- **环境**：macOS 本地 + Linux 服务器/预发；JDK 25 + Maven 3.9+；PG Testcontainers PostgreSQL 16（Docker 可用）；真实浏览器走查用本机 Chrome/CDP。模型 key 条件不足时按实际记录未执行，不冒充通过。
- **技术设计必须回答的开放问题**（不阻塞第 1 关范围，但第 3 关定案）：
  - 单一 Portal 前端如何与本地 DSH 后端对接（复用 Portal 现有 DSH Web 前端与会话路由，还是提供 Portal 自研会话视图；后端路由的 HTTP/WS/SSE 形状与会话/轮次状态映射）；
  - 移除旧 iframe/独立节点 origin 后的本地会话 URL、导航与状态隔离实现；
  - Node Gateway 帧协议、命令/事件幂等键与 v37 `assignment_id`/`delivery_id`/`lease_id` 的映射；
  - 本地 DSH 会话/轮次/标题/已读/待处理/文件接口的最小后端面及事件归一化；
  - 确认提案、默认节点偏好、`Moss 主目录` 与 `projectDir` 原子创建、版本兼容策略的实现细节；
  - 只读文件 RPC 与本地会话路由的鉴权、审计落点、流式读取/预览/取消与资源清理；
  - 成本/范围边界：哪些 v38 草稿代码可直接移植，哪些必须按单前端重写或删除。
