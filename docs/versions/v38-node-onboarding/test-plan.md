# v38 · Node 入网与本地执行（M2）· 测试方案

> 状态：第 4 关已确认（2026-12-24 所有者确认）；第 5 关实现与自动化验证结果见 §6。
>
> 关联：[`prd.md`](prd.md) · [`interface.md`](interface.md) · [`technical-design.md`](technical-design.md)

## 1. 测试范围与目标

验证 v38 的七条主线：**节点配对/鉴权/心跳/版本/撤销**；**本地 Node Agent 与 stock DSH/Bridge/账本**；**Moss 主目录与相对项目目录**；**Principal × Node 绑定与 node 一致性**；**本地 Assignment 派发/Report/outbox/probe/唤醒**；**Portal 隔离 origin/代理/缓存/只读文件**；**强制确认卡片与默认节点偏好**，并验证界面稿的状态/文案/窄屏与 v27/v33/v34/v35/v37 服务端回归。

不做：v39 调度器/队列/槽位/并行预算/完整任务总台、外部 A2A Gateway、自动文件同步/上传/编辑、DSH fork/patch、Android 改动、生产部署。

## 2. 测试层级

| 层 | 位置（新增标 `+`） | 覆盖 |
|---|---|---|
| 领域/应用单测与 harness | `core/domain/src/test`、`core/application/src/test`（`ProjectDirRulesTest` 等）、`core/harness/src/test/.../NodeRegistryAndConfirmationTest`（8 项：配对并发占用/心跳窗口/确认编辑与状态机/失败重试 ID 轮换矩阵）、`ToolCatalogBaselineTest` | 目录规则、状态派生、节点解析优先级、确认状态机、配对并发原子性、心跳超时；当前无独立 `NodeAssignmentServiceTest`（本地派发/事件路径仅由 `web/test` 假 Control 与 `node-agent` 假帧测试覆盖，无 Java 集成测试） |
| Store 契约（内存 + PG） | `core/harness/src/test/.../StoreContractTest`（16 项，仅既有 store）、`PostgresV38StoresTest`（3 项，v38 新 store PG SQL 冒烟、createIfAbsent 冲突回退/映射与真实配对写入） | 既有 store 内存/PG 同契约；v38 新 store 尚无完整契约测试，另由 `PostgresV38StoresTest` 在 PG 上冒烟 `JdbcConfirmationStore`/`JdbcNodePairingStore`/`JdbcMainWakeupStore` 列表查询及 `JdbcNodeStore`/`JdbcNodeBindingStore`/`JdbcNodePreferenceStore` 查询；`JdbcMainWakeupStore.createIfAbsent` 覆盖冲突 `ON CONFLICT DO NOTHING` 回退 SELECT 与列表 `map(rows)`；`NodeRegistryService` 在 PG 上覆盖配对 claim 先于 nodes 插入、节点创建后回填 `used_node_id` 的 FK 顺序 |
| 迁移 / PG 集成 | `core/harness/src/test/.../PostgresMigrationTest`（扩展 V15）、`PostgresStoreContractTest` + Testcontainers PostgreSQL 16 | 空库/含 V13 数据迁移、列/约束/索引、旧行默认、V15 幂等 |
| Control API | `core/harness/src/test/.../MossWebControlTest`（43 项，无 v38 节点/确认/local-dispatch 引用）+ `NodeRegistryAndConfirmationTest`（8 项） | 既有 Control API 回归；确认状态机与配对并发/心跳窗口；v38 Control 节点端点、`confirmationClaim` 门禁、本地派发前置检查、wakeup 长轮询无 Java 集成测试 |
| Node Gateway / Portal | `core/portal/src/test/.../node/NodeOriginResolverTest`、`NodeAssetCacheTest`、`NodeFrontDoorServiceTest`（10 项）、`NodeProxyTunnelTest`（2 项）、`web/NodeApiControllerTest`；`web/WebSocketContainerTest`、`PortalPagesTest` 等回归 | 节点 API/CSRF/Origin、origin 解析、LRU 缓存；embed ticket 由 `NodeApiControllerTest` 覆盖；Front Door 单测覆盖上游状态码/CSP 改写、首事件错误/等待超时 504、Start 后首块前错误/超时重置响应头并返回 502/504、HEAD 取消上游、撤销审计、下载路径错误/队列溢出/中途失败中止与取消、代理队列溢出终态与发送失败 cancel；无真实 WS/SSE 端到端自动化（WS/SSE 与真实节点隧道仍未执行） |
| Web 插件/工作台 | `web/test/*.test.mjs`（`moss-confirmations.test.mjs`、扩展 workbench/runtime/main-dispatch/session-tools/task-tools/role-tools/session-prompt/envelope） | 模型工具门禁/提案、`node_list`、Host 执行器认领（含 server new_session 已存在 Assignment/acked/CANCELLED/prompt 超时/本次新建 Assignment 失败清理/新尝试预建失败清理/传输未知，以及恢复路径读取失败不清理已有 Assignment/Session）、本地派发分支、确认计划/文案同步、角色工具面；工作台测试新增确认卡片小写状态、turn 锚定与 latestTurnOf 断言，server 绿色文件夹、本地设备图标各状态（在线/离线/不兼容/已撤销/未知）路径与角标及定稿配色变量断言，节点设置/文件面板等其余 v38 组件交互测试仍未补齐 |
| Node Agent | `node-agent/test/*.test.mjs`（node:test：`node-agent.test.mjs`、`ledger.test.mjs`、`bridge-server.test.mjs`、`project-dirs.test.mjs`、`tunnel-proxy.test.mjs`、`embed-client.test.mjs`） | CLI/config/credentials 0600、SQLite 账本/幂等/outbox、Bridge 鉴权、project dirs、file RPC、隧道代理压缩/ETag/304/大帧分片/请求体分片、内嵌模式布局样式（隐藏 DSH 侧栏并保留文件面板网格）；无 `real-dsh-smoke.mjs`（真实 stock DSH 启动未自动化） |
| 真实浏览器（Chrome/CDP） | 无自动化脚本（当前仓库未提交 e2e-browser 脚本）；需在真实部署环境人工走查 | 工作台界面、设置、新建项目、内嵌本地会话、切换 Host、状态页、确认卡片、文件侧栏、窄屏、无 console/log error |
| 回归 / 文档 / 边界 | `mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`node --test node-agent/test/*.test.mjs`、`python3 scripts/check_docs.py`、`ArchitectureTest`/`PortalArchitectureTest` | v27/v33/v34/v35/v37 回归、依赖方向、文档链接、范围审查 |

## 3. 环境、数据与命令

### 3.1 环境

- JDK 25 + Maven 3.9+；Node 24（`node:sqlite`）；Docker 29+（Testcontainers PostgreSQL 16；无 Docker 时 PG 用例明确记「未执行」）。
- 真实 stock DSH：缓存或可执行的 `@deepseek-ai/dsh@0.2.3-alpha.2`/`0.2.3-alpha.3`（`DSH_BIN`/`--dsh-bin`）；真实模型走查需要本机模型 key（如 `DEEPSEEK_API_KEY`）——未提供时只跑脚本化/真实进程无模型 smoke，模型回复用例记「未执行」，不冒充通过。
- 真实浏览器：本机 Google Chrome（CDP，headless=new 或可见窗口）；本机自签 TLS 仅测试脚本显式信任 CA，生产代码不设置 `NODE_TLS_REJECT_UNAUTHORIZED=0`。
- 节点 origin：测试用 `http://127.0.0.1:<alt-port>` 或 `http://node-<id>.localhost:<port>`（独立 origin）；生产通配子域配置在预发/生产走查单独验证。

### 3.2 测试数据与清理

- PG：Testcontainers PostgreSQL 16，临时库；每个用例前跑 Flyway V1–V15（或指定的 V13 旧库 fixture）。
- 本地节点：每个用例用临时 `MOSS_NODE_HOME=/tmp/moss-node-test-<uuid>`、临时 `Moss 主目录=/tmp/moss-home-test-<uuid>`（含普通/中文/空格/标点/超长项目名、已有目录、同名文件、符号链接逃逸样本）；结束删除临时目录（先断言无进程占用）。
- Portal 测试：`@SpringBootTest` + Fake OIDC（沿用 `PortalPagesTest`/`FakeClient`）；Node Gateway 测试用进程内 fake Node WebSocket 客户端；浏览器 e2e 用临时 Portal 端口 + 临时节点运行时 + 临时 Chrome profile。
- 清理（后续提交 e2e 脚本时的约定）：e2e 脚本 finally 停 Node Agent/DSH/Chrome、删除临时 runtime/home（不 `rm -rf` 仓库外生产路径；测试脚本只清理自己创建的 `/tmp` 前缀目录）；测试失败保留日志到 `target/` 或临时证据目录，不写入仓库（证据脱敏后按 PR 需要另存 `docs/versions/.../evidence/`）。

### 3.3 命令（仓库根）

```bash
python3 scripts/check_docs.py
mvn -B -f core/pom.xml verify
node --test web/test/*.test.mjs
node --test node-agent/test/*.test.mjs
# 真实 stock DSH smoke 与真实浏览器 e2e 脚本当前未提交，需在具备 DSH/Chrome/OIDC 环境时人工或后续补齐执行。
```

> 以上四条命令为当前仓库实际可运行的自动化入口；无 Docker/无 DSH/无模型 key 项在结果表如实记录「未执行」。真实 stock DSH/浏览器走查无脚本，不得写成自动化通过。

## 4. 用例

### 4.1 Node Registry、配对、心跳、版本与撤销（A1 / A2 / A14 基础）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T1 | 已认证 Principal（有 Workspace）；Portal + PG/内存 store；fake Node 客户端 | ① POST `/portal/api/nodes/pairing-codes`；② fake Node 发 `node.hello` 带 pairingCode 与 nodeName/agentVersion/dshVersion/mossHome/capabilities；③ 断言 PG/内存 `nodes` 行；④ 检查 fake Node 收到的 `hello.ack`；⑤ 检查本地凭据文件（Node Agent 真机路径） | 配对码一次返回、TTL 15m、旧码失效；hello 成功返回 nodeId/nodeToken；Portal 只存 `node_token_hash` 与哈希码，不存明文 token；`node_bindings` 唯一 nodeId→Principal/Workspace；本地 credentials 0600；响应/日志无 token 明文（对应 A1）。 |
| T2 | T1 配对成功；Node Agent/ fake Node 已连接 | ① Node 发 hello（已有 nodeId+nodeToken）重连；② 发 heartbeat 3 次（带 seq/lastEventSeq/stats/mossHome 变更?）；③ 查询 Portal 节点 API/Control `/nodes`；④ 断开再重连 | 重连不换 token；`last_seen_at` 更新；`mossHome`、agent/dsh/protocol 版本、capabilities 正确上报并只读展示；重连 `reconnected:true`；旧连接被替换时旧连接关闭（对应 A1）。 |
| T3 | 配对在线节点；心跳间隔/offline 阈值配置为短值（如 100ms/500ms） | ① 停发心跳等待超阈值；② 查询节点状态与 lastSeen；③ 恢复心跳；④ 读取失败/无数据时（关闭 store/mock 异常）查询 UI/API | 超时派生 `offline`（lastSeen 保留）；恢复后 `online`；从未连接 nodes 的 lastSeen 为空显示尚未连接；节点状态读取失败返回 `unknown`/不可用而非 `online`；心跳丢包不导致误报在线（对应 A1、A14）。 |
| T4 | 无有效配对码或已有已用/过期码；已有节点 token | ① 用过期码 hello；② 重复使用已用码；③ 错误/缺失 nodeToken 重连；④ 同连接同时带/都不带 pairingCode+token；⑤ 伪造格式/超长帧 | 每种负例返回相应 `node.hello.reject`（`E_PAIRING_INVALID`/`E_TOKEN_INVALID`/`E_HELLO_INVALID`）并关闭；不创建 nodes/bindings、不泄露 token 哈希/配对码；v38 无应用层频率限流；无控制台异常（对应 A2）。 |
| T5 | 已配对在线节点；该 Principal 有项目和会话 | ① POST `/portal/api/nodes/{id}/revoke`；② 观察 WSS 立即断开（4002）；③ Node 用旧 token 重连；④ 查询节点列表/项目详情/本地会话 embed/文件 API；⑤ 重复 revoke | 撤销后立即断开且拒绝重连（`E_NODE_REVOKED`）；节点状态 `revoked`；项目/会话入口显示不可用、本地会话状态页不挂 iframe；文件/代理/派发拒绝并审计 `NODE_REVOKED`；重复撤销幂等 200；凭据/文件仍在本地不删除（对应 A2）。 |
| T6 | Portal 配置 `minAgentVersion`/`minDshVersion`/允许协议；server 节点可用 | ① 旧版本/未知 protocol 节点 hello；② 版本满足节点 hello；③ 对不兼容节点调用派发/embed/文件/列表状态；④ 内置 server 节点创建项目/派发回归；⑤ 查看不兼容节点 UI 文案 | 不兼容 hello 被拒且记录已知版本、状态 `incompatible`；不派发/不代理/不文件 RPC，错误明确含当前/最低版本；满足版本节点正常在线；server 节点完全不受影响；状态与文案符合界面 §3.1（对应 A2、A14）。 |

### 4.2 本地 Node Agent、安全与脱敏（A3 / A11）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T7 | macOS/Linux 本机；`node-agent` 可启动；`lsof`/`ss` 可用；fake 或真实 stock DSH | ① 启动 `moss node` 至 hostReady；② 检查 Node Agent/Bridge/DSH Host 全部 LISTEN socket 与进程；③ 检查 DSH 命令行 bind/port；④ 关闭 Node Agent 后检查子进程回收 | 所有本地监听均 `127.0.0.1`（或 UDS）；无 `0.0.0.0`/`::`/公网监听；DSH 仅回环随机端口；sigterm 时 Bridge/DSH 正常终止；无公网入站/远程 shell（对应 A3）。 |
| T8 | Node Agent + 本地 Bridge 启动；读取 Bridge 随机 token（仅测试） | ① 无 token/错误 token 调 Bridge 命令/事件端点；② 正确 token 拉取命令；③ 通过 Gateway 发送白名单外帧/非法 type/伪造 nodeId；④ 静态审查/测试插件只用 DSH 公开 API，未改 `@deepseek-ai/*`；⑤ 尝试向 Bridge 注入任意 shell/命令类型 | 无/错 token 返回 401 且无副作用；Bridge 只接受白名单命令；未知帧/错 nodeId 拒绝并审计；插件仅用公开 `sessionController`/`workspaceRegistry`/`session/event`；DSH 包 checksum/git diff 无改动（对应 A3）。 |
| T9 | 完整配对+dispatch+文件+日志路径；捕获 Portal/Control/Node 日志与 PG 相关表 | ① 触发配对、token 重连、心跳、派发、Report、文件下载、撤销、拒绝；② 扫描日志/响应/PG 表/审计 detail 是否出现 nodeToken、pairingCode、confirmToken、DSH cookie/launch token、模型 key、Prompt 全文、文件内容、未授权绝对路径泄露（授权展示的 `Moss 主目录` 配置除外）；③ 检查 credentials/config/run 权限；④ 检查 TLS 配置 | 无任何秘密/正文/密钥/文件内容；审计仅有允许的字段；文件权限 0600/目录 0700（真实文件）且启动校验拒绝宽松权限；Node 连接使用真实 TLS 校验、无 `NODE_TLS_REJECT_UNAUTHORIZED=0`；日志扫描通过（对应 A3、A11）。 |

### 4.3 Principal × Node 绑定、Moss 主目录与项目目录（A4）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T10 | 两个 Principal（A、B）与 Workspace；A 已配对节点 N | ① B 查询 N/撤销 N/embed N/创建任务指定 N；② A 创建节点时尝试把同一 N 再绑定到 B；③ 跨 Principal 直接调用 Control local-dispatch/文件/confirm；④ A 创建本地项目，B 访问该项目/会话/文件 | 跨 Principal 全部 403/404（不泄露存在性）；node_bindings 唯一约束阻止 N 再绑定；B 不看到 A 节点/项目/文件；审计记录拒绝；A 正常可用（对应 A4）。 |
| T11 | 节点 N 在线，`Moss 主目录` 存在（如 `/tmp/.../Moss`）；预置同名目录/文件/符号链接样本 | ① 通过 Control `ProjectDirRules` 与 Node `project.prepare` 测自动目录：中文「周报整理」、含空格标点、超长 50 字、纯标点、连续空格；② 同名冲突连续创建 3 个项目；③ 预置已有目录、同名文件、空串（模拟已存在自动路径）；④ 内部防御：构造绝对路径 `/tmp/x`、`C:\x`、`a/../b`、`./a`、`~`、`a//b`、NUL、超过 8 段/255 字；⑤ 在 MossHome 内建指向外部的符号链接及外部符号链接目录，尝试经过它创建；⑥ 读回 Task/node/TaskView/项目详情；⑦ 尝试 PATCH 改 nodeId/projectDir；⑧ 人工工作台路径不带 `actorSessionId` 直接 `POST /moss/web/tasks`（本地节点，自动生成目录）与 `POST /moss/web/tasks/{id}/local-sessions` 创建本地项目/会话 | 自动路径合规则：保留中英/数字、标点转 `-`、合并/去首尾 `-`、40 字截断、空则 `project`；冲突得到 `-2`、`-3` 且目录原子创建；同名文件拒绝；所有内部非法/逃逸/绝对/`..`/symlink 被拒并返回对应 `E_PROJECT_DIR_*`，MossHome 外无创建；Task 存相对 `projectDir`，`server` 任务 `project_dir` 为 NULL；节点不可换、目录不可改且无用户目录输入；Portal 展示 `Moss 主目录` 只读且无修改入口；人工路径可创建本地项目与会话且无需确认凭证（对应 A4、A15）。 |
| T12 | v37 Assignment/Task/Session 数据；A 拥有节点 N 与项目 P（node=N） | ① 创建/采纳/预留会话时尝试把 P 的会话写到 server 或另一节点；② 创建 Assignment 时 `nodeId` 与 targetSession.nodeId 不一致/未注册/未绑定/跨 Principal；③ 对本地项目/会话执行归档/重新打开/读取工作台；④ server 项目创建与派发回归；⑤ 检查 `V13` 旧行默认 node_id | 会话 node 必须等于项目 node，不等返回 `E_SESSION_NODE_MISMATCH`；Assignment 不一致/未注册/越权拒绝（`E_ASSIGNMENT_NODE_MISMATCH`/`E_NODE_NOT_FOUND`/`E_ACCESS_DENIED`）；既有绑定不自动迁移；server 项目 `node_id='server'`、`project_dir=NULL`，行为不变；V13 旧行兼容（对应 A4）。 |

### 4.4 本地派发、Report、幂等与恢复（A5 / A6）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T13 | 服务端 MAIN + 本地节点 N 在线（fake Node 或真实 Node+脚本化 DSH）；项目 P 绑定 N 且有会话 S | ① MAIN 工具 `session_continue`（或 session_dispatch continue_session）对 S 派发；② 检查 Assignment/Delivery/PG 事实与请求顺序；③ 检查 Node Gateway 收到 `assignment.dispatch` 字段及 envelope 一致性；④ 检查 Node SQLite `commands` 先落账再 `accepted`；⑤ Bridge 收到 prompt，turn/start/end，Portal 收到 `assignment.started`/`turn.event`/`assignment.report`；⑥ 查 PG Report/`session_events`、event.ack、MAIN wakeup | 在线检查先于建账；离线不建 Assignment；Assignment+delivery(dispatched) 先写，Node accepted 后 delivery acked；帧顶层/Envelope metadata/assignmentId/requestId/messageId/nodeId 一致；Node SQLite 先持久化再 accepted 并执行一次 prompt；turn 事件与 Report 幂等写入、带 `assignmentId`/`source=MAIN_ASSIGNMENT`/`CHILD_REPORT` 归因；终态 Report 产生唯一 wakeup 并唤醒 MAIN（对应 A5）。 |
| T14 | T13 已成功执行一笔本地 Assignment | ① 重发同一 `assignmentId+commandId` 命令；② 同 `requestId` 重试 Control local-dispatch；③ 重发相同事件/Report/event.ack；④ 并发两次相同 request 派发；⑤ 观察 prompt 调用次数、命令行数、Report 行数、wakeup 数 | 重复命令 Node 返回 `accepted {duplicate:true}`，SQLite 不新增命令、不二次 prompt；同 requestId 返回已有 Assignment，冲突参数报 `E_ASSIGNMENT_CONFLICT`；重复事件/Report/ack 幂等不重复写入/唤醒；并发仅产生一笔；stage 不因 duplicate 降级（对应 A5）。 |
| T15 | 同一会话 S 绑定本地节点；先后派发两笔 Assignment A1、A2（或一笔服务端+一笔本地? 本地） | ① 让 A1/A2 分别完成（或失败/中止）；② 检查两笔 Report 独立存储；③ 模拟 turn/end `completed`/`aborted`/`user`/失败；④ 检查 summary 超长截断、artifactRefs 过滤/相对路径、Report 不被覆盖；⑤ 模拟 A1 迟到 Report 到达 UNKNOWN 状态 | 每笔 Assignment 独立 Report，互不覆盖；`completed→ready`、`aborted`/`user`→dropped、其他失败→failed；summary ≤2000 且不带全文；artifactRefs 仅相对路径字符串、不读文件内容；迟到 Report 使 stage 自动 `REPORTED`；不产生重复唤醒（对应 A5）。 |
| T16 | 本地节点离线/不兼容/已撤销/未知；目标会话不存在/归档/ENDED；本地 Host 未 ready；server 节点正常 | ① 对不可用本地节点调用 session_continue/continue_session/session_dispatch execute；② 对不存在/归档/ENDED 会话派发；③ Node `hostReady=false` 时派发；④ 检查数据库 Assignment 数量；⑤ 对 server 项目/会话执行同样工具回归 | 不可用场景返回界面 §5.5 对应错误；**不创建任何等待执行的 Assignment**、不改派服务器；不存在/归档/ENDED 按既有错误码拒绝；hostReady=false 返回 `E_NODE_HOST_NOT_READY`；server 节点原 v37 派发/回传/停止行为不变（对应 A5、A6）。 |
| T17 | 本地节点 N 完成一次派发后断网/崩溃（或杀 Node Agent） | ① 断线后在 Control 发起新派发；② 等待 lease 过期；③ Node 恢复重连（旧 token）；④ 观察 Portal 自动 probe 请求与 Node `probe.result`；⑤ 检查 Assignment stage、delivery `reconciled_at`；⑥ 检查是否自动重发命令/改派 | 断线后新派发失败且不排队/不改派；已派发中断的 delivery 无 ack 且 lease 过期后派发 `UNKNOWN`；重连自动 probe，Node 返回账本状态（known/state/executed/reportKind/timestamps）；Control 只写对账事实，不重发/不改派；迟到 Report 写入后变 `REPORTED`（对应 A6）。 |
| T18 | 本地节点执行中产生未 ack 事件（outbox 有 pending）；Portal 收到前断开 | ① 断开 Gateway 连接并确认 Node `events.acked_at` 为空；② 重连；③ 观察 Node 重发未 ack 事件与 Portal 去重；④ 重复发送 `event.ack`；⑤ 记录 outbox 待补传数指标 | 未 ack 事件重连后按序重发；Portal 幂等写入后 ack；Node 写 `acked_at`，重复 ack 无害；不重复执行 prompt/不重复写 Report/唤醒；heartbeat/指标显示 pending 数归零（对应 A6）。 |
| T19 | 本地节点已配对并有命令/事件/probe 记录；Node Agent 进程可重启 | ① 执行一笔派发（含进行中与终态命令）；② 重启 Node Agent（保留 `MOSS_NODE_HOME`）并重连；③ 重发已终态命令；④ 检查 credentials 0600、SQLite 数据、outbox；⑤ 检查 Host 重启后 DSH Host 重建 | 重启后凭据/账本/outbox 仍在；已终态命令不重复执行；未 ack 事件继续补传；probe 能回答历史状态；无需重新配对；重启前已发起 prompt 不产生二次执行（对应 A6）。 |
| T20 | 本地终态 Report 已写入并创建 `main_wakeups`；服务端 MAIN Host 可控启动/停止 | ① MAIN 在线时轮询唤醒；② MAIN Host 不在线/停止时产生新 wakeup，再启动 Host；③ 重复认领/重复 ack/租约过期重认领；④ `progress/waiting` Report；⑤ 检查 MAIN 收到的 REPORT 信封与卡片 | 终态 Report 唯一 wakeup；Host 存活时认领并向 MAIN prompt（幂等 requestId `wake_<id>`），成功 ack DELIVERED；MAIN 不在线保持 PENDING，启动后补投；租约过期可重认领但不重复创建（wakeup 的 `claimToken` 等于 `claimId`；重认领覆盖 claim，旧 claim 的 ack 被拒绝）；progress/waiting 不唤醒；MAIN 信封卡片展示正确、不复制全文（对应 A6；报告归因见 T13）。 |

### 4.5 Portal Proxy、隔离 origin、缓存与文件（A7 / A8 / A9 / A10 / A11）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T21 | 本地节点 N 在线，项目 P/会话 S 绑定 N；浏览器已登录 Principal A；另一 Principal B | ① A 通过 Portal 打开本地会话/调代理（HTTP/WS）；② 未登录请求；③ B 带自己的会话访问 A 的 S/N 资源；④ 节点离线后请求；⑤ 检查 cookie/cookie名/active-node 依赖；⑥ 检查浏览器可见响应/JS | Proxy/Front Door 按 sessionId→nodeId 路由，不使用全局 active-node cookie；未认证 401、跨 Principal 403/404；离线/不兼容/撤销/不可用返回 409（embed/API）或 503（代理不可用）与界面文案；浏览器响应/脚本不含 node token/DSH cookie/launch token（对应 A7）。 |
| T22 | fake/真实本地 DSH 提供 HTTP、SSE、大响应；Node 在线 | ① 代理 GET 小文件/静态资源；② 代理 SSE（3 ticks）；③ 代理 2 MiB 响应并比对 SHA-256；④ 浏览器断开触发 cancel；⑤ 超时/上游错误；⑥ 401 cookie 刷新（Node 侧 DSH cookie 过期场景） | HTTP 状态/头/体正确；SSE 逐块 flush、不整体缓冲（首块/末块时间差符合 tick）；大响应字节/SHA 一致；取消释放 Node 侧流（v38 无应用层 pause/resume/credit）；错误映射 502/504 清晰；DSH cookie 刷新/重试不泄露给浏览器（对应 A7）。 |
| T23 | 本地节点 N 在线，DSH `/api/remote.mux` 可用；Node Gateway 可观测 | ① 浏览器在节点 origin 建 WS `/api/remote.mux`；② 文本/大二进制（300KB/1MB）双向；③ 关闭/取消；④ 并发多流与多个连接；⑤ 检查 Node 侧注入 cookie/剥离 set-cookie/Location 是否按节点 origin 重写 | WS 握手/帧/关闭正确，大帧字节一致；并发流各自独立完成（v38 无应用层并发流上限/credit）；取消释放；浏览器不收到 set-cookie/上游 Location；Node 侧 dsh cookie 不暴露；无全局 active-node 依赖（对应 A7）。 |
| T24 | 节点 origin 已配置/测试端口；已登录父页面；节点 N 在线 | ① 无 ticket 访问节点 origin `/__moss/auth`；② 重放已用 ticket；③ 过期 ticket；④ 篡改 ticket 的 principal/node/session；⑤ 节点 origin 携带 node cookie 访问母体 `/portal/api/nodes` / `/moss/web/*`；⑥ 伪造 Host 头/未注册 nodeKey 子域；⑦ 检查 Host 路由与 `WorkbenchForwardController` 行为；⑧ 跨 origin postMessage | 无/重放/过期/篡改 ticket 拒绝 401/403 且不设 cookie；成功 ticket 一次性设置 host-only cookie 并 302；节点 origin cookie 不能访问母体 API；未知节点 Host 拒绝/不泄露；母体路径不误走节点 Front Door；postMessage 只接受配置 origin/source（对应 A7、A8）。 |
| T25 | 真实浏览器、Portal+服务端 Host、本地 Node N 在线；项目 P 绑定 N 有会话 S；模型 key 可用（否则回复部分记未执行） | ① 登录 Portal，打开工作台；② 侧栏点击 P 下会话 S；③ 观察 URL/侧栏/主区域节点上下文栏/加载态；④ 检查 iframe 的 origin 与 localStorage；⑤ 在 DSH composer 发 Prompt 并等待回复；⑥ 检查 console/log | 不整页跳转，Moss 侧栏保留；主区域显示节点上下文栏 + 本地 DSH 会话；iframe origin 为节点独立 origin，其 localStorage 与母体及节点 B 隔离；Prompt 经代理到本地 DSH 并显示回复；无 console/log error；DSH 自身侧栏隐藏、文件面板按钮保留（对应 A8）。 |
| T26 | 两个在线本地节点 A/B（各有会话）与 server 主会话/项目会话；浏览器登录 | ① 打开本地 A 会话；② 切到 server 主会话（或 server 项目会话）；③ 切到本地 B 会话；④ 切回本地 A；⑤ 打开离线/不兼容/撤销节点项目会话；⑥ 模拟连接中断/节点状态变化；⑦ 观察 iframe 生命周期与 localStorage | 每次切换先加载态再只显示目标 Host；前一个节点的 `dsh.sessions.current`/localStorage 不污染另一节点/母体；不落到欢迎页/前会话；不可用节点不挂 iframe，主区域状态页 + 侧栏保留；连接中断显示重新连接/回主会话；节点状态变化自动更新（对应 A8、A14）。 |
| T27 | 本地节点在线；窄屏视口（如 390×844）；长节点名/会话名；会话不存在场景 | ① 窄屏打开本地会话；② 检查节点上下文栏/侧栏抽屉/状态页按钮；③ 打开不存在/无权会话；④ 点击状态页 `回到主会话`/`重新连接`；⑤ 检查长文本省略/title；⑥ 检查主题明暗（如可用） | 窄屏布局不横向滚动，Moss 侧栏为抽屉、节点状态保留；会话不存在显示不可用文案不跳欢迎页；按钮纵向排列可操作；长文本省略有 title；无 console error（对应 A8）。 |
| T28 | 本地节点 N 在线；DSH 静态资源（JS/CSS/字体等）；Node Gateway 流量计数可观测 | ① 首次打开节点 origin DSH 壳，记录经隧道静态资源字节/请求数/耗时；② 检查 Node Agent 压缩（gzip/br）与响应头；③ 再次打开同节点/同 DSH 版本；④ 带 `If-None-Match` 请求；⑤ 检查 `NodeAssetCache` 键与指标 | 静态响应按 `Accept-Encoding` 压缩且字节减少；首次后 Portal 缓存命中，重复打开不再经隧道搬运完整 JS/CSS bundle；ETag 匹配返回 304；缓存键含 nodeId/dshVersion/path/encoding；字节/耗时由测试侧记录，Portal 仅提供 `NodeAssetCache.stats()`（entries/bytes/hits/misses，无压缩比/首屏耗时产品指标）；HTML/API 不被缓存（对应 A9）。 |
| T29 | T28 后已有缓存；可切换 DSH 版本/撤销节点/限制缓存大小 | ① 升级节点 DSH 版本后重新请求；② 撤销节点/节点离线后请求同一资源；③ 写入超过缓存上限的静态资源触发 LRU；④ 检查非静态/含 no-store 响应；⑤ 在受限带宽模拟（如限速代理）记录首屏字节/耗时 | 版本变化后缓存失效（重新经隧道）；撤销/离线不提供缓存页面/资源；LRU 淘汰后内存上限受控；no-store/API/HTML 不入缓存；受限带宽下第二次首屏明显减少传输字节/耗时（对应 A9）。 |
| T30 | 本地节点 N 在线；项目 P 绑定 N，目录含嵌套目录/文件/空目录；本地会话 S 已打开 | ① 点击 DSH 会话头右侧面板按钮/默认展开文件面板；② 列根目录/进入子目录/返回上一级；③ 点击下载小文件/大文件（校验 SHA）；④ 空目录；⑤ 列表超 1000 项；⑥ 检查 Portal 是否落盘文件；⑦ 检查项目详情无文件区 | 面板位于本地会话右侧、可收起/再次打开；只显示项目目录内目录/文件/大小；面包屑/返回正确；下载内容 SHA 一致且流式、不落 Portal 持久存储；空态 `还没有文件。`；超限返回错误不崩；只读限制无上传/编辑/删除；项目详情无文件分区/面板（对应 A10）。 |
| T31 | 项目 P 目录内有普通文件/子目录/指向外部的符号链接、指向内部的符号链接、同名特殊文件；另一项目目录 P2 | ① API/端口请求 `../`、绝对路径、encoding 绕过、NUL、控制字符；② 请求符号链接指向 `/etc/...`/MossHome 外；③ 通过路径访问 P2 或 MossHome 其他目录；④ 请求目录下载/不存在文件/权限 000 文件；⑤ 尝试 POST/PUT/DELETE 文件；⑥ 确认审计 | 越界/`..`/绝对/符号链接逃逸/跨项目/主目录外全部拒绝 `E_PATH_ESCAPE` 等并审计 `NODE_FILE_DENIED`；目录下载/不存在/权限错误映射明确；写操作不存在/405；审计只含相对路径/原因/字节，不含内容；合法文件可读/下载并审计允许（对应 A10、A11）。 |
| T32 | 节点离线/不兼容/已撤销/状态未知；或仅 Node 文件 RPC 失败但会话在线 | ① 在本地会话打开文件面板；② 节点离线后重新打开/刷新面板；③ 仅文件 RPC 失败；④ 无权限/403；⑤ 窄屏抽屉；⑥ 检查缓存与旧目录 | 节点不可用时主区域切状态页，文件面板不渲染目录/不展示旧缓存；仅文件失败时显示 `无法读取文件。` + 重试且会话保留；无权限显示对应文案不泄露文件名；窄屏抽屉默认收起、无横向滚动；下载失败不伪造成功（对应 A10、A14）。 |

### 4.6 鉴权、审计、边界与回归（A11 / A12 / A13）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T33 | Portal + 节点 API + Front Door 全部启用；两个 Principal；浏览器 session | ① 未登录/过期 session 调所有 `/portal/api/nodes/**`、`/confirmations`、节点 origin `/__moss/*`、代理；② 跨 Principal 资源访问；③ 跨站 Origin POST/PUT；④ 缺 CSRF/Origin 的修改请求；⑤ 节点 Gateway 尝试用浏览器 OIDC cookie；⑥ 检查响应/HTML 是否含 token/cookie | 一律 401/403；跨站/错误 Origin 写请求 403；节点 Gateway 不接受 OIDC/浏览器连接；节点 API cookie+Origin 模式生效；不泄露内部错误/秘密（对应 A11）。 |
| T34 | 已配对节点；Node Gateway 在线；fake Node 发送各种帧 | ① 错误/缺失 token、已撤销节点、协议不兼容、重复 hello；② 未知帧/畸形 JSON/超大帧/错 nodeId 的 dispatch/错 envelope；③ hostReady=false 派发；④ 非白名单命令/任意 shell 请求；⑤ 并发重连/旧连接替换；⑥ 检查审计 | 全部按协议拒绝/关闭/记录审计；无重复节点/错误执行；不开放任意 shell；v38 无应用层频率限流，按连接/帧上限约束；错误不含秘密/正文（对应 A11）。 |
| T35 | 预置触发全量审计的操作：配对/失败、撤销、认证失败、代理拒绝、文件允许/拒绝、派发接受/拒绝、确认创建/确认/取消/过期、节点状态变化 | ① 运行后查询 `portal_events`、`session_events` 与日志；② 扫描敏感字段（token/pairing/confirm/cookie/prompt/report 全文/文件内容/密钥/未授权绝对路径；授权配置 `Moss 主目录` 除外）；③ 校验审计字段完整性（actor/node/project/session/reason）；④ 检查重复审计幂等 | 关键事件均有审计且字段完整、可追溯；无秘密/正文/完整绝对路径；重复操作不产生重复事实/错误审计；日志结构化且脱敏（对应 A11）。 |
| T36 | 完整代码、v27/v33/v34/v35/v37 回归基线；server 节点与本地节点共存 | ① 运行全量 `mvn verify` 与 web 测试；② server 主会话/项目/会话派发、Report、停止、待处理、通知、DORMANT、信封渲染回归；③ 本地节点离线时 server 功能；④ `moss web` 单机路径；⑤ 检查 UI 是否新增 WorkItem/Assignment 明细/任务总台；⑥ 检查本地离线队列/槽位 | server 既有行为全绿；本地离线不影响 server；`moss web` 不破坏；无 WorkItem/Assignment 明细 UI/v39 队列/槽位；无 DSH fork（对应 A12、A13）。 |
| T37 | 文档/ADR 更新后 | ① `python3 scripts/check_docs.py`；② 检查 ADR 0039 编号 `next_number.py --claim` 结果/重复占用；③ 检查 `docs/architecture/overview.md`、`code-map.md`、`ROADMAP.md`、`README.md` 与交付文档一致；④ 范围审查（无外部 A2A、无自动文件同步、无生产部署/密钥） | 链接检查退出 0；ADR 编号合规且 `--claim` 保护；文档无第二事实源/过期指针；范围符合 PRD 不做清单（对应 A12、A13）。 |
| T38 | 实现完成 | ① 运行范围/架构审查清单（`ArchitectureTest`/`PortalArchitectureTest` 绿色）；② 检查指标与日志：配对/在线离线/心跳延迟/派发接受拒绝/重复命中/outbox/probe/代理字节/缓存命中/压缩比/文件允许拒绝/确认状态；③ 检查无 v39 调度器/槽位/离线排队/完整总台/外部 A2A/DSH fork/公网节点入站/自动同步；④ 运行 `lijinzhao/code-audit` | 架构测试全绿；指标/日志可观测且脱敏；无范围越界；审计无 blocker/high（对应 A13）。 |

### 4.7 前端节点状态、确认卡片与默认节点偏好（A14 / A15 / A16）

| ID | 前置 | 步骤 | 期望 |
|---|---|---|---|
| T39 | 工作台 + 测试数据：server 项目、本地在线/离线/不兼容/已撤销/未知状态项目、长项目名/节点名；已登录 | ① 打开侧栏检查项目前置图标：server 为绿色文件夹无角标，本地项目为设备（笔记本）图标各状态颜色/符号（在线无角标、离线斜杠、不兼容 !、已撤销 ×、未知 ?）；② 检查无额外图标/文字/圆点/第二行；③ hover/读屏 title/aria 含节点名/状态/上次在线或原因；④ 打开项目详情检查节点信息；⑤ 进入设置→节点检查节点卡片/状态/配对码/空态/加载/错误/成功/长文本 | 图标映射/颜色严格符合 interface §2.1/§3.1；单行 32px 不被撑破；title/aria 完整可读；项目详情展示运行节点/版本/Moss 主目录/项目目录且只读；设置节点卡片状态/文案/撤销确认/配对卡片/刷新/错误符合 §2.2/§5.1；无横向滚动（对应 A14）。 |
| T40 | T39 基础上，fake/真实节点连接可控制；设置页开着；本地会话打开中；已保存默认节点偏好指向某节点 | ① 心跳超时/断开/重连；② 标记版本不兼容；③ 撤销；④ 观察设置页、侧栏项目图标、项目详情、本地会话面板状态页；⑤ 让偏好节点变为离线/撤销，打开新建项目弹窗与偏好卡片；⑥ 检查自动刷新周期与手动刷新 | 状态变化在刷新周期内更新为对应状态与文案；本地会话打开中节点失效→卸载 iframe 显示状态页；偏好节点不可用显示警告且不静默回退服务器/要求另选；手动刷新失败保留旧列表并提示；状态读取失败不误报在线（对应 A14、A16）。 |
| T41 | 两个 Principal A/B；A 有本地节点；B 无/有自己节点；模拟节点状态接口读取失败 | ① B 打开工作台/设置/项目详情；② A 读取失败时 UI；③ 直接调用节点/项目 API 跨 Principal；④ 检查无障碍/读屏名称 | B 完全看不到 A 的节点/项目/文件/会话/状态；跨 Principal API 403/404；A 读取失败显示未知/重试而不隐藏项目也不误报在线；title/aria 可读（对应 A14）。 |
| T42 | 服务端 MAIN Host + 工具；本地/服务器节点；fake Node；PG/内存 | ① MAIN 调 `session_dispatch plan`（create_project/new_session 目标）与 `session_spawn`；② 检查提案行/事件/项目/会话/Assignment/Node 目录（确认前）；③ 调 `task_create`（MAIN）与带 actorSessionId 的 `POST /moss/web/tasks`；④ 尝试用工具/Control HTTP 确认或签发 token（枚举端点）；⑤ 尝试 `session_dispatch execute` 含 create/new_session 目标；⑥ 取消/过期/重复确认/并发确认；⑦ 检查工具输出/日志是否含 token/claimToken | 确认前 0 项目/会话/Assignment/目录；提案只含展示字段；模型工具/Control HTTP 无 confirm/token/cancel 端点且 `task_create` 返回 `E_CONFIRMATION_REQUIRED`；`execute` 含创建目标返回 `E_CONFIRMATION_REQUIRED`；取消/过期无副作用；重复确认 409 `E_CONFIRMATION_USED`/过期/并发 busy；无秘密泄露（对应 A15）。 |
| T43 | 浏览器真实工作台 MAIN 会话；T42 创建 create_project/new_session PENDING 提案；fake/真实节点 | ① 观察卡片出现在 assistant 消息下方；② 新建项目卡片修改项目名称（预填方案名，空值拦截）、项目描述（可留空，≤8000 字符）与运行节点（切服务器/本地/不可用选项禁用），无项目目录、项目提示词、本次任务字段；③ new_session 卡片改选项目（选项展示项目/节点/状态，节点不可用项目禁用；所选项目行内合并只读节点，无单独运行节点行，`title`/aria 含完整绑定说明）；④ new_session 卡片编辑/补充本次任务（空值/超 4000 字拦截，默认预填方案 brief）；⑤ 点击取消/确认；⑥ 确认后 loading→成功/失败；⑦ 刷新页面/重新进入；⑧ 多目标提案/长文本/窄屏；⑨ 检查卡片是否展示内部 nodeId/assignmentId/planId/token；⑩ 创建后进入项目详情确认项目提示词仍可后续编辑 | 卡片出现位置/结构/文案符合 interface §2.7；create_project 仅项目名称/描述与节点可编辑，项目目录按最终名称自动生成且无输入框/提示，无项目提示词/本次任务字段；新建项目确认只创建项目、不创建会话/Assignment；新建项目弹窗同样只填项目名称/描述/选节点；项目提示词创建后可在项目详情编辑；new_session 项目可选、节点合并在项目行只读随项目变化，本次任务可改/补充并校验；确认中禁用防重复点击；成功/取消/过期结果文案正确且卡片保留；失败保留可修改重试；长文本/窄屏不横向滚动；内部字段不显示（对应 A15；界面 §2.7）。 |
| T44 | 浏览器确认卡片 + 本地/服务器目标；可控制节点状态、目录、任务归档、Host 重启 | ① 确认前让节点离线/不兼容/撤销/未知；② 确认执行时注入目录创建失败（同名文件/权限/逃逸）；③ 确认后节点在 prepare 前离线；④ 确认后 Host 崩溃/租约过期重启执行器；⑤ new_session 传不同 nodeId（被拒）、传 projectDir（被忽略/不接受，按自动生成或任务目录），或改选节点不可用/不属于当前 Principal 的项目；⑥ 提交空白项目名称、超 8000 字的项目描述、空白/超长 brief（new_session）；⑦ 确认成功但后续派发失败重试（修改项目名称/描述或 brief 后重试）；⑧ 检查已建 ID 复用/不重复创建与最终执行项目属性/brief | 所有不可用/目录/项目属性/任务内容错误返回卡片内错误且方案保持可重试；create_project 确认成功只创建 Task，不创建 Session/Assignment；new_session 单独传节点报 `E_CONFIRMATION_NODE_FIXED`，改选不可用/越权项目被拒；空项目名称报 `项目名称不能为空`，超长描述报 `项目描述最多 8000 字符`；空/超长 brief 报 `E_BRIEF_REQUIRED`/`E_BRIEF_TOO_LONG`；可恢复失败清 claim/lease 与 token 哈希回 PENDING（旧 token 失效），须重新调 `POST /portal/api/confirmations/{id}/token` 取新 token 重试；校验失败（离线/非法字段）保持 PENDING 且不消耗 token；租约过期由新 Host 覆盖 claim 后旧 claim 失效；租约过期可由新 Host 恢复且 Task/Session/Assignment 不重复；执行使用确认后最终项目属性/brief；server 目标正常创建项目/会话派发；local 目标只在确认后 prepare 自动生成并创建 MossHome 内目录（对应 A15）。 |
| T45 | 设置→节点已打开；节点 N 在线/离线/不兼容/撤销各一；已有项目 P(node=N)；MAIN Host | ① 在偏好卡选择未设置/服务器/本地可用节点并保存；② 选择 disabled 节点尝试保存；③ 新建项目弹窗初始选中与警告；④ 未指定节点时 MAIN 提案解析；⑤ 显式指定节点覆盖偏好；⑥ 偏好节点不可用时提交新项目/MAIN 未指定；⑦ 修改偏好后查看已有项目/会话/Assignment | 偏好持久化/回读正确；不可用节点保存被拒；未设置偏好→默认服务器；已保存偏好可用→预选该节点；已保存偏好但不可用→不预选、显示警告并要求显式选择，禁止静默回退服务器；MAIN 优先级显式 > 偏好 > 服务器；偏好不可用返回 `E_DEFAULT_NODE_UNAVAILABLE` 直接告知原因；已有项目/会话/Assignment 节点不变；server 项目不受影响（对应 A16）。 |
| T46 | PG/内存偏好存储；两个 Principal；节点 N 归属 A | ① B 保存偏好到 N/读取 A 偏好；② A 保存后并发两次保存；③ 节点删除/撤销后读取偏好；④ 数据库约束/类型/长度测试；⑤ 审计/日志 | 跨 Principal 不可读/改他人偏好（403/404）；并发保存 upsert 幂等且后写一致；偏好不因节点撤销自动改服务器，返回 `unavailable` 提示；PG/内存契约一致；无秘密/日志泄露（对应 A16）。 |

## 5. 验收映射

| PRD 验收 | 用例 |
|---|---|
| A1 | T1、T2、T3 |
| A2 | T4、T5、T6 |
| A3 | T7、T8、T9 |
| A4 | T10、T11、T12 |
| A5 | T13、T14、T15、T16 |
| A6 | T17、T18、T19、T20 |
| A7 | T21、T22、T23、T24 |
| A8 | T24、T25、T26、T27 |
| A9 | T28、T29 |
| A10 | T30、T31、T32 |
| A11 | T9、T31、T33、T34、T35 |
| A12 | T36、T37 |
| A13 | T36、T37、T38 |
| A14 | T3、T6、T26、T32、T39、T40、T41 |
| A15 | T42、T43、T44 |
| A16 | T40、T45、T46 |

> 映射说明：PRD 的用例列为主映射（A1→T1–T3 … A16→T45–T46）；上表额外列出跨验收支撑用例（例如 T24 同时支撑 A8 的 origin 隔离、T31/T9 支撑 A11），不新增验收、不遗漏验收。若第 5 关发现用例拆分需要新增 ID，同步回写 PRD 与本文。

## 6. 结果

> 第 5 关实现与第 6 关验证后逐条填写：通过 / 失败 / 未执行，附命令输出/证据文件/截图路径；未执行必须写原因，不得写成通过。

| 用例 | 结果 | 证据 / 原因 |
|---|---|---|
| T1–T8（Node Registry/配对/心跳/版本/撤销/状态） | 部分通过（自动化）/ 未执行（短阈值配置实测、真实 WSS） | `NodeRegistryAndConfirmationTest`（8 项）覆盖配对/并发占用/过期/版本与协议拒绝/撤销/状态派生（含心跳超时窗口）；首次配对版本/协议不兼容保留 incompatible 节点行、失败重试时 requestId/messageId 与 proposedSessionId 轮换矩阵已断言，策略参数可经 `MOSS_NODE_*` 系统属性/环境变量覆盖，但 T3 的 100ms/500ms 短阈值与 T6 的部署配置切换未单独跑；真实 WSS 握手未执行。 |
| T9–T12（Node Agent、SQLite 账本、Bridge 鉴权、脱敏） | 部分通过（自动化）/ 未执行（脱敏扫描、真实 DSH） | `node --test node-agent/test/*.test.mjs`（22 用例）：项目目录规则/符号链接逃逸、SQLite 幂等/outbox/probe、Bridge 401/命令/结果/事件、Gateway 握手/心跳/event.ack、dispatch 先落账 accepted/duplicate/rejected、session.ensure、事件帧映射、内嵌模式隐藏 DSH 侧栏样式；真实 DSH 启动见下方手工冒烟行；脱敏无自动化 secret 扫描断言。 |
| T13–T20（本地派发、Report、outbox、probe、唤醒） | 部分通过（自动化）/ 未执行（Java 集成、真实链路、唤醒长轮询） | `NodeRegistryAndConfirmationTest` 确认状态机；`MossWebControlTest`（既有 Control 回归，43 项，无 v38 节点/确认/local-dispatch 引用）；`NodeAssignmentService` 本地派发/事件/唤醒仅有代码审查，无 Java 集成测试；`node-agent` 事件/outbox 假帧测试；`node --test web/test/*.test.mjs` 385 项全绿（含 `moss-session-tools` 36、`moss-main-dispatch` 10、`moss-task-tools` 7、`moss-runtime-plugin` 62、`moss-confirmations` 12、`moss-workbench-client` 57，覆盖 local-dispatch、确认计划/执行门禁与 server new_session 恢复/超时/错误映射（web 假 Control）；唤醒长轮询仅有代码审查，无自动化断言）。 |
| T21–T30（Portal Proxy/隔离 origin/缓存/文件/Front Door） | 部分通过（自动化）/ 未执行（真实浏览器+真实节点） | `NodeOriginResolverTest`、`NodeAssetCacheTest`、`NodeFrontDoorServiceTest`（10 项）、`NodeProxyTunnelTest`（2 项）、`NodeApiControllerTest`、Portal 153 项测试全绿（含 Spring 上下文、WebSocket 容器、Portal 页面回归）；`NodeFrontDoorServiceTest` 覆盖代理上游状态码/首事件错误/等待中断 504/Start 后首块前错误/超时重置并返回 502/504/HEAD 取消上游/撤销审计、下载路径错误映射/队列溢出/中途失败中止与取消；`NodeProxyTunnelTest` 覆盖队列溢出终态不被 END 覆盖与 openHttp 发送失败 cancel；`node-agent` 22 项测试覆盖文件列表/符号链接拒绝/Bridge/协议与事件、内嵌布局样式、`tunnel-proxy` 压缩/ETag/304/大响应分片/请求体分片/Location 重写；真实节点隧道端到端见下方手工走查行；真实通配子域 DNS/TLS 由 staging 手工验证（见下行）。 |
| T31–T38（鉴权、审计、边界、回归） | 部分通过（自动化，含 PG 迁移）/ 未执行（其余审计事件断言、脱敏扫描、指标检查、真实浏览器） | `PostgresMigrationTest` 7 项通过（含 V15 表/列/约束，Colima PostgreSQL 16）；`PostgresStoreContractTest` 通过（既有 store 契约；v38 新 JDBC stores 尚无完整契约，仅由 `PostgresV38StoresTest` 3 项冒烟与迁移验证）；`NodeRegistryAndConfirmationTest` 8 项通过（含配对并发占用、心跳超时、空描述编辑、失败重试 ID 轮换矩阵）；`MossWebControlTest` 43 项通过；Portal 新增 `NodeFrontDoorServiceTest`/`NodeProxyTunnelTest` 12 项；Maven verify 全量（harness 364 + portal 153）通过；web 385 项通过；node-agent 22 项通过；`NodeFrontDoorServiceTest` 已断言代理撤销时写 `NODE_PROXY_DENIED` 审计；其余 `NODE_*` 审计事件、脱敏/指标/T38 未自动化；真实 OIDC 浏览器会话由 staging 手工走查验证（见下行），生产 nginx 路由未执行。 |
| T39–T46（前端节点状态、设置、确认卡片、默认偏好、新建项目/会话确认） | 部分通过（自动化）/ 未执行（真实浏览器走查） | `web/test/moss-workbench-client.test.mjs` 57 项全绿，其中新增确认卡片小写 pending/executing 状态、`latestTurnOf` 与 turn 锚定不重复认领断言、server 项目绿色无角标文件夹与本地设备图标五状态（在线/离线/不兼容/已撤销/未知）及定稿配色变量断言、状态原因优先于默认 title 及异常提示/本地会话副文案断言；Host 执行器 `moss-confirmations.mjs` 12 项测试覆盖 create_project、local new_session、server new_session 已有 Assignment/acked/CANCELLED/prompt 超时、本次新建 Assignment 与预建失败清理、恢复路径读取失败不清理与传输未知；`node_list` 工具测试通过；节点设置/本地会话面板组件与 `moss-node-embed-client` 插件仍缺组件级自动化，真实浏览器截图走查（T25/T26/T39/T40/T43/T45）未执行。 |
| 真实 stock DSH smoke（`moss node` 启动真实 DSH） | 通过（2026-12-25 手工，macOS 本机 + staging 预发） | 本机以 `moss node --portal-url https://moss-preview.staging.skillmasterai.com --dsh-bin ~/.npm/_npx/ba069bf3c62e8296/node_modules/.bin/dsh --name 我的 Mac` 启动真实 DSH 0.2.3-alpha.3；Bridge/DSH 仅 `127.0.0.1` 监听；配对成功后节点 `nd-1bde266dd260` 在线（`reconnected=true`），自动创建 `~/Moss/projects/本地节点冒烟`，本地会话 `s_5c9b5cf19d62` 的 Prompt 经隧道到达本地 DSH 并返回 `OK`（10.3K tok），右侧只读文件面板列出 `hello.txt`（22 B）且下载内容为 `hello from local node`；内嵌模式隐藏 DSH 侧栏、文件面板与网格布局正常（修复 `ee1ac83`）。未检查浏览器 console。 |
| 真实浏览器走查（T25/T26/T39/T40/T43/T45） | 部分通过（T25 主流程手工通过，其余未执行） | 2026-12-25 在预发用真实 OIDC 登录、Chrome 手工走查 T25 主流程：从 Moss 侧栏打开本地项目会话不整页跳转、保留 Moss 侧栏与节点上下文栏；iframe 走节点独立 origin（`node-nd-1bde266dd260-preview.staging.skillmasterai.com`）；本地 DSH composer 发 Prompt 返回 `OK`；右侧文件面板显示 `hello.txt` 并可下载；内嵌隐藏 DSH 侧栏。T26（双节点切换）、T39/T40（全状态动态刷新）、T43/T45（确认卡片/偏好设置）未执行；localStorage 隔离与浏览器 console 未检查。 |

> 第 6 关定向复核后的未修 Medium 与边界见 [`technical-design.md`](technical-design.md) §10。当前自动化计数：harness 364、portal 153、web 385、node-agent 22。

## 7. 通过门禁

- 第 5 关完成后：`python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`node --test node-agent/test/*.test.mjs` 全绿（无 Docker / 无 DSH / 无模型 key 项在结果表如实标记「未执行」）。
- 真实浏览器走查：至少覆盖 T25、T26、T39、T40、T43、T45 的主流程；无 console/log error；截图脱敏后存证据。
- 新 ADR 编号：实现第 5 关先 `python3 scripts/next_number.py` 确认 `0039` 未占用并 `--claim 0039`；Flyway `V15` 编号人工核对（v37 V13 之后、v44 V14 已占用）。
- 运行 `lijinzhao/code-audit` 一轮并复审修复；无未处理 blocker / high。
- PR 模板五节齐（改了什么 / 关卡清单 / 证据 / 没做什么 / 已知问题）；关卡清单原样贴入。
