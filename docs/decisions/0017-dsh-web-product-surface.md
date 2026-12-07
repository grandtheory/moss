# 0017 · DSH Web 作为产品界面

- 状态：已接受（2026-12-06）
- 相关：[v14 界面](../versions/v14-personal-workbench/interface.md)、[个人工作台运行模型](0016-personal-workbench-runtime.md)、[DSH Web Host](0008-dsh-web-host.md)、[Moss Portal BFF](0009-moss-portal-bff.md)、[安全边界](0001-security-boundary.md)

## 背景

v14 最初想做一套 Moss 自己的三栏工作台，把 DSH 的聊天、会话列表、子智能体分栏全部重画。原型被所有者否决：DSH Web 本身已经是完整工作台，重画一套既复杂又让用户重新学习。

DSH Web 的客户端是插件化的：侧边栏、主面板、会话面板、聊天、子智能体、审批卡都是 slot。扩展点足够接管左栏「工作区」并渲染任务树，不需要改 DSH 内核。

## 决定

### 1. DSH Web 是唯一产品界面

- 用户打开的是 DSH Web：左侧栏、聊天、会话列表、右侧会话面板、子智能体、输入框、主题全部保留。
- Moss 不再维护独立三栏壳，不再复制 DSK 聊天/会话状态机。
- 旧 `moss-session-controller.ts` / `moss-workspace-controller.ts` 不进入 v14 profile；stock DSH session/workspace controller 保留。

### 2. Moss 接管左栏「工作区」并加「待处理」

新增一个 DSH client plugin（包名暂定 `@moss/workbench-client`）：

| 位置 | 内容 |
|---|---|
| `sidebar.brand.mark` / `sidebar.brand.name` | 顶部品牌行只做品牌：M 标 + Moss；不挂状态、不放操作 |
| `sidebar.session.action` | 原生「新会话」行改为主会话按钮：`主会话`，右侧只留运行/新结果灯 |
| `sidebar.workspaces` | 接管渲染：任务树（任务组下只挂会话） |
| `sidebar.panellist` | `待处理` 入口，打开决策收件箱主面板 |
| `sidebar.panellist.trailing` | `待处理` 的未处理计数 |
| 同 id 的 root `main` keyed slot | 待处理页面；任务详情主面板 |

- 任务树用 DSH `ui-primitives`，视觉跟随 DSH 主题；不重画聊天。
- 点会话行 → `ctx.uiWorkspace.openSession(sessionId)`；不自己维护聊天。
- 点任务标题 → 打开任务详情主面板（目标/验收/会话/结果）。
- 「任务」分组标题右边的 `+`（以及顶部「新任务」）→ 新建任务。
- 任务标题行 hover 显示：`+` 新建会话、文件夹、`…` 更多。
- 点 `+` → 在任务下创建会话并挂到任务；不打开 MainSession，也不产生无归属会话。
- 点文件夹 → 打开 `workspace/tasks/<task-id>/`。
- 顶部品牌行只做品牌；主会话入口是它下面的「主会话」按钮（原生「新会话」同款）。`session.new` 快捷键改为打开主会话，不产生无归属会话。
- 不改聊天流、不改输入框、不改子智能体分栏；Session 结束/审批/继续都用 DSH 原生交互。
- 默认只展开当前任务，点任务行展开/收起，不加折叠箭头；任务组下只放会话。
- 状态更新时展开父任务，可同时展开多个；不切换主区焦点。
- 主会话的状态灯显示在「主会话」按钮右上角：蓝=运行中、绿=有新结果；审批不进按钮，统一看「待处理」。任务下的会话行右侧用 6px 状态点：蓝=进行中、绿=完成未读、橙=待审批；其他会话不加点，任务行不挂状态；用户正聚焦该会话/主会话时不显示。
- 橙色待处理置顶（父任务置顶，会话在任务内置顶）；蓝/绿原位，不重排；需要优先处理时看「待处理」页。

### 3. 产品数据走 DSH Remote，不让浏览器直连 Control

```text
浏览器（DSH UI + Moss client plugin）
  → DSH connection / Remote `mossWorkbench`
  → moss-runtime-plugin（Host half）
  → Moss Web Control（127.0.0.1 + 进程 token）
  → Java TaskService / AttentionService / SessionService
```

- `mossWorkbench` 是 Host 侧 Remote 命名空间：`getWorkbench`、`getTask`、`createTask`、`updateTask`、`resolveAttention`、`getResultPack`。
- 浏览器不接触 `MOSS_WEB_CONTROL_TOKEN`，也不假设能访问 127.0.0.1。
- Control 仍是单 Principal、回环、service token；不因为 UI 扩展而暴露到公网。
- Portal 继续负责 OIDC 与 `/app/**` 反向代理；v14 不新增浏览器可直连的 Control 路由。

### 4. 创建子会话的同意用 DSH 原生审批

- `task_spawn` 工具在创建 child 前调用 `ctx.approval.request({ agent, tool: 'task_spawn', callId, reason })`。
- DSH 原生审批卡显示 label + brief；用户「允许」才 `startActivation`，「拒绝」不创建。
- 审批记录在 DSH 会话日志；Moss `session_events` 记 `spawn.proposed/approved/rejected`。
- 不是 Moss 自绘提案卡，也不是飞书审批；v14 只在 Web 内。

### 5. 事件落 PG，UI 只读产品投影

- `session_events` append-only，记录 session 生命周期、turn 结束、spawn、attention、task 状态、result。
- Host 插件只上报白名单事件，不把每条 token/消息都复制到 PG。
- MainSession 不活跃时事件仍落库；用户回来时 UI 查 Task/Attention/ResultPack 对账。
- DSH JSONL 仍是执行正文；PG 不复制聊天全文。

### 6. 客户端插件加载与构建

- client plugin 作为 profile 的本地依赖安装到 `$DSH_HOME/profiles/moss-web/node_modules`，在 `cordis.patch.yml` 里以 `dsh.client` 行挂载。
- 浏览器 half 用 esbuild 打成单文件 `client.js`，React/DSH client 模块走 `require(...)` external，不重复打包。
- Host half 可以只做 Remote 适配；如果不需要 Host half，client plugin 仍按 DSH 的 `dsh.client` 约定提供入口。
- `install-profile.mjs` 增加 client plugin 的安装与原子替换；构建产物作为交付物，不在运行时编译。

### 7. 失败与降级

- client plugin 没加载：DSH 原界面仍可用；用户可以通过原生审批/子智能体分栏完成创建与继续，但看不到任务树/待处理。
- Remote 不可用：任务树/待处理显示错误态和重试；不阻塞 DSH 聊天。
- Control 不可用：`task_spawn` 失败关闭，不创建 child；已有 child 的工具调用由 Tool Guard 失败关闭。

## 理由

- **不重画就是最大的简化。** DSH 已经解决了聊天、会话、子智能体、审批、主题、响应式；Moss 的产品差异只在 Task/Attention。
- **slot 是官方扩展面。** 接管 `sidebar.workspaces` 渲染任务树、用 `sidebar.panellist` 加「待处理」，比 fork DSH 客户端稳定。
- **Remote 保持边界。** 浏览器不应持有 Control token；Remote 复用 DSH 已认证的连接。
- **原生审批比自绘卡更可靠。** DSH 已经处理键盘、焦点、授权范围、拒绝/允许和审计；Moss 只负责在创建前发起请求。
- **事件落库保证休眠对账。** 用户不在主会话时，Task/Attention 仍然可查。

## 后果

- 新增 DSH client plugin 构建/安装链路；`web/src/install-profile.mjs`、`web/src/cordis.patch.yml`、profile package 需要改。
- 新增 `mossWorkbench` Remote 命名空间；Host plugin 需要注入 `sessions`/`approval`/`tools`/`subagents` 并注册工具。
- v14 的验收面是 DSH 原界面 + 任务树 / 待处理 + 原生审批；不再有独立薄壳。
- 接管 `sidebar.workspaces` 比加两个 panellist 入口工作量大：要自己处理任务组、会话行、标题行 hover 操作、窄屏抽屉和空态；v14 只做最小树，不复制 DSH 工作区管理（搜索、拖拽、fork、归档菜单）。
- 如果 DSH client plugin 构建成本超预期，降级为「先只渲染任务树，不做详情」，需要所有者重新确认，不能静默改成三栏壳。
- 未决：client plugin 的包名/发布方式、Remote 类型生成方式、esbuild 依赖是否进 CI、任务组是否需要搜索/拖拽。

## 补记（2026-12-07）

审计后对 v14 的实现口径做了纠偏，详见 [ADR 0018](0018-v14-audit-corrections.md)。本文正文保留历史决定，不重写；以下为更正：

- UI 文案统一为「项目」；本文正文中的「任务树」「任务组」「新建任务」为历史用词，以项目为准。
- 项目行 `+` 打开 MainSession（标题「让主会话新建会话」），不直接建会话；Remote `linkTaskSession` 与 `/moss/web/task/session` 已移除。
- 文件夹图标打开项目详情，不直接打开 `workspace/tasks/<task-id>/`；`…` 只有归档 / 取消归档，没有重命名 / 复制目录；没有顶部整行「新建项目」按钮。
- 搜索、分组（按项目 / 单列表）、排序（创建顺序 / 最近更新 / 名称）已实现，默认创建顺序；拖拽仍不做。
- 6px 状态点带 `title` / `aria-label`；加载失败用「无法加载…你的登录仍然有效。」+「重试」；项目详情有归档、会话行「打开」、结果卡片显示产物。
- 客户端包实际入口为 `index.mjs`，浏览器 half 为 `client.js`；安装到 `$DSH_HOME/profiles/<profile>/plugins/moss-workbench-client`，不用 esbuild，也不需要 profile 安装 npm 依赖。
- 「待处理」panellist id 为 `moss-attention`；主会话在 `sidebar.session.action`，项目树在 `sidebar.workspaces`。
- 不引入 `MOSS_WORKBENCH` feature flag；v14 工作台随 profile 插件启用。
- 事件生产者、Task 状态与 Worker 结果派生口径见 [ADR 0016](0016-personal-workbench-runtime.md) 补记与 [ADR 0018](0018-v14-audit-corrections.md) §4–§6。

## 补记（v15，2026-12-07）

v15 起，项目行 `+` 直接创建 Worker，重新引入 Remote `linkTaskSession` 与 `/moss/web/task/session`；本补记取代上一节（v14 补记）中「`+` 只打开 MainSession / 已移除」一条，以及 [ADR 0018](0018-v14-audit-corrections.md) §2。详见 [ADR 0020](0020-human-created-project-worker.md)。
