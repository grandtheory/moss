# v9 Moss Web 入口 · 界面

- 状态：界面权威 v2（2026-12-02）；P0–P3 仍是 stock DSH UI，下面标 **P4** 的收敛项尚未实现
- 需求：[prd.md](prd.md)
- 界面权威：上游 DSH Web 前端（`dsh-web-frontend`）。本单元**不新做视觉设计**，只定义 Moss 首期保留/隐藏的面，以及空态、错误态和文案。

## 1. 页面与结构

基准截图：[dsh-web-ui-baseline.png](dsh-web-ui-baseline.png)（官方桌面壳加载的 DSH Web 前端；与浏览器入口同一套 UI）。

### 1.1 左侧栏

| 区域 | 首期 | 说明 |
|---|---|---|
| 产品名/版本（当前“DSH 本地构建 0.2.3-alpha.3”） | 改文案（P4） | 显示 `Moss` + Moss 版本；不显示上游 build hash |
| 新会话 | 保留 | 走 DSH 标准 `session/create`；旧会话保留在 DSH 历史，不强制结束；交互沿用 DSH 默认，不额外加确认 |
| 插件（插件管理器入口） | 隐藏（P4） | **不是不复用 DSH 插件**：聊天/侧栏/消息流等 client plugin 照常复用；隐藏的是“安装/卸载/启用/禁用插件”的管理器。理由不是 Host API 不存在（stock Host 已有），而是产品/安全边界：不能让用户改 Moss profile、关掉 `moss-tool-guard` |
| 自动化任务 | 隐藏（P4） | 理由同上：不让用户在本期创建任意调度；不是 Host 没有调度器 |
| 更多 | 隐藏（P4） | 首期没有可用项 |
| 工作区标题 + 当前 Workspace | 保留只读（P4） | 一个 Principal 一个 Workspace；不提供新增/切换/重命名；P4 只渲染当前 Workspace，旧 `workspace.json` 条目要过滤/清理 |
| 工作区搜索/视图选项 | 隐藏（P4） | 只有一个 Workspace；搜索/视图无意义 |
| 会话列表 | 保留 DSH 历史 | 一个 Workspace 下可以有多个 Session；当前会话标题沿用 DSH 自动标题。历史会话可重新打开 |
| 账号菜单 | 隐藏（P4） | DSH 账号不是 Moss 身份；v9 只有 launch token，无账号/登出 |

### 1.2 主区域

| 区域 | 首期 | 说明 |
|---|---|---|
| 会话标题 + 标准模式 | 保留 | 已有会话不提供模式切换；空会话起始页的 DSH preset chip 在 P4 决定隐藏或保留 |
| 对话框/消息流 | 保留 | 普通消息与工具结果按 DSH 原样显示；turn/工具治理拒绝按 P4 映射固定行 |
| 轨迹/会话面板切换 | 保留 | 轨迹用于展示工具调用；面板无 Moss 额外数据时按 DSH 空态 |
| 输入框 | 保留 | 发送消息 |
| 附件/`@` 文件/`/` 指令 | 隐藏（P4） | 首期不做文件上传和指令面板 |
| 访问模式（当前“工作区内修改”） | 保留可改 | 用户可以选择；实际边界由 Moss Tool Guard + workspace 路径策略决定，越权时返回拒绝原因。per-Principal UID/`DSH_HOME` 是部署目标；v9 用网关 UID 且 UAT 显式 `--file-isolation off` |
| 模型选择（当前“MiMo V2.6 Flash”） | 保留只读 | 平台只配置一个模型（MiMo）；stock DeepSeek provider 在 `moss-web` profile 中禁用，选择器不应出现第二项 |
| 右侧边栏/全屏等布局按钮 | 隐藏（P4） | 首期只保留单栏聊天 |

### 1.3 设置与其他页面

| 页面 | 首期 | 说明 |
|---|---|---|
| 设置（通用/模型/账号/插件等） | 隐藏入口（P4） | 首期不做设置面；模型/身份由启动配置决定 |
| 插件市场/远程访问/更新/支付 | 隐藏入口（P4） | 不属于 Moss 首期链路 |
| 登录/注册/找回 | 不提供 | 只有 token 链接进入；无账号体系 |

## 2. 各状态

| 状态 | 画面 | 文案/处理 |
|---|---|---|
| 加载 | DSH 启动 loading | 沿用 DSH；不新增 Moss loading |
| 无 token / token 错误 | 最小 401 页面，不加载应用（P4） | `访问链接无效或已过期，请向管理员获取新的 Moss Web 链接。` |
| Principal 启动前已停用 | `moss web` 启动失败（不启动 Host） | 入口层无法打开 UI；若后续有独立入口层，显示 403 页面 `该身份已停用，请联系管理员。`（P4） |
| Principal 运行中停用 | 下一轮 turn 授权拒绝 | `agent/pre-step` 返回 reject；P4 映射为对话内稳定错误；工具也拒绝 |
| 空会话（新建后） | DSH 起始页 | 沿用 DSH `探索未至之境` 起始页；输入框可用 |
| 发送中/流式 | DSH 输入状态/流式消息 | 沿用 DSH；发送按钮按 DSH 规则禁用 |
| 一轮失败 | 对话内错误行 | 显示稳定错误文案；不显示堆栈/内部类名（P4） |
| 工具被拒绝 | 对话内工具失败行 | 目标：`工具未授权（E_TOOL_NOT_GRANTED）` 或服务端稳定 reason；当前由模型转述，P4 做固定行 |
| 旧会话恢复 | DSH 历史会话可继续 | 新会话不结束旧会话；Host 重启后 DSH resume 的会话会被 ledger 幂等复活 |
| 窄屏（手机宽度） | DSH 响应式：侧栏收起、单栏聊天 | 不新增断点；不保证附件/设置等隐藏面 |
| 无网络/WebSocket 断开 | DSH 连接提示 | 沿用 DSH 的重连/错误提示；不显示 token |

## 3. 交互流程

### 3.1 打开入口

```text
管理员给出 http://127.0.0.1:<port>/?token=<secret>
  → 浏览器 GET /
  → DSH authentication-token 校验 token，303 到干净 URL，并设置 HttpOnly/SameSite=Strict Cookie
  → 加载 DSH Web UI
  → DSH 恢复/创建会话；插件把 root session 采纳进 Moss ledger
```

失败：token 缺失/错误 → 401 页面；服务未启动 → 浏览器连接失败（不归界面处理）。

### 3.2 发送消息

```text
输入文本 → 发送
  → DSH 提交 turn
  → Moss agent/pre-step 授权（root session）
  → 助手回复逐条/流式出现
  → 工具调用显示在消息流/轨迹
  → turn 结束，Moss 更新 web_turns
```

失败：turn 授权拒绝 → 本轮不执行；P4 映射对话内错误。连接断开 → DSH 连接提示，恢复后继续当前会话。

### 3.3 新建会话

```text
点击“新会话”
  → 沿用 DSH 默认交互，不额外加确认/禁用规则
  → DSH session/create 创建新 Session
  → 旧会话保留在 DSH 历史（不强制结束）
  → 新 Session 被 Moss ledger 采纳
  → 清空对话区，显示起始页
```

旧会话仍可从 DSH 历史打开并继续（DSH 标准行为）。

### 3.4 工具调用

```text
助手请求工具 → Tool Guard 授权
  → allow：工具执行，结果进入消息流/轨迹
  → deny：工具失败行显示稳定 reason，消息流继续
```

不提供审批 UI；需要审批的动作在首期按 deny 处理。子 agent 的工具调用归到 root session 审批。

## 4. 文案

| 位置 | 文案 |
|---|---|
| 产品名 | `Moss`（版本号可只显示 Moss 版本，P4） |
| 新会话 | `新会话`（沿用 DSH） |
| 工作区 | 当前 Workspace 名称（P4；DSH stock 显示路径 basename） |
| 模型 | 平台配置的模型名（只读；当前 MiMo） |
| 无效 token | `访问链接无效或已过期，请向管理员获取新的 Moss Web 链接。` |
| 身份停用 | `该身份已停用，请联系管理员。` |
| 工具拒绝 | `工具未授权（E_TOOL_NOT_GRANTED）` 或服务端稳定 reason（P4 固定行） |
| 未开放面 | 不显示，不用“敬请期待”占位 |

## 5. 已确认与待确认

已确认：

- 品牌显示 `Moss` + Moss 版本（P4）。
- DSH client plugin（聊天/消息流/侧栏等）照常复用；插件管理器、自动化、账号、设置入口首期隐藏，原因是产品/安全边界，不是 Host API 不存在。
- 模型选择保留只读，平台只配置一个模型（MiMo）；stock DeepSeek provider 禁用。
- 访问模式保留可改，实际边界由 Moss Tool Guard + workspace 路径策略决定；per-Principal UID/`DSH_HOME` 是部署目标，v9 本身不提供。
- 新会话走 DSH 标准 create，旧会话保留；不再“新建即结束旧会话”。
- 一个 Principal 一个 Workspace；用户文件夹在 Workspace 下，不产生新的 Workspace。
- 401/403 使用 Moss 最小页面；两者都依赖入口层/文案实现，P4 交付。

待确认（P4）：

- 是否新增只做错误映射的 Moss client plugin（turn 拒绝 / 工具拒绝的固定文案）。
- 工作区标题最终显示 `Moss`、Principal 名还是 `默认工作区`。
