# 0039 · Node 入网、本地执行与主会话强制确认

- 状态：已接受
- 日期：2026-12-24
- 交付单元：[`v38-node-onboarding`](../versions/v38-node-onboarding/prd.md)

## 背景

v37 只有内置 `server` 节点：没有 Node Registry、配对/撤销、出站节点通道、节点绑定与默认偏好；本地 Mac 上的项目目录、stock DSH、只读文件与 Web 会话无法纳入同一控制面。同时，MAIN 直接调用 `task_create` / `session_spawn` 会在用户未确认的情况下创建项目、会话并派发，节点与目录也缺少统一约束。

## 决定

- **节点主动出站与单一控制面**：Portal 提供 `/node-gateway` WSS（`moss.node.v1`），Node Agent 只主动连出站，不开放入站端口；Control/PG 持有节点注册、绑定、配对码哈希、偏好、确认方案、Assignment/Report 与主会话唤醒；节点本地 SQLite 仅作交付账本/outbox。
- **一次性配对与短租约**：`MOSS-` + 10 位 Crockford 配对码（15 分钟、单次、仅存哈希）换取 32 字节 node token（仅存 SHA-256）；节点状态由连接与心跳窗口派生（`online/offline/incompatible/revoked/unknown`）；版本不兼容与撤销 fail closed；同一 nodeId 新连接替换旧连接。
- **Moss 主目录与相对项目目录**：节点本地配置 `Moss 主目录`（默认 `~/Moss`；仅上报路径字符串供 Portal 只读展示，不上传目录内容/不读取节点磁盘），Control 只存相对 `tasks.project_dir`；目录由 Node 按项目名称自动生成 `projects/<slug>`（冲突 `-2`/`-3`），拒绝绝对路径、盘符、`.`/`..`、NUL、符号链接逃逸与同名文件；Control 的 `ProjectDirRules` 是同一投影，Node 为最终裁决。
- **服务端确认方案为主会话创建的唯一入口**：`confirmation_proposals` 存 `create_project` / `new_session` 目标、一次性浏览器确认凭证哈希与执行租约；`GET /portal/api/confirmations` 与 `POST /portal/api/confirmations/{proposalId}/{token|confirm|cancel}` 仅在 OIDC 浏览器读取方案、签发/轮换确认凭证、确认与取消；Control `/moss/web/confirmations*` 只提供无确认凭证的展示、创建、执行认领/续租与结果接口；Host 插件 `moss-confirmations.mjs` 认领 `EXECUTING` 方案执行。MAIN 的 `task_create` 返回 `E_CONFIRMATION_REQUIRED`，`session_dispatch plan` 对 `create_project` / `new_session` 只生成方案，`execute` 含二者时返回 `E_CONFIRMATION_REQUIRED`；纯 `continue_session` 保持 v37 链路（本地目标走 `local-dispatch`）。`create_project` 确认只创建项目，项目提示词留空待详情编辑；`new_session` 确认可改选已有项目与 brief，运行节点随项目固定。
- **默认节点偏好 precedence**：显式节点 > 已保存偏好 > `server`；偏好节点不可用时返回 `E_DEFAULT_NODE_UNAVAILABLE`，不静默回退。
- **本地派发与回执**：`POST /moss/web/assignments/local-dispatch` 在创建 Assignment 前校验节点归属/在线/兼容、任务与会话节点一致；Node 先落账再回 `accepted`，重复命令返回 `duplicate:true` 不重复执行；节点 outbox 事件在 Portal 幂等入账后 `event.ack`；终态 Report 入 `main_wakeups`，Host 插件长轮询唤醒 MAIN；断线后通过 `probe.result` 只写对账事实，不重发/不改派；不提供离线队列或跨节点 stop。
- **隔离 origin 内嵌与只读文件**：每个节点由 Portal 配置的 `node-origin-template` 派生独立 origin；`POST /portal/api/nodes/{id}/embed` 签发 60s 一次性 ticket，节点 Front Door 交换 host-only `MOSS_NODE_VIEW` cookie（8h）；`/__moss/auth`（票据换 cookie）、`/__moss/embed/context`、`/__moss/sessions/{id}/files[/download]` 由 Portal Front Door 处理，其余 DSH HTTP/SSE/WS 经 `proxy.*` 隧道转发到节点 `127.0.0.1` 的 stock DSH；文件 RPC 由 Node `realpath`/逐段 `lstat` 最终裁决；本地 DSH 前端通过公开 `sidebarRightTabs.register` + `sidebar.right.pane.tab` 注册只读文件面板，并隐藏内嵌模式侧栏。
- **本地 Node Agent**：独立 `node-agent/` 包（Node 24、内置 SQLite；WebSocket 使用 Node 内置实现，无第三方依赖）；`moss node` 管理 `~/.moss/node/`（0700）、`config.json`/`credentials.json`（0600）与 `dsh-home/profiles/moss-node/bridge.json`（0600，经 `MOSS_NODE_BRIDGE_CONFIG` 传递；同 UID 进程共享 OS 用户边界）、单实例锁、回环 Bridge（仅 `127.0.0.1` + 每次运行 256-bit Bearer token）、stock DSH 子进程（独立 `DSH_HOME` 与 `moss-node` profile，仅复制本地 Bridge 与 embed client 插件）、文件 RPC 与代理隧道；崩溃退避重启、断线指数退避重连。
- **不做**：持久化队列/槽位/并行预算/调度器、离线排队、自动重试/改派、跨节点 stop/clearQueue/Attention 流转、外部 A2A Gateway、自动文件同步/上传/编辑、Windows 节点、DSH fork/patch、生产通配 DNS/TLS 配置（属私有部署仓）。

## 影响

- 新增 Flyway `V15__nodes.sql`（`nodes`、`node_bindings`、`node_pairing_codes`、`principal_node_preferences`、`confirmation_proposals`、`main_wakeups`、`tasks.project_dir` 与约束）；v44 已占用 `V14__session_title_and_read.sql`，v38 节点迁移顺延为 `V15`，`sessions.title` 非空白约束落在 `V16__session_title_not_blank.sql`；旧 `server` 任务 `project_dir` 为 NULL。
- 控制面新增 Node/Front Door/确认 API；节点 origin 请求由最高优先级 Filter 在 Spring Security 之前分流，OIDC 与节点 cookie 各自只生效于自己的 origin；`/node-gateway` 不要求 OIDC 会话而以节点握手鉴权。
- 工作台 UI 增加节点状态文件夹图标、设置→节点、默认节点偏好、新建项目节点选择、项目详情节点信息、内嵌本地会话面板与主会话确认卡片；移除新建项目弹窗的目录/提示词输入。
- 真实通配子域 DNS/TLS 与 nginx 路由、真实 stock DSH 端到端与真实浏览器走查需在部署环境/真实节点补齐证据（见测试方案结果表）。
