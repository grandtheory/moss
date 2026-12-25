# Agent 协作架构重构 · 第 0 步设计

> 状态：**草案，待评审**（2026-12-25）。不是 ADR，也不是实现规范。
>
> 可视版本：[step-0-design.html](step-0-design.html)
> 工作清单：[ROADMAP.md](ROADMAP.md)
> 调研依据：[Agent 网络、能力暴露与权限协作调研](../research/agent-network-collaboration.md)

## 1. 目的

把当前「三条执行路径、三套会话视图」收敛为：

- **Agent 网络管理层**：目录、可见性、权限、节点/实例注册、路由、审计；
- **Agent 通信层**：消息、命令、回执、事件；
- **Agent 实例层**：一套 Project Agent 业务代码，多端部署；每个运行实例是独立 Agent；
- **Main Agent**：个人助手 / 调度 Agent；
- **展示层**：绑定主会话的 UI，聚合可见 Agent 的项目/会话视图并渲染。

成功标准：不破坏现有功能与安全边界，让本地节点/服务端/未来外部 Agent 以同一模型接入；v38 的标题、轮次、手机端、iframe 重载问题成为架构的自然结果。

## 2. 核心判断

### 2.1 核心是什么

Moss 的核心是 **Agent 网络的通信层 + 管理 backplane**，不是 UI，也不是某个中心 Project Agent。**这不是总分架构，而是同级 Agent 网络**：Main Agent 与 Project Agent 在同一层，差别是 persona 与授权。

```text
客户端 UI（绑定在主会话上；不是 Agent 层）
        │ 读取/聚合 View，经 Control/Gateway
        ▼
Agent 网络 · 同级 Agent 平面
  ┌────────────────┬────────────────────┬────────────────────┬──────────────┐
  │ Main Agent     │ Project Agent      │ Project Agent      │ External     │
  │ 个人助手/调度   │ (local instance)   │ (server instance)  │ Agent        │
  └────────────────┴────────────────────┴────────────────────┴──────────────┘
        │ 所有同级 Agent 通过同一通信层
        ▼
通信层：message / command / ack / event
        │
        ▼
Agent 网络管理 backplane（横切，不是上级）
  Directory / Visibility & Grants / Node & Instance Registry / Routing / Audit
        │
        ▼
Runtime Plane（Project Agent 实例内部）
  server DSH Host / local node DSH Host / files & JSONL
```

- **Main Agent** 是个人助手/调度 Agent；它被授予 `discover` / `delegate` / `observe` 等权限，所以可以调用 Project Agent；它不是 Project Agent 的上级。
- **Project Agent** 是项目管理实例；如果有相应授权，也可以调用其他 Agent。
- **管理 backplane** 为所有 Agent 与 UI 提供目录、可见性、权限、路由与审计；它不拥有业务命令。
- **客户端 UI** 绑定主会话，聚合展示可见 Agent 的 View/Event；它是客户端，不是 Agent 层。

### 2.2 一套代码，多实例

```text
agentType:      moss.project-agent
packageVersion: 1.0.0
capabilities:   project.* / session.* / todo.*
```

每个运行实例是独立 Agent：

```text
agentId:      agent-local-alice
agentType:    moss.project-agent
owner:        principal:alice
nodeId:       mac-alice
visibility:   private
dataScope:    local projects only
```

- 项目、会话、文件、JSONL 归实例所在节点/机器所有；
- 会话绑定实例，默认不自动跨节点迁移；
- 实例不做节点发现；节点入网、健康、路由由控制面 / `moss node` 负责；
- 同一套代码可部署在本地 Mac、共享服务器、未来外部 Runtime。

## 3. 多 Principal 与可见性

### 3.1 共享节点，不共享 Agent 身份

- 服务器节点可以被多个 Principal 用来创建 runtime；
- 但每个 Principal 的 Project Agent 实例有独立 `agentId` 和 `ownerPrincipalId`；
- 本地实例默认 `private`，只对 owner Principal 的主会话/UI 可见；
- 跨 Principal 共享必须显式 Grant；共享的是实例/能力，不是节点，也不是默认全局身份。

| 实例 | Owner | 位置 | 默认可见性 |
|---|---|---|---|
| `agent-local-alice` | Alice | Alice 的 Mac | `private`：只有 Alice |
| `agent-server-alice` | Alice | 共享服务器 | `owner-scoped`：默认 Alice |
| `agent-server-bob` | Bob | 共享服务器 | `owner-scoped`：默认 Bob |
| 跨 Principal 共享 | Grantor | 任意节点 | `shared`：Grant 指定的 Principal/角色 |

### 3.2 可见性由管理层决定

```text
Principal → Main Session → Agent Grant → Agent ID
```

- 权限动作：`discover / inspect / observe / message / delegate / control`；
- Directory 查询按调用方 Principal 过滤；没有 `discover` 的 Agent 不返回；
- 没有 `invoke` 不能调用；没有 `control` 不能改标题/停止/管理；
- 本地实例不会出现在其他 Principal 的主会话目录里；
- 每次查询/调用重新检查，撤销后立即生效；
- 审计记录：哪个 Principal / Main Session / Agent ID / 做了什么。

## 4. 通信层

四类消息分开：

| 类型 | 用途 | 关键字段 |
|---|---|---|
| Message | 自然语言 / 任务意图 | `from`、`to`、`content`、`sessionId` |
| Command | 结构化管理操作 | `operation`、`args`、`correlationId`、`idempotencyKey` |
| ACK / Result | 接收确认与执行结果 | `accepted`、`duplicate`、`status`、`error` |
| Event | 状态变化与流式输出 | `eventId`、`sequence`、`type`、`payload` |

```json
{
  "type": "command",
  "operation": "session.rename",
  "target": "agent-local-alice",
  "sessionId": "s_123",
  "args": { "title": "修复登录问题" },
  "correlationId": "req-01",
  "idempotencyKey": "rename-s_123-20261225"
}
```

「像 CLI 的 help 一样渐进暴露」作为发现体验成立；协议层返回 JSON Schema、示例、错误码、所需权限。A2A 可作为对外边界协议（Agent Card / Task / Message / streaming），但内部不要求所有管理操作都变成 A2A Task。

## 5. 全局视图与 UI 聚合

- 全局项目/会话视图由**绑定在主会话上的 UI** 聚合，不由中心 Project Agent 负责；
- UI 保存固定绑定列表（关注的 Agent ID）；通过 Control/Gateway fan-out 查询，按 `projectId` / `sessionId` 去重排序；
- 固定绑定不代表权限通过：每次查询仍由管理层过滤；Grant 撤销后 UI 看不到；
- UI 不直接连本地节点/实例端点；统一经 Gateway，避免鉴权与结构耦合；
- 主 Agent 不把所有项目/会话塞进上下文；它只拿摘要或按需查询。

## 6. 兼容与红线

### 必须保持

- Principal / Workspace / Session 归属与可见性；
- 每 Principal UID + POSIX 隔离、路径校验、Tool Guard allow/deny/audit；
- 主会话/项目/Worker 现有主要流程：创建、派发、回传、停止、确认；
- Session / Task / Assignment / SessionEvent / Notification 数据不丢；
- 节点只出站 WSS；文件/密钥留在本地；不 fork DSH；
- 现有 Portal/Control API 过渡期保留；
- 所有发现/调用/委派可审计。

### 允许改变

- 本地会话不再用 iframe 内嵌 DSH 渲染；
- UI 通过控制面聚合并渲染实例的会话视图；
- Project Agent 从「中心逻辑」变成「多实例业务代码」；
- 新增 Instance Directory / Grant / 通信层端口。

### 明确不做

- 把节点发现/注入写进 Project Agent 业务代码；
- 用提示词约定选择实例或节点；
- 本地实例默认可被其他 Principal 发现；
- 共享节点 = 共享 Agent 身份；
- 第 1 版做外部 A2A/MCP/ACP 全协议栈；
- 设计阶段定稿 ADR 或改业务代码。

## 7. 阶段路线

| 阶段 | 内容 | 验收 |
|---|---|---|
| P0 设计 | 本文 + 工作清单 + 评审 | 实例身份、可见性、通信层、聚合边界明确；无代码改动 |
| P1 实例契约与通信层 | 定义 AgentInstance / agentType / capabilities；message/command/ack/event 与幂等；Project Agent 操作目录 | 实例契约与操作目录评审通过 |
| P2 多实例接入 | 服务端与本地节点各注册 Project Agent 实例；实例暴露项目/会话/状态/标题/事件 API | 本地/服务器实例可被发现与调用；复用 Node Registry/出站 WSS |
| P3 Main Agent 与 UI 聚合 | 主会话发现实例、按绑定聚合；UI 经 Control fan-out 渲染 | 无 iframe 插件重载；主会话/手机/桌面一致；旧路径 fallback |
| P4 可见性与跨 Principal 授权 | Directory + Grant；本地 private 默认；显式共享与撤销 | 其他 Principal 默认看不到本地实例；授权/撤销可审计 |
| P5 外部协议适配 | A2A/ACP/MCP 作为边界适配 | 不改核心模型即可对接外部 Agent |

## 8. 第 0 步待拍板

1. 实例身份：每个实例独立 `agentId`，共享 `agentType`/package；不共享 Agent ID？
2. 多 Principal：服务器节点可多 Principal 共享，但 Agent 实例默认单 owner；本地实例 private？
3. 可见性层：`Principal → Main Session → Grant → Agent ID`，由 Agent 网络管理层过滤？
4. 全局视图：由绑定在主会话上的 UI 聚合固定绑定的 Agent，经 Control/Gateway fan-out？
5. 通信层：区分 message / command / ack / event；A2A 作为边界适配？
6. 节点入网：节点发现/注册放在控制面 / node-agent，不放 Project Agent 业务代码？
7. 迁移策略：第 1–3 步保留 iframe fallback；新架构从 main 另起，v38 Draft 保留？

## 9. 第 0 步交付清单

- [x] 调研文档：[agent-network-collaboration.md](../research/agent-network-collaboration.md)
- [x] 工作清单：[ROADMAP.md](ROADMAP.md)
- [x] 第 0 步设计：Markdown + [HTML](step-0-design.html)
- [ ] 现状 / 兼容基线清单
- [ ] ADR 草案
- [ ] 评审记录与结论
