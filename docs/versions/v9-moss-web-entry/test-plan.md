# v9 Moss Web 入口最小切片 · 测试方案

- 状态：测试方案（2026-12-02 已确认；P1/P2 结果已填，P3/P4 待补）
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)
- 技术设计：[technical-design.md](technical-design.md)
- 前置证据：[S0 适配 spike](evidence/s0.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 `moss web` 启动、浏览器加载 UI、只绑回环 | T1、T6 |
| A2 无效/缺失 token 拒绝；有效 token → 配置的 Principal；token 不进日志 | T2、T8 |
| A3 Principal → Workspace → Agent → Session；刷新同会话 | T3、T6 |
| A4 新建会话结束旧会话并创建新会话 | T3、T6 |
| A5 一轮完成，助手回复出现在 UI | T4、T6 |
| A6 工具调用经 Tool Guard 并可审计 | T7 |
| A7 不支持的界面入口隐藏/禁用 | T9 |
| A8 回归与文档 | T10 |

## 用例

### T1 · `moss web` 配置与绑定

- 前置：`MossConfig` 解析；无 Web 参数、显式参数、环境变量三种来源；`--web-port 0`；一个非回环 `--web-host`。
- 步骤：
  1. 解析默认配置，检查 `webHost=127.0.0.1`、`webPort=0`、`webToken` 为空时生成且长度符合 32 字节 base64url；
  2. `--web-host 0.0.0.0` / 局域网地址启动；
  3. `--web-token` 显式值覆盖环境变量；
  4. `MOSS_WEB_TOKEN` 读取，空字符串视为未设置。
- 期望：1 默认只绑回环、token 只打印一次；2 启动立即报错且不监听；3 显式值优先；4 空串生成新 token。
- 证据：`MossConfigTest`、`MossWebTest`（启动日志断言不含明文 token）。

### T2 · Moss Web Control 身份与错误

- 前置：`MossWebControl` 绑定 `127.0.0.1:0`；测试 Principal `t_default/p_web`；有效/无效 service token；有效/无效 web token；停用 Principal（store 可切换）。
- 步骤：
  1. 无 `Authorization`、错 service token 调 `/moss/web/health`；
  2. `/moss/web/enter` 传有效 web token、错 token、缺失 token；
  3. 停用 Principal 后 `enter`；
  4. `GET /moss/web/session`、`POST /session/new`、`POST /prompt`；
  5. 一轮进行中重复 `prompt`。
- 期望：1 401；2 200 且返回 `tenantId/principalId/sessionId(prefix s_)/displayName`、401、401；3 403；4 分别返回当前会话、新 `s_...`、`{status:"FINISHED",finalText}`；5 409。
- 证据：`MossWebControlTest`、`MossWebControlHttpTest`（JDK `HttpClient`）。

### T3 · 会话编排：当前 / 新建 / Turn

- 前置：内存 stores；一个 Principal；假 `TurnGateway` 或脚本化 runtime（返回固定 `TurnResult`）；Control 已 `enter`。
- 步骤：
  1. 首次 `enter`，检查 `SessionStore` 有未结束会话；
  2. 再次 `enter`，检查复用同一 `s_...`；
  3. `session/new`，检查旧会话 ENDED、新 id 不同、`SessionStore` 当前会话为新 id；
  4. `prompt` 一轮，检查 `TurnGateway.submit` 只调用一次、`turnId` 形如 `t_...`、返回 `FINISHED`；
  5. 对已结束会话发 `prompt`。
- 期望：1/2 成立；3 旧不可续跑、新 id 不同；4 一次提交、最终文本一致；5 409 `E_SESSION_ENDED`（或稳定等价码）。
- 证据：`MossWebSessionFlowTest`、`MossWebControlTurnTest`。

### T4 · `moss-session-controller` 契约（Node）

- 前置：Node 24；`moss-session-controller` 插件；假 Moss Control HTTP 服务（`node:http`）；假 `ctx` 记录 Remote 调用。
- 步骤：
  1. `list` → 一条 summary，`sessionId` 与 Control 一致；
  2. `create` → 调 `/session/new`，返回新 id；`workspaceId` 被透传或忽略但请求合法；
  3. `prompt` → 调 `/prompt`，返回 `{accepted:true}`；文本来自 `PromptContentPart[]` 的 text 段；
  4. `follow` 首帧：`{type:'snapshot', records:[{type:'event',...}], assistantStream:{revision:0}, hasMore:false, projections.values.modelSelection}`；
  5. `control` 首帧 `{type:'baseline', value:{projections:{}}}` 且未结束；
  6. `modelCatalog` 返回仅一个平台模型；`selectModel` 返回 `{selected}`；
  7. Control 不可达 / 500：`prompt`/`list` 返回稳定错误，不打印 token；
  8. `cancel` → 调 `/cancel`；`updateQueue`、`page`、`projections`、`state` 返回合法空值。
- 期望：以上全部成立；日志无 web token / service token。
- 证据：`web/test/moss-session-controller.test.mjs`（`node --test`）。

### T5 · `moss-workspace-controller` 投影（Node）

- 前置：同 T4；假 `sessionController` 暴露 `currentSessionId`。
- 步骤：
  1. `follow` 首帧 baseline：一个 workspace，`sessionIds=[currentSessionId]`；
  2. 切换 `currentSessionId`，下一个 frame 为 `upsert` 且 `sessionIds` 更新；
  3. 其余 workspace 命令返回稳定 `unsupported` 或空值。
- 期望：UI 的 workspace 成员关系始终跟当前 Moss 会话一致。
- 证据：`web/test/moss-workspace-controller.test.mjs`。

### T6 · 浏览器端到端（真实 Moss + 真实模型）

- 前置：JDK 25 + Maven；Node 24 + DSH 安装；`XIAOMI_API_KEY`；`moss web --account-provider web --account owner --tool-guard=off`；Chrome。
- 步骤：
  1. 启动 `moss web`，从日志取 URL（token 不得出现在任何 `evidence/*.txt` 明文里）；
  2. 浏览器打开 URL，确认 303 到干净 URL + Cookie，UI 加载；
  3. 发送“读一下 workspace 里的 README 第一行”之类固定文本，等待回复；
  4. 新建会话，确认 id 变化、起始页出现；
  5. 刷新页面，确认仍为同一会话且有历史；
  6. 用无 token / 错 token 打开，确认 401 页面。
- 期望：回复来自真实模型；会话 id 均为 `s_...`；刷新不回退；401 页面文案符合界面文档。
- 证据：`evidence/e2e-boot.png`、`evidence/e2e-chat.png`、`evidence/e2e-new-session.png`、`evidence/e2e-reload.png`、`evidence/e2e-401.png`、`evidence/e2e-log.txt`（脱敏）。

### T7 · Tool Guard 与审计

- 前置：T6 的 `moss web`，另开 `--tool-guard=on`；平台 grant 允许一个只读工具、拒绝一个未授权工具；内存或 PG 审计 store（无 Docker 时用内存 store）。
- 步骤：
  1. guard on，让模型调用允许的工具（如读 workspace 文件）；
  2. 让模型调用未授权工具（或构造等价请求）；
  3. 查询审计：`tool_authorizations` 的 allow/deny 行、`tool_dispatches` 行；
  4. guard off 对照：不产生 guard 审计行。
- 期望：允许工具真实执行；拒绝工具不执行并返回稳定 reason；审计 `sessionId=s_...`、`turnId=t_...`；guard off 无 guard 行。
- 证据：`evidence/toolguard-allow.log`、`evidence/toolguard-deny.log`、审计查询输出（脱敏）；复用 v7 `DshToolGuardContractTest` 与 `ToolGuardServiceTest`。

### T8 · 认证、错误映射与日志脱敏

- 前置：`moss web` 的 401/403/409/503 路径；日志采集。
- 步骤：
  1. 无 token / 错 token / 过期 cookie；
  2. 停用 Principal；
  3. Control 停止后刷新页面；
  4. 一轮失败（脚本化 runtime 抛错）；
  5. grep 全部日志与证据。
- 期望：401/403/503 页面符合界面文档；503 不泄露内部堆栈；日志与证据中无 web token、Cookie、service token、消息正文、工具参数原文。
- 证据：`evidence/e2e-401.png`、`evidence/e2e-403.png`、`grep` 命令输出为空。

### T9 · 界面收敛（P4 手工清单）

- 前置：T6 的页面；界面文档第 1 节清单。
- 步骤：逐项检查插件管理器、自动化任务、更多、工作区搜索/视图选项、账号菜单、设置入口、附件/`@`/`/`、右侧边栏布局按钮。
- 期望：不可见或 disabled；点击不产生未处理错误；保留项（新会话、工作区只读、当前会话、模型、访问模式）可正常操作。
- 证据：`evidence/ui-convergence.md` 逐项勾选 + 截图。

### T10 · 回归与文档

- 前置：全部实现完成；v9 分支。
- 步骤：
  1. `python3 scripts/check_docs.py`；
  2. `mvn -B -f core/pom.xml verify`；
  3. `git status` 检查无 `target/`、`node_modules/`、日志、token；
  4. `git diff origin/main -- core/domain core/application/port` 为空；
  5. `node --test web/test/*.test.mjs`（或 package script）。
- 期望：全绿；无生成物入库；共享面零改动；Node 契约用例通过。
- 证据：命令输出（`evidence/regression.txt`）。

## 环境与数据

- **本机**：macOS（darwin 25.6.0），JDK 25，Maven 3.9+，Node 24.22.3，pnpm 11.28.5，Chrome；Docker 不可用，PG 用例记为未执行，以 CI 为准。
- **DSH**：`/Users/lijinzhao/Developer/dsh-desktop-upstream`（`0.2.3-alpha.3`，S0 基线 `841f76d3`）；`moss-web` profile 由 `moss web` 生成/复用。
- **模型**：Xiaomi `mimo-v2.6-flash`，key 只从私有环境/`~/.dsh` 读取，不入库。
- **数据**：首期内存 stores；需要审计持久化时用现有 PG 表，不新增迁移；测试 Principal `t_default/p_web`。
- **清理**：JUnit `@TempDir`；Node 测试用 `node:http` 假服务；浏览器进程测试后结束；不保留带 token 的日志。

## 未覆盖与已知限制

- 跨 Principal、OIDC、公网/TLS、完整历史分页、流式 token：不在本单元（见 PRD「不做」）。
- 真 DSH 子进程的一轮需要模型 key；CI 用脚本化假进程，真实模型用例本机执行。
- PG 审计用例在无 Docker 的本机跳过；CI 有 Docker 时补齐。
- S0 已证明客户端 bundle 可原样复用；T6 仍以同一份 bundle 为准，不引入客户端源码改动。

## 结果

2026-12-02，P1/P2 垂直切片（本机 macOS、JDK 25、Node 24、真实 MiMo）执行：

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 配置与绑定 | 通过：默认回环、端口 0、非回环拒绝、账号必填 | `MossWebConfigTest`（6 个用例） |
| T2 Control 身份与错误 | 通过：401、enter 返回 `s_...`、session/new、prompt、409 忙、cancel、health、空 prompt、404 | `MossWebControlTest`（6 个用例，假 DSH） |
| T3 当前/新建/Turn | 通过：复用同一会话；new 后旧会话 ENDED、新 id 不同；prompt 走 `TurnGateway` | `MossWebControlTest` |
| T4 session controller 契约 | 由浏览器 e2e 覆盖（无独立 Node 单测）：list/create/prompt/follow/control/modelCatalog 均被真实客户端调用 | [evidence/p1-p2.md](evidence/p1-p2.md) |
| T5 workspace 投影 | 由浏览器 e2e 覆盖：输入框随 workspace 成员关系解锁，create 后 upsert | 同上 |
| T6 浏览器 e2e | 通过：启动、真实模型一轮、新建会话、刷新恢复；401 为 DSH 自带页面 | [evidence/e2e-chat.png](evidence/e2e-chat.png) 等 |
| T7 Tool Guard | 未执行：v9 内存 permission store 为空，guard on 全 deny；allow/deny 执行面沿用 v7 测试 | 待 P3 |
| T8 错误映射/脱敏 | 部分：回合失败显示稳定文案；401 页面为 DSH 自带；token 已从证据日志脱敏 | [evidence/p1-p2.md](evidence/p1-p2.md) §4 |
| T9 界面收敛 | 未执行（P4） | — |
| T10 回归 | `check_docs` 与 Java 测试通过；全量 `mvn verify` 待第 6 关前执行 | — |

已知环境限制：

- DSH SDK 首次 `npx` 初始化约 2 分 35 秒，默认 60s 超时不够；本机用 `--dsh-init-timeout 240s`。第二次会话一轮 9 秒。
- PG 审计用例仍因无 Docker 未执行。
- Node 契约单测依赖 DSH 模块解析器，暂由浏览器 e2e 覆盖。
