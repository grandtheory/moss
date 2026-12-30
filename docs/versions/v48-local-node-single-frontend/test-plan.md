# v48 · 本地节点与单前端本地会话 · 测试方案

> 状态：已确认（第 4 关，2026-12-28）
>
> 关联：[`prd.md`](prd.md) · [`interface.md`](interface.md) · [`technical-design.md`](technical-design.md)

## 1. 测试范围与目标

验证五组事实与一条硬边界：

1. **节点入网与节点运行时**（A1–A2）：配对/凭据/心跳/撤销/版本、stock DSH 仅回环、Bridge 鉴权、无公网入站、本地密钥/JSONL 不出本机。
2. **统一项目/会话与目录规则**（A3）：绑定、`projectDir` 自动生成与越界拒绝、`node_id` 一致不迁移、确认提案与默认节点。
3. **本地派发与对账**（A4–A5）：在线定向派发、账本/outbox、probe、重复/迟到/重启、MainWakeup、dropped Report。
4. **单 Portal 前端**（A6–A9）：项目树节点状态、创建/确认卡片、工作台内本地会话（历史/Prompt/流/停止/重命名/已读/归档/删除）、状态页、DSH 风格右侧只读文件树与预览；无 iframe、独立节点域名、本地 DSH 静态资源隧道；浏览器只访问 Portal 同源。
5. **安全、回归与范围**（A10–A11）：Principal/节点绑定/Origin/白名单/审计脱敏；v27/v33/v34/v35/v37 服务器路径与 `moss web` 单机路径回归；无调度器/离线排队/第二套本地数据模型。

不做：Lattice/Agent Network/Project Agent、v39 调度器、离线排队/自动改派、文件写入或同步、DSH 内核 fork、Android/TWA。

## 2. 测试层级与落点

| 层 | 位置 | 覆盖 |
|---|---|---|
| Domain / Application 单测 | `core/domain/src/test/...`、`core/application/src/test/...` | `ProjectDirRules`、Node/Status 派生、Session `archivedAt`、确认提案状态机、本地目录/会话校验、本地会话管理规则 |
| Store 契约 + PG 迁移 | `core/harness/src/test/...`（内存 + Testcontainers PostgreSQL 16） | `NodeStore`/`Binding`/`Pairing`/`Preference`/`Confirmation`/`MainWakeup` 契约；`V15`/`V16` 空库与 v14 旧库迁移、旧行默认值、约束/索引 |
| Control API / Gateway 集成 | `core/harness/src/test/...`、`services/portal/src/test/...` | `MossWebControl` 本地会话元数据/标题/已读/管理；`NodeGateway` WSS 握手/心跳/撤销/派发/probe/帧流；`LocalSessionApiController`/`LocalFileApiController` MockMvc 与流 |
| Node Agent 单测/集成 | `node-agent/test/*.test.mjs`（`node --test`） | 凭据 0600、账本/outbox 幂等与重启、project-dirs、Bridge 鉴权、stock DSH 启动参数、`/connect` 单 mux 重连、DSH RPC 白名单、file-rpc 越界/符号链接/限制/分块 |
| Web 插件/工作台单测 | `web/test/*.test.mjs` | 节点状态/新建项目/确认卡片/默认节点/本地会话管理/文件只读装饰；adapter 方法拦截、错误映射、stream handle、descriptor 还原、服务器透传 |
| 真实浏览器走查 | Chrome/CDP（或仓库既有浏览器脚本）驱动 Portal 测试实例 | A6–A9 的页面结构、交互、网络同源断言、切换隔离、状态文案与窄屏；多节点用两个 `moss node` 实例（不同 `MOSS_HOME`） |
| 真实本地 DSH 冒烟 | macOS + 真实 stock DSH + NodeAgent + Portal 测试实例 | 单 API peer `/connect` + 单 mux、真实会话 follow/prompt/stop/rename、文件列表/预览；模型 key 缺失时记录未执行 |
| 回归 / 架构 / 文档 | 全量 Maven + Node 测试、`ArchitectureTest`、`PortalArchitectureTest`、`python3 scripts/check_docs.py` | v27/v33/v34/v35/v37、v46 结构、文档链接、ADR 0052、旧 V38 面清理 |

## 3. 环境与命令

- 环境：JDK 25、Maven 3.9+、Node 22+、Docker（Testcontainers PostgreSQL 16；无 Docker 时 PG 用例记录未执行，不以内存替代）、macOS 本机 stock DSH、Chrome/CDP。
- 仓库根常用命令：

```bash
python3 scripts/check_docs.py
mvn -B -ntp -f core/pom.xml verify
mvn -B -ntp -f core/pom.xml install -DskipTests
mvn -B -ntp -f services/portal/pom.xml verify
node --test web/test/*.test.mjs
node --test node-agent/test/*.test.mjs
```

- 真实浏览器走查前启动：Portal 测试实例（OIDC/测试登录 + PG）、至少一个（切换测试两个）本地 `moss node` + stock DSH、真实模型 key（未提供则本地模型调用用例标记未执行，协议/传输/无模型文件与状态用例照测）。
- 证据：每轮测试在 `docs/versions/v48-local-node-single-frontend/evidence/`（或 PR 说明）记录命令、环境版本、通过/失败/未执行原因；未执行不得写为通过。

## 4. 用例表

### 4.1 节点入网、凭据、心跳与本地 stock DSH（A1–A2）

| ID | 用例与步骤 | 对应验收 | 预期 |
|---|---|---|---|
| T1 | Principal 在 `设置 → 节点` 生成配对码；启动真实 `moss node` 以配对码走真实出站 WSS `/node-gateway` 完成 `node.hello`；检查 PG `nodes`/`node_bindings`、本机凭据文件权限与内容 | A1 | 配对成功返回 `nodeId` + node token；PG 仅存 token 哈希与 pairing code 哈希/过期/used；凭据文件 0600；节点出现在列表且 `ONLINE`；`server` 节点仍在 |
| T2 | 过期配对码、重复使用配对码、错误/缺失 token、已撤销 token、协议/最低版本不兼容的 hello 与心跳；重复连接/错误握手 | A1 | 全部 fail closed；不创建绑定/不更新在线；错误码可区分；不泄露哈希/token；已撤销节点断开并拒绝重连；server 节点不受影响 |
| T3 | 配对后心跳上报版本、能力、`mossHome`、`lastSeenAt`；关闭 NodeAgent 或停止心跳超过阈值；重连；读取节点/catalog 状态 | A1 | 节点派生 `ONLINE` → 心跳超时/断开 `OFFLINE`，`lastSeen` 正确；重连恢复 `ONLINE`；`mossHome`/版本/能力只读展示；状态不落库状态列；超时在一个刷新周期内反映 |
| T4 | 对在线节点执行撤销；观察 hub 连接、后续命令/重连、审计、项目/会话入口 | A1、A8 | 节点立即断开并标 `已撤销`；后续 hello/帧/派发全部拒绝；项目和会话仍可见但不可访问；审计记录撤销（不含 token）；不改派服务器 |
| T5 | 检查 PG/配置/日志/审计中的 node token、配对码、确认凭证、DSH cookie；检查凭据文件权限与日志脱敏 | A2、A10 | PG 只有哈希；日志/审计无明文 token/cookie/prompt/文件内容；凭据 0600；错误日志仅元数据 |
| T6 | 启动 `moss node`，检查本地 DSH 进程/profile/监听地址；确认无 embed/iframe 插件、无 DSH 源码改动；记录启动版本 | A2 | stock DSH 仅监听 `127.0.0.1` 随机端口；profile 为 `dsh-base` + `dsh-web-app` + `moss-node-bridge`；`git diff` 无 `@deepseek-ai/*` 改动；进程退出可被 NodeAgent 监督重启 |
| T7 | 向本地 Bridge 发送无 Bearer、错误 Bearer、正确 Bearer 请求；扫描本机监听端口与外部入站连接 | A2 | 未鉴权请求 401/403；正确 Bearer 才可执行 Bridge 命令；Bridge/DSH 仅回环；无公网入站端口；出站只有节点网关连接 |
| T8 | 在本地放置模型密钥、skills/tools、DSH JSONL、项目文件；完整走一次会话/派发/文件预览；扫描 Portal PG/磁盘/对象存储/日志与网络请求 | A2 | 本地密钥、skills/tools、JSONL、项目文件不出现在 Portal 存储或日志；文件内容只在按需读取响应中；Portal 不持久复制本地文件 |
| T6a | 真实 stock DSH `/connect?token=...&interactions=answer` API peer 验证：单 mux 持久连接、重复 attach 409、关 socket 后旧 cookie 401、同 launch token 重新 `/connect` 取新 cookie 并恢复；流中断与一元 401 重试 | A2 | NodeAgent 只建立一条 `/api/remote.mux`；关闭后活动流收到错误并清理、cookie 重新获取、后续请求恢复；不出现重复 attach；流不静默错配 |

### 4.2 统一项目/会话、目录规则与确认（A3）

| ID | 用例与步骤 | 对应验收 | 预期 |
|---|---|---|---|
| T9 | 对等价样例分别执行 Java `ProjectDirRules` 与 Node `project-dirs.mjs`：中文/字母/数字/标点/空白/超长 40/空名、连续 `-`、首尾 `-`、保留字样式、同节点冲突 `-2`/`-3` | A3 | 两端 slug 与冲突结果逐字符一致；空名生成 `project`；最长 40；非法输入一致拒绝 |
| T10 | 创建 `Principal × Node` 绑定，尝试第二 Principal 绑定同节点；尝试跨 Principal/跨 Workspace 访问节点/项目/会话；检查 Task/Session/Assignment 的 `node_id` 一致性与默认节点偏好变化后既有对象 | A3 | 一节点只绑定一个 Principal；跨主体访问 403/404 且不泄露；Task/Session/Assignment `node_id` 必须一致；偏好变化不迁移已有项目/会话；`server` 项目 `projectDir` 为 null |
| T11 | 新建本地项目（显式节点/默认节点/服务器），Node 不存在目录时自动创建；构造目录同名文件/权限失败/节点离线/目录冲突；检查 PG Task/目录副作用 | A3 | 自动生成 `Moss 主目录/projects/<slug>` 并创建；冲突追加 `-2`；失败返回对应文案、不留下 PG Task/半成品会话；目录位于 `mossHome` 内；不提供用户目录输入 |
| T12 | 向 Node `project.prepare`/`session.ensure`/文件 RPC 传入绝对路径、`../`、`.` 段、反斜杠/NUL、符号链接目录/文件、主目录外路径、跨节点/未绑定会话 | A3、A9 | 全部拒绝；不创建/不读取项目外文件；错误码符合 DSH/界面映射；越界拒绝写审计且不含路径内容以外的敏感信息；项目目录边界在 Node 端二次校验 |
| T26 | 生成 `create_project` / `new_session` 确认提案（含 MAIN 会话、Principal、节点/项目、名称/描述/任务、过期时间）；确认前查 PG/本地目录/Assignment；重复确认、并发确认、错误/缺失/过期确认凭证、用户修改字段、取消、过期、确认时节点转离线/项目归档/名称超限 | A6 | 生成提案无任何对象/目录/Assignment 副作用；模型不能自行确认；凭证只存哈希且一次性原子消费；重复/并发只执行一次；取消/过期不可执行；确认时再次校验节点与字段，失败保留可修改且不创建等待 Assignment；修改项目名后重新生成 `projectDir` |
| T27 | 浏览器/组件测试：MAIN 聊天流中新建项目与新建会话确认卡片；字段编辑、节点/项目下拉禁用原因、取消/确认/过期/失败/完成态文案；窄屏布局；不展示内部 ID/凭证；模型误调 `ask_user_question` 时验证 Host 守卫拒绝且不出现原生提问卡 | A6 | 卡片位置/字段/按钮/文案与界面 §2.7、§5.6 一致；不可用选项禁用并标原因；编辑后提交最终值；不出现 `nodeId`/`assignmentId`/`planId`/token；完成后保留结果态且不可重复提交；有 pending 方案时 `ask_user_question` 返回 `E_CONFIRMATION_PENDING`、无原生提问卡/待处理，确认或取消后可正常提问 |

### 4.3 本地派发、账本、对账与恢复（A4–A5）

| ID | 用例与步骤 | 对应验收 | 预期 |
|---|---|---|---|
| T13 | 端到端：服务端 MAIN 对本地项目会话发起任务（真实或测试 rig 的 Portal + NodeAgent + Bridge + 本地 DSH）；检查 Assignment 创建时序、Node Gateway 派发、SQLite 落账、Bridge、DSH turn、事件与 Report、PG v37 事实/归因、MainWakeup | A4 | prompt 前先有 Assignment；Node 先落 SQLite 再 ack；本地 DSH 执行；`accepted/started/turn/report` 顺序与归因正确；Report 写入 v37 且 MainWakeup/完成摘要可见；不创建服务器 DSH 会话 |
| T14 | 同一 Session 连续两笔 Assignment、相同 `requestId`/`messageId`/命令键重复投递；重发失败后重试 | A4 | 同键幂等返回已有结果、不重复执行/报告；多笔 Assignment 的 Report 各自独立不覆盖；不同键各自执行 |
| T15 | 节点离线、不兼容、已撤销、状态未知时从 MAIN 派发/对本地项目创建会话；检查 Assignment/queued 行、是否改派 server、工具错误 | A4 | 返回明确错误且界面文案对应；不创建等待执行的排队 Assignment；不改派、不重试到 server；无节点执行；审计记录拒绝 |
| T16 | MAIN 工具链（`session_continue`/`session_dispatch`/`session_spawn` 与创建项目/会话确认工具）对本地目标：precheck、计划/确认/执行、Envelope、Assignment 创建与归一化；服务器目标对照 | A4 | 本地目标生成确认/方案后才创建/派发，Envelope 字段与请求 ID 正确；确认前无对象；server 目标仍走原路径（并见 T43） |
| T17 | 投递顺序与可靠性：Node 收到 dispatch 时 SQLite 先写后 ack；断网/关闭 ack 后重发；Node outbox 事件在 ack 前不丢、ack 后不重发；检查账本/outbox 行 | A4、A5 | 不出现未落账先 ack；事件收到 `event.ack` 才完成；重连补传未 ack；重复事件不重复写 PG/不重复唤醒 |
| T18 | 本地完成/等待/失败 Report 与 MainWakeup：`lastTurn`/结果摘要/运行状态在 Portal 可见；同 Session 多 Assignment 完成；重复唤醒幂等 | A4 | MainWakeup 只投递一次、失败可重试不重复唤醒；Portal 最近轮次/运行中/待处理与完成简报正确；旧 `ResultPack`/`lastTurn` 读面兼容 |
| T19 | 本地派发进行中断开节点网络/杀 NodeAgent；重连或重启后 Portal 自动 `probe`；检查 delivery/Assignment 派生阶段与晚到 Report | A4、A5 | 不断线期间不静默丢单/不重复执行；重连 probe 返回账本状态，Portal 按 v37 派生 `UNKNOWN`/`REPORTED`；晚到 Report 正确归并；无自动重发终态命令 |
| T20 | 重复 turn/end 事件、重复 Report、迟到 Report（终态/取消后）与不同 Assignment 交错 | A4、A5 | 幂等键阻止重复写入/唤醒；迟到 Report 正确关联；不覆盖已终态/取消事实；无重复执行 |
| T21 | 结束并重启 NodeAgent：凭据、SQLite 账本/outbox、未 ack 事件保留；重启后用原 token 重连并补传；检查本地 DSH 会话 JSONL 恢复 | A5 | 重启后无需重新配对即可重连；账本/outbox 完整；未 ack 事件补传一次；已终态不重放；本地 DSH 可重新 follow 既有会话 |
| T22 | 重复 `probe`/outbox 补传/命令与重复 `event.ack`；并发重连 | A5 | probe/补传/ack 幂等；重复结果不重复写/唤醒；hub 不重复挂接同一节点连接；无泄漏活动流 |

### 4.4 工作台、本地会话单前端与状态（A6–A8）

| ID | 用例与步骤 | 对应验收 | 预期 |
|---|---|---|---|
| T23 | 工作台项目树/列表渲染服务器项目 + 多个本地节点项目；核对单行结构、设备图标+角标（在线/离线/版本不兼容/已撤销/状态未知）、title/aria；无顶层「本地 Agent」入口；节点/catalog 加载失败 | A6 | 本地/服务器项目并列同一树；状态图标/颜色/文字与界面 §2.1、§3.1 一致；单行不换行；不误报在线，读取失败显示状态未知且不隐藏项目；不新增顶层入口/任务总台 |
| T24 | 新建项目弹窗：默认/显式节点选择、节点选项禁用原因、无可用节点提示、创建本地/服务器项目、加载/错误/窄屏、项目目录自动生成不展示输入；创建后项目详情显示运行节点/项目目录/节点状态 | A6 | 节点选项与文案符合 §2.3/§5.2；本地创建走 `projectDir` 自动生成；错误保留输入；项目详情显示 `运行节点`、`项目目录`（本地）/服务器内置、异常提示可读；不显示文件区 |
| T25 | 设置 → 节点默认节点偏好：读取/保存/清空回服务器、不可用节点警告、保存失败、无权限；新建项目未显式指定时优先级 | A6 | 偏好只影响新建项目且优先级 `显式 > 偏好 > server`；偏好不可用时不静默回退并要求另选；已有项目/会话 `node_id` 不变；文案/加载/错误符合 §5.6 |
| T28 | 真实浏览器：点击本地会话，在主工作区打开；验证历史加载、发送 Prompt、流式回复/事件、停止当前轮、文件面板入口；检查页面 URL/标题不变、Moss 侧栏可见、无 iframe、无独立节点 origin、无本地 DSH 静态资源请求 | A7 | 会话完整走通；历史由 Portal/本地 DSH 经 BFF 路由；无 iframe/独立域名/欢迎页；停止按钮工作；浏览器仅加载 Portal 资源；无 console/log error（模型 key 缺失时标记模型回复未执行，其他项照测） |
| T29 | 同一浏览器依次切换 服务器会话 ↔ 本地节点 A 会话 ↔ 本地节点 B 会话 ↔ 服务器会话；每次检查加载态、会话内容、节点栏、右侧栏、选中态、历史/流状态 | A7 | 只切换主区域；无上一节点会话/文件/流残留；不落欢迎页；先加载态后目标内容；旧流被取消；侧栏保持可见；无 console/log error |
| T30 | 浏览器 DevTools/代理记录网络与路由：本地会话所有请求域名、路径、WebSocket、cookie/localStorage；检查无 node token/DSH cookie、无 `/node-gateway` 浏览器连接、无本地 DSH 端口/域名请求 | A7、A10 | 所有本地会话/文件请求只到 Portal 同源 `/portal/api/**`；无 iframe/独立节点域/隧道静态资源；浏览器不持有 node token/DSH cookie；服务器 `/api/remote.mux` 仅用于服务器会话；无跨源泄露 |
| T31 | `moss-local-session-client` 契约单测：`session.list` 合并/分页透传、本地 summary 字段、follow/page/prompt/cancel/rename 返回形状、NDJSON 流/取消/错误、`RemoteStreamHandle` 语义、`workspaceFiles` 形状转换（base64→Uint8Array）、本地不支持方法错误、服务器 sessionId 完整透传、descriptor 还原与不可配置保护 | A7 | 所有本地拦截方法/流/错误符合 DSH 形状；服务器调用逐参透传不被改写；卸载后原方法恢复；不可配置时零拦截；无未捕获异常/资源泄漏 |
| T32 | Portal API/UI：本地会话重命名（DSH 成功 + PG 标题/事件一致）、已读推进（单调、事件）、归档/取消归档、删除（非运行/运行拒绝、终态、本地文件不删）、最近轮次与运行状态在 catalog/工作台可见；跨节点/跨 Principal 负向 | A8 | 标题双写一致；已读单调且幂等；归档隐藏可恢复；删除仅非运行成功并隐藏、不可恢复；运行/最近轮次可见；越权拒绝且不泄露；服务器会话管理行为不变 |
| T33 | 本地派发运行中由人类在会话中点击停止（`aborted/user`）；检查 Assignment/Report/事件/唤醒与服务器副本；另测服务器 v37 停止对照 | A8 | 本地被停止的 Assignment 写 `dropped` Report 并按 v37 收口/唤醒；不误报 ready/failed；服务器 v37 停止行为不变；重复停止/重复事件幂等 |
| T34 | 集成/浏览器：节点离线、版本不兼容、已撤销、状态未知时项目/会话入口保留但标状态，打开显示对应状态页、禁用创建/打开/派发；节点恢复/撤销/版本变化后一个刷新周期内更新；未知来自 catalog 读取失败 | A8 | 项目不隐藏、不假装在线；状态/原因文案符合 §5.3/§5.4；禁用不可用操作；恢复后无需整页刷新即可重试/打开；已撤销无重试；状态未知不误判离线/在线 |
| T35 | 以 Principal B 请求/打开 Principal A 的节点、catalog、本地会话 context/stream/rpc、文件、归档/删除、确认提案；伪造 sessionId/nodeId/跨节点绑定 | A8、A10 | 全部 403/404（不泄露存在性/节点名/路径）；审计记录拒绝；B 的 catalog 不含 A 数据；服务器 sessionId 不能走本地 BFF，本地 sessionId 不能走服务器代理 |
| T36 | 浏览器/组件：本地会话加载态、连接中断、重连、会话不可用、离线/不兼容/已撤销/未知状态页的节点栏与文案；不可用时 rightbar 不渲染旧文件树/预览；重连恢复 stock conversation；窄屏节点栏/侧栏/状态页；重命名/已读/归档/删除的 UI 管理入口 | A8 | 文案与界面 §2.4/§5.3 逐字一致；保留 Moss 侧栏与节点栏；旧内容/旧文件树不残留；加载 token 过期结果丢弃；重试/回到主会话正确；窄屏无横向溢出；管理操作完成态/错误态正确 |

### 4.5 只读文件面板（A9）

| ID | 用例与步骤 | 对应验收 | 预期 |
|---|---|---|---|
| T37 | 本地会话右侧栏：首次打开会话默认收起（不自动弹出），点击会话头右侧面板按钮后显示 `文件` 标签；树根为 `项目目录：projects/...`、目录在前/文件在后按名排序、点击目录原地展开收起、点击文件打开预览标签（`×` 可关、`文件` 标签保留、`+` 宿主行为）；验证 Markdown/代码/图片/不支持类型；刷新/重新打开保持状态 | A9 | 交互与线上 DSH 右侧栏一致；无 `进入`/`下载` 按钮；预览由 DSH 渲染器只读展示；`只读 · 来自本地节点`、`项目目录`、底部提示可见；无文件内容落 Portal 持久化；窄屏右侧抽屉默认收起，无页面级横向滚动 |
| T38 | 文件 RPC 安全负向：`..`、绝对路径在项目外、`mossHome` 其他目录、符号链接文件/目录、目录穿越、未绑定/跨 Principal/跨节点/非本地 sessionId、会话已删除；检查审计 | A9、A10 | 全部拒绝并返回 DSH 兼容错误码；不泄露项目外文件名/内容；节点端 realpath/lstat 二次拒绝；审计允许/拒绝与字节计数写入且不含文件内容；路径不落 Portal 缓存 |
| T39 | 文件读取/限制/取消：大文件 `read` 行窗口与字节上限、非法 UTF-8/NUL、`readBytes` 范围/chunk/取消、`search` 结果/截断/排除/隐藏文件、目录项上限 `truncated`、节点离线/超时/断开时 BFF 错误；检查无写入/上传/删除/重命名/同步接口与 UI；`changes` ready-only 与手动刷新 | A9、A10 | 文本页/字节窗/截断/错误形状符合 DSH；`readBytes` chunk 在 1 MiB 帧上限内正确聚合、取消清理节点流；无任何写入面；节点不可用不返回旧缓存；仅文件读取失败时保留会话与树并可重试；无内容日志 |

### 4.6 鉴权、审计、白名单与回归（A10–A11）

| ID | 用例与步骤 | 对应验收 | 预期 |
|---|---|---|---|
| T40 | BFF 鉴权矩阵：未登录/会话过期访问节点/确认/本地会话/文件；跨源/缺失/错误 Origin 的 POST/PUT/DELETE；CSRF 规则；资源归属与节点绑定；SSE/NDJSON 流客户端断开后的清理 | A10 | 未认证拒绝；跨源 unsafe 请求拒绝；合法同源请求通过；归属/绑定错误 403/404；流断开取消节点流并释放 hub 关联/计数 |
| T41 | Gateway 与审计脱敏：错误 token/缺失 token/过期配对/已撤销/越界/派发拒绝/文件拒绝/重复命令/probe 结果/outbox 待补传/鉴权失败写入审计；扫描日志/PG/审计字段 | A10 | 审计事件齐全、可关联节点/Principal/操作/结果码；无 prompt 正文、文件内容、模型密钥、token、DSH cookie、确认凭证；敏感操作不遗漏；脱敏断言通过 |
| T42 | NodeAgent 白名单与本地边界：向 Gateway/NodeAgent 伪造未知命令、任意 `method`、任意 `sessionId`、`fork`/`create`/`attachment`/任意 HTTP 路径/对象、Bridge 未认证；检查 DSH RPC 方法白名单与文件路径边界 | A10 | 未知命令/方法/越权 session/未认证 Bridge 全部拒绝并记录；仅允许 §3.2/§3.3/§4.1 白名单；无任意 shell/文件写/任意 URL 代理；错误不导致 NodeAgent 崩溃/泄漏 |
| T43 | 回归：v27/v33/v34/v35/v37 的服务器派发/Report/MainWakeup/DORMANT/Attention/通知/`ResultPack`/`lastTurn`/工作台会话；服务器会话复用 Portal DSH 代理、重命名、已读、归档、文件面板；本地节点全离线时 server 项目/会话/派发/文件不受影响 | A11 | 服务器路径全部通过；本地离线不影响 server；旧读面/UI 行为不变；无数据库模式仍可启动（无节点时隐藏本地能力） |
| T44 | 范围与架构：检查无 v39 调度器/持久队列/每节点槽位/lease 调度/离线排队/自动改派/自动重试；无第二套本地项目/会话表或本地控制面；无 Lattice/Agent Network/Project Agent 运行依赖；`ArchitectureTest`/`PortalArchitectureTest`/依赖方向；`moss web` 单机启动与既有项目/会话流程 | A11 | 范围断言通过；依赖方向符合 v46 红线；`moss web` 无需节点即可使用既有功能；无第二数据模型/调度器 |
| T45 | 文档与清理：更新 `docs/versions/v48-local-node-single-frontend/{prd,technical-design,test-plan}.md`、ADR `0052`、`docs/architecture/{overview,code-map}.md`、路线图、`README.md`；`python3 scripts/check_docs.py`；`next_number.py`；扫描旧 V38 embed/iframe/frontdoor/asset cache/tunnel 引用与未使用文件；全量构建与测试（core、portal、web、node-agent） | A11 | `check_docs.py` 通过；ADR/架构/路线图链接有效且无重复事实；旧 V38 前端隧道/embed 代码与调用已删除或不在构建/运行路径；CI 新增 node-agent 测试并通过；PR 描述/证据完整 |

## 5. 验收映射

| PRD 验收 | 用例 |
|---|---|
| A1 | T1、T2、T3、T4、T5 |
| A2 | T5、T6、T6a、T7、T8 |
| A3 | T9、T10、T11、T12 |
| A4 | T13、T14、T15、T16、T17、T18、T19、T20 |
| A5 | T17、T19、T20、T21、T22 |
| A6 | T23、T24、T25、T26、T27 |
| A7 | T28、T29、T30、T31 |
| A8 | T32、T33、T34、T35、T36 |
| A9 | T12、T37、T38、T39 |
| A10 | T5、T35、T38、T39、T40、T41、T42 |
| A11 | T43、T44、T45 |

## 6. 通过门禁与记录

- 第 5 关实现完成后：单测、PG 契约/迁移、Portal MockMvc/集成、`node --test`、`web/test` 全绿；真实 DSH/Bridge 冒烟与真实浏览器走查（本地在线、离线、不兼容、已撤销、状态未知、节点切换、文件预览/窄屏）完成或按条件明确记录未执行；全量回归与分析见 T43–T45。
- 第 6 关提 PR 前：按 `lijinzhao/code-audit` 审计；所有阻断项修复并复跑；`python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`、`mvn -B -f services/portal/pom.xml verify`、`node --test web/test/*.test.mjs`、`node --test node-agent/test/*.test.mjs` 输出留档。
- 执行结果在实现/验证阶段追加到本节（用例、环境、结果、证据链接），不预先填写为通过。
