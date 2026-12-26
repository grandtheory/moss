# v38 · Node 入网与本地执行（M2）· 需求

> 状态：已锁定（第 1 关，2026-12-24 所有者确认；同日后补主会话强制确认、默认节点偏好与节点本地 Moss 主目录/项目目录相对路径，所有者确认）。
>
> 设计依据：`docs/architecture/multi-node-assignment/`（`ROADMAP.md`、`architecture-target.html`、`node-architecture-deep-dive.html`）。
>
> 前置：v37（M1）Assignment 账本地基合并（PR #73）；S1 本地节点连通性 Spike 结论与证据（PR #74 / 分支 `spike/s1-local-node`（证据待合并入档））。本版把 S1 验证过的链路生产化：本地 Mac 成为正式执行节点；不做 v39 调度器/队列/槽位与完整任务总台，不做外部 A2A Gateway。

## 用户与场景

- **谁在用**：Moss Web 里的个人使用者（一个 Principal，服务器上有固定 MainSession，本地有 Mac 和本地项目）；以及负责 Portal、Control、Node Agent 与安全审计的系统维护者。
- **场景**：用户在 Portal 为本地 Mac 生成一次性配对码，在本机运行 `moss node` 完成入网；在 Portal 创建/打开绑定到本机的本地项目；在服务器 MainSession 里向本地项目会话派发工作并收到 Report；浏览器从 Portal 打开本地会话，像在本地使用一样交互；Mac 断网、休眠、重连或被撤销时，系统能解释发生了什么，文件、密钥和 DSH JSONL 留在 Mac。
- **现在的问题**（基于 v37 现状与 S1 结果）：
  - v37 只有内置 `server` 节点；`node_id` 虽已加入表结构，但没有 Node Registry、配对、撤销、心跳与出站 WSS 通道；本地 Mac 不能正式入网。
  - S1 只验证了临时 harness：Portal/Node/DSH 链路可跑通，但缺少生产级配对/撤销、Principal × Node 绑定、节点列表/在线状态、版本兼容与真实 Portal 鉴权；访问靠临时 access token，不能产品化。
  - S1 发现 stock DSH 前端按 origin 共享 `localStorage`，同源多 Host 切换会出现 `dsh.sessions.current` 仍指向前一个 Host 的会话、主面板落到欢迎页的问题；不能把同源 active-node cookie 方案直接产品化。
  - S1 预发路径实测吞吐约 140 KB/s，2 MiB 响应约 15s，DSH 首屏壳约 22.6s（前端 JS 资源经隧道传输）；直接透传完整 DSH 前端资源在受限网络下体验不可接受。
  - 本地节点与 Portal 的文件/会话/密钥边界、只读文件 RPC、越界访问拒绝与审计尚未实现；`server` 节点与本地节点需要长期共存。
- **现在用什么替代**：服务器单节点（v37）；或 S1 临时脚本（手动启动 harness、临时子域、临时 access token、无撤销/版本兼容/生产鉴权）；或人工 SSH/本地操作，但产品不允许把 Tailscale/SSH/公网入站端口作为方案。

## 产品定位（本版必须坚持）

1. **一个产品、一个控制面**：Portal + Control PG 是唯一工作台与控制事实源；节点不是第二控制面，不直连 PG。文件、DSH JSONL、运行态、本地 skills/tools/浏览器与模型密钥留在节点。
2. **节点主动出站**：Node Agent 只主动连出 WSS；不需要公网入站端口、Tailscale、SSH 或任意远程 shell。项目/会话/Assignment 固定绑定节点，不自动迁移、不静默改派。
3. **本地节点首版绑定一个 Principal**：一个本地 Node 只服务一个 Principal（个人 Mac）；多 Principal 继续只用服务器节点（沿用每 Principal UID + POSIX 文件隔离）。越权访问必须拒绝并审计。
4. **生产级鉴权与授权**：浏览器走 Portal 既有 Principal 会话（OIDC/session）；节点走一次性配对码换取的 node token（Portal 只存哈希）；所有 Portal API、DSH Proxy、文件 RPC 都校验当前 Principal、节点绑定与会话归属。S1 的随机 access-token 只是受控验证手段，不是产品方案。
5. **stock DSH 与回环 Bridge**：节点仍运行 stock DSH Host（仅 `127.0.0.1`），通过公开插件/回环 Bridge 接入，不 fork/patch DSH 内核；本地 Bridge 必须有只对本次节点运行有效的本地鉴权。
6. **单 Host 视图，不依赖 stock DSH 原生多 Host**：Portal 负责节点/项目/会话导航，打开本地会话进入明确的单 Host 视图；切换节点/会话时不能让前一个 Host 的 DSH 状态污染当前视图。
7. **事实与幂等**：Assignment / Report / Cancel 事实继续由 v37 Control 账本持有，阶段由事实派生；节点 SQLite 只是本地交付账本/outbox（先落账再 ack/执行，重复命令不重复执行）。节点协议与 Envelope v1 对齐 v37 与 S1 验证结果。
8. **版本与路径 fail closed**：协议版本/最低版本不兼容时拒绝连接/派发；项目目录为相对节点本地 **Moss 主目录**（默认 `~/Moss`，由节点本地配置）的路径，Control 只存相对路径，Node 校验并拒绝绝对路径、`.`/`..` 与符号链接逃逸，缺失目录由 Node 在 Moss 主目录内自动创建；不在日志/审计中写密钥、token、完整 prompt/正文。
9. **WAN 友好**：DSH 前端静态资源必须支持压缩与缓存（按节点/DSH 版本隔离），避免重复打开本地会话时经节点隧道重复搬运完整 JS/CSS bundle。

## 范围

### 做

1. **Node Registry、配对、凭证、心跳与撤销**
   - PG 持久化节点注册表：`nodeId`、所属 `tenant/principal`、节点名、节点/协议/DSH 版本（在线状态 online / offline / incompatible / revoked 为实时派生视图，不落状态列）、能力（含最大槽位报告）、`Moss 主目录`（节点本地配置并上报，Portal 只读展示，不允许远程改写）、`lastSeen`、创建/撤销时间等；内置 `server` 节点在同一契约下有对应表示/行为。
   - 已认证 Principal 可生成一次性、短 TTL 配对码；`moss node` 用配对码主动出站 WSS 完成 `node.hello` 配对，换取 `nodeId` + `nodeToken`；Portal 只保存 token 哈希；Node 将凭据保存在本机 0600 文件。
   - Portal 可查询节点、撤销节点：撤销立即断开当前连接并拒绝后续连接；配对码过期、重复使用、错误 token 均拒绝；日志/响应脱敏。
   - Node 周期心跳，上报在线状态、DSH/Agent/协议版本、`Moss 主目录`、能力与最后事件序号；Portal 维护在线/离线/lastSeen；支持主动断开/重连探测。
   - 版本兼容策略：Portal 配置协议允许集合（精确匹配）与最低 Agent/DSH 版本，不兼容时 hello 拒绝并保留标记 `incompatible`（fail closed），不允许派发；首版采用手动升级 + 最低版本拒绝，不自动升级。

2. **本地 Node Agent 与 stock DSH 运行时（`moss node`）**
   - 提供本地启动/入网命令（`moss node` 或等价最小入口）：读取/写入本机凭据与本地配置（`Moss 主目录`，默认 `~/Moss`，仅节点本地可改，Portal 只读），连接 Portal Node Gateway、断线重连与心跳。
   - Node Agent 启动并管理 stock DSH Host（仅绑定 `127.0.0.1`），建立回环 Node Bridge；Bridge 需本地鉴权（每次节点运行生成的随机 Bearer 秘密，配置文件 0600），拒绝未鉴权请求与其他 OS 用户；同 UID 进程共享本机用户权限边界，v38 不做同 UID 防注入（安全边界见 ADR 0001/0039）。
   - 本地模型密钥、skills、tools、浏览器、DSH JSONL、项目文件留在 Mac；不向 Portal 上传密钥；不修改 DSH 内核，不引入新的执行队列。
   - 本地 SQLite 交付账本/outbox：记录命令、投递状态、待 Portal ack 的事件、probe；命令先落账再 ack/交给 Bridge；同一 `assignmentId + commandId`（或等价幂等键）重复命令返回已接受但不重复执行；事件收到 `event.ack` 后才标记完成，重连补传未 ack 事件。
   - 节点只接受固定白名单命令（配对/心跳、派发、探针、DSH 代理、只读文件 RPC 等），不开放任意远程 shell。

3. **Principal × Node 绑定、Node-aware 项目/会话与派发**
   - 持久化 `Principal × Node` workspace binding；本地节点首版只绑定一个 Principal。节点本地配置单一 `Moss 主目录`（默认 `~/Moss`），作为该节点全部本地项目的唯一根。
   - Project（Task）、Session、Assignment 使用 `node_id`：本地项目存储相对 `Moss 主目录` 的 `projectDir`（如 `projects/notes`），由服务端按 `projects/<项目名称 slug>` 自动生成（保留中文/字母/数字，空白与标点转 `-` 且连续合并，去掉首尾 `-`，最长 40 字符，空则 `project`；同节点冲突追加 `-2`、`-3`…），不提供用户目录输入；Node 校验路径在 `Moss 主目录` 内（拒绝绝对路径、`.`/`..` 段与符号链接逃逸）并自动创建；Project/Session/Assignment 的 node 归属一致，绑定后不自动迁移；跨 Principal/节点不匹配请求拒绝。
   - 派发路径：服务器 MAIN 通过现有派发工具/Control 创建 v37 Assignment（含 `node_id`、`requestId`、`messageId`、Envelope v1）；Portal 经 Node Gateway 下发 `assignment.dispatch`；Node 落账并 `assignment.accepted`；本地 DSH 执行；turn 事件/Report 经节点 outbox 回传 Portal，写入 v37 Assignment/Report/事件归因，重复 `requestId`/`messageId`/命令幂等、不重复执行/不重复报告。本地用户在 DSH 界面直接停止当前轮导致 `aborted`/`user` 时，作为 v38 明确例外以终态 `dropped` Report 收口本地 Assignment；v37 服务端 `aborted/user` 仍只写 cancel 事实、不产生正常 Report。
   - 本版只做**在线定向派发**：目标节点离线、不兼容、已撤销或校验失败时返回明确错误，不创建等待执行的排队 Assignment、不改派（离线队列/槽位属 v39）；派发中节点断线时，不静默丢单，重连后通过 probe 与迟到 Report 对账（按 v37 事实派生 `UNKNOWN`/`REPORTED`）。
   - **主会话创建项目/创建会话强制用户确认**：MAIN 只能先给出待确认方案（新建项目卡片展示项目名称/描述与运行节点；新建会话卡片展示所属项目/运行节点与本次任务；本地项目目录自动生成，不提供目录输入）；确认前不得创建项目、会话或 Assignment；用户点击确认后凭服务端一次性确认凭证执行，模型不能自行确认；新建项目卡片内可在确认前修改项目名称、描述与运行节点（项目提示词创建后在项目详情编辑）；新建会话卡片内可在确认前更换所属项目（运行节点合并在项目行只读随项目变化、不可单独更换）并修改/补充本次任务；确认时再次校验节点在线、项目归属、自动生成目录与项目属性/任务内容合法；新建项目确认只创建项目，不创建会话或派发任务；取消/过期无副作用、不可重放。
   - **新建项目默认节点偏好**：`设置 → 节点` 支持 Principal 级默认节点偏好（未设置/服务器/本地节点）；新建项目节点优先级为「本次显式指定/填写 > 默认节点偏好 > 服务器」；偏好节点不可用时显示警告并要求另选节点或服务器，不静默回退；已有项目/会话节点不变。
   - 内置 `server` 节点派发/回传/读面保持 v37 行为回归；本地节点不可用不影响 server 节点。

4. **Portal DSH Proxy、单 Host 视图与浏览器交互**
   - Portal 按 `sessionId → nodeId`（或明确节点上下文）反代本地会话的 DSH HTTP / WebSocket / SSE；不再使用全局 active-node cookie；仅已认证且有权访问该 Principal/会话的浏览器可访问；节点离线返回明确错误。
   - Proxy 支持真实隧道下的流式 SSE、WebSocket（含 DSH `/api/remote.mux`）、大响应与取消（v38 不做应用层 pause/resume/credit 或并发流上限，依赖传输层帧/缓冲上限）；不向浏览器暴露节点 token、DSH launch token/cookie；按请求/流清理资源。
   - 浏览器从 Portal 打开本地项目会话并交互（加载 UI、查看会话、在 composer 发 Prompt 并收到回复）；Portal 提供明确节点上下文与单 Host 视图/工作台壳（最小实现）：打开本地会话时进入该节点的单 Host 视图；在 server/本地节点或不同本地节点间切换时，不因 stock DSH 同源 `localStorage`（如 `dsh.sessions.current`）出现错开前一个 Host 会话、落到欢迎页或串用状态；必要时由 Portal 隔离/重置视图状态或在独立 origin 承载。
   - **前端节点在线状态**：Portal 在节点入口、绑定到该节点的项目/会话入口以及本地会话视图显示节点状态——在线 / 离线 / 不兼容 / 已撤销，并显示上次在线时间或不可用原因（如版本不兼容、已撤销、从未连接）；节点心跳/断开/版本变化/撤销后状态及时更新（轮询或推送均可，技术设计定）。离线/不兼容/已撤销时相关入口明确禁用或给出可读错误（不隐藏节点、不假装可用）；状态展示按 Principal/绑定权限隔离，不向无权用户暴露节点信息。
   - DSH 前端静态资源（JS/CSS/字体/图标等）通过 Portal 代理时支持 ETag/条件请求、gzip/br 压缩与按节点/DSH 版本隔离的缓存；重复打开同一本地节点 UI 不重复经隧道传输完整前端 bundle，DSH 版本变化时缓存失效；记录首屏字节/耗时与缓存命中指标。
   - 不以 Portal Path/同源 iframe 共享 localStorage 的方式冒充多 Host 隔离；不依赖 stock DSH 内部 key 作为唯一隔离手段。

5. **只读本地文件 RPC**
   - 在项目目录（解析为节点 `Moss 主目录` + Project 相对 `projectDir`）内，对绑定到该节点的项目/产物提供只读能力：列目录、读取/下载文件；按 Principal + 项目/会话归属校验。
   - 拒绝路径穿越（`..`）、符号链接逃逸、绝对路径越界、Moss 主目录外路径、未绑定/未授权节点与项目；拒绝与审计记录（actor、nodeId、project/session、路径/原因，不记录文件内容）。
   - 文件按需流式读取/下载，不自动同步到 Portal 持久存储；不提供写入、上传、删除、重命名或自动双向同步；不做任意 shell 文件命令。

6. **断线重连、恢复、审计与可观测**
   - 断线重连：使用本地 token 重连；Portal 标记 offline/online；节点补传未 ack 事件；Portal 在重连后发起 probe，Node 返回本地账本已知状态（未知/已接受/已启动/已报告等）；控制侧对账不自动重发已投递任务、不改派。
   - Node Agent 重启：凭据、SQLite 账本与 outbox 持久化；重启后能重连并回答 probe；不重复执行已终态命令。
   - 撤销/认证失败/越界拒绝/文件访问拒绝等写入审计（可用既有审计或 `session_events`/审计表，技术设计定），日志与响应脱敏。
   - 指标/结构化日志覆盖：配对成功/失败、在线离线、心跳延迟、派发接受/拒绝、重复命令命中、outbox 待补传数、probe 对账结果、代理请求/字节/缓存命中、文件 RPC 允许/拒绝；不含 prompt/正文/密钥/token。
   - 更新文档：v38 PRD/技术设计/测试方案、ADR、`docs/architecture/`、`README`、路线图状态；不包含生产部署脚本/密钥。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| v39 调度器：持久化 Assignment 队列、每节点槽位、每 Principal 并发预算、优先级、lease 调度、离线排队、并行 3+ 任务 | v38 只把单节点入网与在线定向派发生产化；调度是独立复杂度 | v39 · M3 |
| 离线期间的派发排队（创建等待执行的 Assignment）/自动改派/自动重试 | v38 节点离线时直接报错、不创建等待执行的排队 Assignment；已派发后中断网的记录保留并按 probe/迟到 Report 对账，避免第二套队列与静默改派 | v39 队列/调度 / v40 故障策略 |
| 跨节点 stop/clearQueue 调度语义、Attention 跨节点结构化流转与等待人工恢复 | v39 才建立队列/等待/恢复语义；本版浏览器可直接在 stock DSH UI 内操作本地会话；服务端 MAIN 跨节点控制留 v39 | v39 · M3 |
| 完整 Portal 任务总台/聚合项目会话列表（节点徽标、本地/远端筛选）、活跃 Assignment 视图、待处理/审核闭环 | v38 只做打开本地会话所需的最小单 Host 视图与节点/项目入口；总台属于 v39 | v39 · M3 |
| 外部 A2A Gateway/AgentCard/HTTP/gRPC/streaming/远程认证 | 内部账本与节点协议先稳定；外部互操作另行设计 | 需要对外暴露 Moss Agent 时 |
| 自动双向文件同步、共享挂载、文件上传/写入/删除/重命名、git 自动推送 | v38 只有只读文件 RPC；文件不出节点；代码走 git，产物按需取回 | v40 文件流转按需扩展 |
| 任意远程 shell、SSH、Tailscale、公网入站端口、远程执行任意命令 | 架构红线与安全边界；节点只接受白名单命令 | 不做 |
| 本地节点多 Principal 共用、把模型密钥/本地 DSH JSONL/skills 上传 Portal | 本地 Node 首版一个 Principal；多 Principal 只用服务器节点（UID/POSIX 隔离） | 有明确多用户 Mac 需求时另行设计 |
| 把 MainSession 移出服务器、`moss web` 单机兜底改造、节点间 Session 迁移/resume | 主会话固定服务器；项目绑定节点不自动迁移；单机兜底非本版 | v39/v40 视需要 |
| DSH 内核 fork/patch、修改 `@deepseek-ai/*` 或强制每任务 worktree | 节点必须跑 stock DSH；worktree 仍由 coding skill 按需启用 | 不适用 |
| 自动升级/回滚、mTLS 证书轮换、限流、完整多端通知（Android dismiss/免打扰等） | 首版手动升级 + 最低版本 fail closed；可靠性与多端收口属 v40 | v40 · M4 |
| 新建 WorkItem/工单目录/工单级工作区、第二控制面、节点直连 PG | 保持 Session-centric、一个控制面与控制事实权威 | 不适用 |
| 替换或删除 v37 Assignment/Delivery/Report 事实模型、`SESSION_*`/`ResultPack`/`lastTurn` 既有读面 | v37 已锁定；v38 只增量接入节点语义，兼容优先 | 读模型收敛时再评估 |
| 生产部署、preview/online 流水线、正式 DNS/证书运维变更 | 本仓开发到绿 PR；部署清单/密钥在私有仓 | 由所有者按发布流程决定 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain/.../domain/`：Node、NodeCredential/配对、WorkspaceBinding、Node 状态/能力/版本、文件引用等值对象与事件类型 | **是**（domain 共享面） | Control、Portal、Node Gateway、适配器、测试 |
| `core/application/.../application/` 与 `port/`：NodeRegistryService、NodeGateway/NodeStore/NodeCredentialStore/WorkspaceBindingStore、FileRpc/NodeDispatch 用例与端口；版本策略 | **是**（application / port 共享面） | Portal、Control、适配器、测试 |
| `core/adapters/postgres/`：节点注册表/配对/token 哈希/绑定与 v38 所需表/列的新 Flyway 迁移（`V15`，以技术设计为准；v44 已占用 `V14`） | **是**（PG 存储/迁移） | 生产/预发部署、契约测试 |
| `core/portal/...`：Node Gateway WSS、配对/撤销/节点查询 API、按 `sessionId → nodeId` 的 DSH HTTP/WS/SSE 代理与 DshCookieJar 路由、静态资源缓存/压缩、文件 RPC 入口、单 Host 视图/最小节点入口、审计与鉴权 | **是**（Portal 共享面） | Portal 用户、Host 插件、后续节点 |
| 本地 Node Agent 模块（新模块/目录，路径由技术设计定；含 `moss node` 入口、本地 `Moss 主目录` 配置与校验、出站 WSS 客户端、SQLite 交付账本/outbox、本地 Bridge 鉴权、stock DSH Host 生命周期、只读文件 RPC、项目相对目录校验与自动创建） | 否（新组件；其协议与 Control/Portal 对齐） | 本地 Mac、运维/用户 |
| 本地 Bridge/Host 侧插件（仅通过 DSH 公开 API 接入；不改 DSH 内核；新文件/新 profile 插件） | 否（新文件；若复用 `web/src` 共享插件需单独说明） | 本地 DSH Host |
| `web/src/moss-workbench-client/`、Portal 路由/模板/静态资源：最小节点入口、单 Host 视图/状态隔离、缓存策略；如触及既有 `web/src/moss-*.mjs` 需在技术设计列出并串行于 v37 | **是**（前端/Host 插件共享面，按具体文件判定） | 所有 Principal |
| `core/adapters/dsh/`、`@deepseek-ai/*`、Android/TWA、`web/src/moss-notifications-client/` | 否（**本版不改**） | 不适用 |
| `docs/versions/v38-node-onboarding/{prd,technical-design,test-plan}.md`、新 ADR（预计 `0039`，以 `next_number.py` 为准）、`docs/architecture/{overview,code-map}.md`、`docs/architecture/multi-node-assignment/ROADMAP.md`、`README.md`、本地路线图副本 | 是（架构/决策/交付文档） | 所有人 |

## 多面对应

本版是多面产品：本地 `moss node` / Node Agent、Portal Web、Control/Node Gateway API、本地 DSH/Bridge/File RPC。每一处操作对应如下（本版无 Android 壳/通知客户端改动）：

| 操作 | Portal Web UI | `moss node` / 本地 Node Agent | Control API / Node Gateway | 本地 DSH Host / Bridge / File RPC |
|---|---|---|---|---|
| 生成配对码、配对本地节点 | 节点设置/最小节点入口（或既有 Portal 表单）显示一次性配对码与节点列表 | `moss node` 读取/输入配对码，出站 WSS `node.hello`，保存凭据（0600） | `POST /portal/api/nodes/pairing-codes`、`GET /portal/api/nodes`、`POST /portal/api/nodes/{id}/revoke`（浏览器 API，OIDC + 同源 Origin）；Node Gateway `/node-gateway`（模型可通过 `node_list` 读 `/moss/web/nodes`） | Bridge 收到就绪/启动 DSH Host；不上传密钥 |
| 查看在线状态/能力/版本、撤销节点 | 最小节点列表 + 绑定项目/会话入口 + 本地会话视图的在线状态（在线/离线/不兼容/已撤销、上次在线/原因）与撤销操作（不新增 Assignment 明细/任务总台）；节点卡片只读展示 `Moss 主目录` | 心跳、版本/能力/`Moss 主目录` 上报；`moss node` 本地配置并校验 `Moss 主目录`；撤销后断开、清理连接 | 节点查询/撤销 API；hello 校验、心跳超时、fail closed | 停止/拒绝本地命令；不暴露入站端口 |
| 创建/绑定本地项目 | 新建项目时选择运行节点；本地项目目录由系统按项目名称自动生成（`projects/<slug>`，冲突追加 `-2` 等），不提供用户目录输入；显示节点归属与相对路径 | 校验相对路径在 `Moss 主目录` 内并自动创建缺失目录；提供项目/文件元数据（只读） | 绑定 `Principal × Node` 与 Project.node_id，存储相对 `projectDir`；拒绝绝对路径/`..`/离开主目录/跨节点 | 本地目录可读；不自动同步 |
| MAIN 向本地 Session 派发 Assignment | 不改变现有聊天主流程；可看到派发结果/失败提示（按 v37 既有读面） | 接收 `assignment.dispatch`，先落 SQLite 再 ack，经 Bridge `controller.prompt` 执行；outbox 回传 turn/Report | 按 nodeId 下发命令；接收 accepted/started/report/probe；写 v37 Assignment/Report 事实并幂等 | stock DSH 执行 turn 并产生事件；本地执行记录留在 Mac |
| 浏览器打开本地会话并交互 | Portal 单 Host 视图/工作台壳：按节点/会话进入，隔离切换状态，加载 stock DSH UI，可输入 Prompt | 通过同一出站 WSS 承载 `proxy.*` 隧道，转发到本地 127.0.0.1 DSH | DSH Proxy 鉴权并按 sessionId→nodeId 路由；SSE/WS/大响应/取消；静态资源压缩与缓存 | stock DSH Host 127.0.0.1；launch token/cookie 不出节点 |
| 只读查看/下载本地项目文件 | 本地会话右侧只读文件面板（项目详情不新增文件区）；越界/无权限提示 | 本地文件 RPC：列目录/读/流式下载；realpath/项目目录校验 | 校验 Principal/项目/会话/node 归属；记录审计 | 只读访问项目目录（`Moss 主目录` + 相对 `projectDir`）内路径；拒绝越界/符号链接逃逸；不写入 |
| 断线重连/恢复/对账 | 节点状态与失败原因可见；浏览器错误清晰 | token 重连、outbox 补传、回答 probe、持久化重试 | 标记在线/离线、自动 probe、按 v37 事实派生/对账；不自动重发/改派 | 重启后 DSH/凭据/账本保持；不重复执行 |
| 版本不兼容/撤销/越权 | 明确状态/错误提示；无权限不泄露节点/文件内容 | 收到拒绝后停止重试/断开；本地日志脱敏 | 最低版本/协议拒绝、撤销立即断开、审计 | 不执行未授权/越界命令 |

## 验收与指标

> 每条验收都必须可判定；用例号在测试方案中展开，每条验收至少映射一个用例。

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 已认证 Principal 可生成一次性、短 TTL 配对码；本地 `moss node` 通过真实出站 WSS 完成配对；Portal 只保存 node token 哈希，Node 凭据文件权限为 0600；心跳能维护 online/offline/lastSeen/mossHome/版本/能力 | API/节点契约测试 + 真实 WSS 集成测试 + 文件权限/存储断言 | T1、T2、T3 |
| A2 | 过期/重复使用配对码、错误/缺失 token、已撤销节点均拒绝连接；撤销立即断开当前连接并拒绝后续连接；协议允许集合/最低版本不兼容时 fail closed（不进入可派发状态，首次配对不兼容保留 incompatible 节点行）；内置 `server` 节点不受影响 | 负向认证/撤销/版本测试 + 回归测试 | T4、T5、T6 |
| A3 | 本地 `moss node` 启动 stock DSH Host 仅监听 `127.0.0.1`；回环 Bridge 有本地鉴权（无鉴权请求被拒）；DSH 未 fork/patch；本地密钥/skills/JSONL 不出现在 Portal 存储或日志；本地进程无非回环监听端口 | 进程/监听端口断言 + Bridge 鉴权测试 + 日志/存储扫描 + 真实 Host 冒烟 | T7、T8、T9 |
| A4 | `Principal × Node` workspace binding 生效；本地节点首版仅绑定一个 Principal；节点本地配置 `Moss 主目录`（默认 `~/Moss`）上报并只读展示；本地项目存储相对 `Moss 主目录` 的 `projectDir`，留空按 `projects/<项目名 slug>` 自动生成（冲突追加 `-2` 等），项目目录由 Node 在主目录内自动创建（不提供用户输入）；绝对路径、`.`/`..`、符号链接逃逸、跨 Principal/跨节点与主目录外路径创建/访问被拒绝；本地 Project/Session/Assignment 的 `node_id` 一致且不自动迁移 | 领域/Control 契约测试 + 相对路径/自动创建/越界/跨租户负向测试 | T10、T11、T12 |
| A5 | 服务端 MAIN/Control 派发本地 Assignment：prompt 前创建 v37 Assignment，经 Node Gateway 下发，Node 先落 SQLite 再 ack，本地 DSH 执行，turn 事件/Report 回传并写入 v37 事实；同 `requestId`/`messageId`/命令重试幂等，不重复执行、不重复报告；同 Session 两笔 Assignment Report 互不覆盖 | 真实本地节点端到端 + PG/内存契约 + 插件/Node 幂等测试 | T13、T14、T15、T16 |
| A6 | 节点离线/不兼容/已撤销时派发返回明确错误且不排队/不改派；派发中断线后重连，Portal 自动 probe，Node 返回本地账本状态，按 v37 派生 `UNKNOWN`/`REPORTED`，不静默丢失、不重复执行；未 ack outbox 重传；Node Agent 重启后凭据/账本/outbox 仍在并可对账 | 断线/重连/重启集成测试 + outbox/probe 幂等测试 | T17、T18、T19、T20 |
| A7 | Portal 按 `sessionId → nodeId` 反代本地 DSH HTTP/WS/SSE；未认证或跨 Principal 访问返回 401/403；SSE 流式、大响应、WebSocket（含 `/api/remote.mux`）与取消可用；节点离线返回清晰错误；不泄露 node token/DSH cookie；不依赖全局 active-node cookie | Portal 代理集成测试 + 真实浏览器会话 + 未授权测试 | T21、T22、T23、T24 |
| A8 | 已认证 Principal 能从 Portal 打开本地项目会话并交互（加载 stock DSH UI、看到会话、在 composer 发 Prompt 并收到回复）；在 server 与本地节点、不同本地节点间切换时，不出现前一个 Host 的 `dsh.sessions.current`/localStorage 污染当前视图或错开会话；无 console/log error；节点/会话上下文清晰 | 真实浏览器（含至少两个不同 Host/节点）走查 + 状态隔离断言 | T25、T26、T27 |
| A9 | DSH 静态资源代理支持压缩/缓存/ETag，缓存键按节点/DSH 版本隔离；重复打开同一本地节点 UI 不再经隧道重复传输完整 JS/CSS bundle（缓存命中/304）；DSH 版本变化缓存失效；在受限带宽模拟下记录首屏资源字节与耗时 | 缓存头/304/字节计数集成测试 + 浏览器重复加载测试 | T28、T29 |
| A10 | 只读文件 RPC 支持项目目录（`Moss 主目录` + 相对 `projectDir`）内文件的列目录、读取、下载；`..` 路径穿越、符号链接逃逸、越界绝对路径、主目录外路径、非绑定项目/跨 Principal 访问均被拒绝并审计；不提供写入/上传/删除/改名，不做自动同步或持久复制到 Portal | 文件 RPC 集成测试 + 越界/符号链接/审计断言 | T30、T31、T32 |
| A11 | Portal API、DSH Proxy、文件 RPC 均要求有效 Principal 会话与资源归属；Node Gateway 校验配对/token；敏感操作（配对、撤销、认证失败、越界拒绝、文件 RPC 允许/拒绝、派发拒绝）写入审计且不含 prompt 正文/文件内容/密钥/token；节点只接受白名单命令，不接受任意 shell 命令 | 鉴权/审计负向测试 + 日志脱敏扫描 | T33、T34、T35 |
| A12 | 内置 `server` 节点既有派发/回传/读面与 v27/v33/v34/v35 行为回归通过；本地节点离线不影响 server 节点；`moss web` 单机路径不被破坏；无 WorkItem/工单目录/Assignment 明细 UI；文档与 ADR 同步 | 全量回归测试 + `check_docs.py` + 范围审查 | T36、T37 |
| A13 | 本版边界符合：无 v39 队列/槽位/离线排队/完整任务总台、无外部 A2A Gateway、无自动文件同步、无 DSH fork、无公网入站端口；节点状态/失败原因/缓存与 outbox 指标可观测且日志脱敏 | 范围/架构审查 + 指标/日志断言 | T38 |
| A14 | 前端节点在线状态可见且准确：节点入口、绑定项目/会话入口、本地会话视图显示「在线/离线/不兼容/已撤销」及上次在线时间或不可用原因；心跳超时/断开、版本不兼容、撤销后状态更新；离线/不可用入口给出可读原因且不假装可用；跨 Principal 不泄露节点信息 | 真实浏览器状态测试 + 断线/撤销/版本不兼容集成测试 + 未授权测试 | T39、T40、T41 |

| A15 | MAIN 创建项目与创建会话均必须经过用户确认：提案阶段不创建项目/会话/Assignment；用户点击确认并携带一次性确认凭证后才执行，模型无法绕过或自行确认；取消/过期/重复确认无副作用或幂等拒绝；确认前新建项目可修改项目名称、描述与运行节点（项目名称非空、描述 ≤8000 字；项目提示词创建后在项目详情编辑；本地项目目录由系统按最终项目名称自动生成，不提供目录输入），新建项目确认只创建项目、不创建会话或派发任务；新建会话可更换所属项目且运行节点合并在项目行只读不可单独更换，并可修改/补充本次任务（非空、≤4000 字）；确认时校验规则并拒绝节点离线/不兼容/撤销、所选项目不可用或项目属性/任务内容非法（不排队/不改派）；真实目录创建与符号链接/同名文件/主目录逃逸检查在 Host `project.prepare` 阶段失败后回 PENDING、不创建 Task/Assignment | 插件/Control 契约测试 + 前端确认卡片交互测试 + 断线负向测试 | T42、T43、T44 |
| A16 | `设置 → 节点` 可保存/读取当前 Principal 的「新建项目默认节点」偏好；新建项目节点优先级为显式指定 > 默认节点偏好 > 服务器；偏好节点不可用时提示并要求另选、不静默回退服务器；已有项目/会话/Assignment 节点不受偏好变化影响；跨 Principal 不可读/改他人偏好 | Control/偏好 API 契约测试 + 浏览器走查 + 未授权负向测试 | T45、T46 |

**观测指标（不设数字门槛，只看可追踪）**：配对成功/失败数、在线/离线切换数、心跳延迟、派发接受/拒绝数、重复 requestId/messageId/命令命中数、outbox 待补传数、probe 对账结果（UNKNOWN/REPORTED 等）、DSH Proxy 请求/字节/SSE/WS 流/缓存命中/压缩比、文件 RPC 允许/拒绝数、鉴权失败数。

## 依赖与前置

- **v37（M1）**：PR #73 必须先合并；提供 `V13__assignments.sql`、`assignments/assignment_deliveries/assignment_reports`、`attention_items.assignment_id`、`session_events` 归因列、`tasks/sessions.node_id`、v37 Assignment Control API、Moss Agent Envelope v1 与既有派发/Report 插件接入。v38 技术设计与实现基于合并后的 v37；共享面不与 v37 并行改。
- **S1 Spike**：PR #74 的协议最小 schema、Node Gateway/配对/心跳/command ack/probe/outbox 经验、预发真实网络证据与已知限制（同源多 Host `localStorage` 污染、预发约 140 KB/s、DSH 首屏约 22.6s、loopback/访问门禁）；S1 代码是 harness，不直接当生产实现。
- **架构基线**：`docs/architecture/multi-node-assignment/ROADMAP.md`、`architecture-target.html`、`node-architecture-deep-dive.html`；`docs/architecture/overview.md` 与 `code-map.md`；ADR 0001 安全边界、0009 Portal BFF、0036 通知、v37 新 ADR。
- **现有系统**：Portal 现有 OIDC/session 鉴权与 DSH Host 管理/代理；v35 通知与工作台客户端不回归；本地 stock DSH `@deepseek-ai/dsh@0.2.3-alpha.2`（技术设计确认兼容范围）；本地 Mac 环境需要 Node/DSH 运行条件与模型 key（由用户本机提供，不入 Portal）。
- **编号与迁移**：ADR 下一个可用编号由 `python3 scripts/next_number.py` 确认（当前为 `0039`，若技术设计拆多个 ADR 需逐一 `--claim`）；Flyway 在 v37 `V13` 之后原计划 `V14`，因 v44 已占用 `V14` 顺延为 `V15`，以技术设计为准。
- **环境**：macOS 本地 + Linux 服务器/预发；PG（Testcontainers PostgreSQL 16；Docker 可用）；真实浏览器验证用本机 Chrome/CDP；模型 key 条件不足时按实际记录未执行，不冒充通过。
- **待技术设计回答的开放问题**（不阻塞需求范围，但必须在第 3 关定案）：
  - Portal 单 Host 视图的落地方式（工作台壳内嵌/独立 origin/路由隔离）与最小 UI 范围；
  - Node Agent 的实现语言、打包/安装/常驻方式与本地 DSH Host 生命周期；
  - Node Gateway 的协议版本字段、顶层 `commandId`/`leaseId` 与 v37 `delivery_id`/`lease_id` 的映射、probe/outbox 的持久化格式；
  - 静态资源缓存键/压缩策略与 Portal 现有反代/DshCookieJar 的改造边界；
  - 只读文件 RPC 的路径/范围/鉴权/流式下载接口、项目目录解析与审计落点；
  - `Moss 主目录` 本地配置读取/校验（默认 `~/Moss`、启动与心跳校验、与旧 allowed roots 配置的迁移/废弃）、项目相对目录自动创建的并发冲突与原子性（`projects/<slug>` 冲突后缀、同名文件/符号链接拒绝）；
  - 版本不兼容的具体最低版本策略与节点升级说明；
  - 主会话确认卡片的一次性确认凭证/待确认方案存储与过期策略、卡片渲染挂载方式；
  - 新建项目默认节点偏好的存储位置与 API 契约。
