# 0052 · 本地节点复用 Portal 单前端，经 Portal BFF 路由本地 DSH

> 状态：已接受（2026-12-28，v48）
>
> 关联：`docs/versions/v48-local-node-single-frontend/{prd,interface,technical-design,test-plan}.md`

## 背景

v38 草稿用 iframe + 独立节点 origin 在 Portal 中重渲染本地 stock DSH 前端，带来本地静态资源隧道、状态隔离与第二套前端壳成本。v48 坚持单一控制面（Portal + Control PG）与单一 Portal 前端，只用本机 DSH 算力。

## 决策

1. **复用 Portal stock DSH Web 前端**（`ui-conversation` / `ui-chat` / `ui-sidebar-files` / `ui-sidebar-documentpreview`）渲染本地会话；新增 `moss-local-session-client` 浏览器插件，只对本地 `sessionId` 拦截 `remote.session` / `remote.workspaceFiles` 命名空间并路由到 Portal 同源 BFF；服务器 `sessionId` 原样透传，卸载时还原属性 descriptor。
2. **浏览器只访问 Portal 同源**：`/portal/api/local-sessions/**` 提供 catalog、NDJSON 流、DSH RemoteResult RPC、read/archive/delete；`/portal/api/local-files/**` 提供只读 DSH workspaceFiles 形状文件 RPC。无 iframe、无独立节点域名、无 embed ticket、无本地 DSH 前端静态资源代理。
3. **Node Gateway 仍为节点出站 WSS**：Portal 按 `sessionId → nodeId` 路由 `local.session.*` / `local.file.*` 帧；Node Agent 用 `/connect?token=...&interactions=answer` 取得 API peer Cookie 并维护**单条持久** `/api/remote.mux` WebSocket 调本地 stock DSH；关闭/401 时重新 `/connect`，活动流明确失败由前端重连。
4. **v37 权威不变**：Assignment/Report/probe/outbox/MainWakeup 保持；本地会话归档事实存 PG `sessions.archived_at`（V16），删除写 `ENDED` + `SESSION_ENDED`，本地文件/JSONL 不删；文件只读无写入面。
5. **不做**：Lattice/Agent Network/Project Agent 运行依赖、v39 调度器/离线排队、第二套本地项目数据模型、DSH 内核 fork。

## 后果

- Portal 维护同一套会话/文件 UI；本地节点只需升级 stock DSH 与 NodeAgent，不再搬运前端资源。
- 本地会话不支持服务器侧附件/`@` 文件引用与 fork；`remote.session` 对本地返回明确不支持错误，composer 入口禁用。
- 需要守住 DSH `RemoteNamespaceService` 可配置属性、stock session summary/follow 形状与 `ui-sidebar-files` 插槽契约；契约测试与真实浏览器走查见 v48 测试方案 T28–T39。
