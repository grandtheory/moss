# v9 Moss Web 入口最小切片 · 测试方案（v2：标准 DSH Host + Moss 插件）

- 状态：v2.6（2026-12-05）；本 PR 按 P0–P3 最小切片收口：T0–T4（guard on）已通过（含自动化 UAT、PG 审计核对与循环审计修复复跑）；T4b（guard off 对照）与 T5–T8（多客户端、错误映射、UI 收敛、回归清单）未执行，随 P4 单元交付
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)
- 技术设计：[technical-design.md](technical-design.md)
- 架构图：[architecture-v2.html](architecture-v2.html)
- 前置：2026-12-02 只读验证（见 technical-design §14）

> v1 测试方案（替换 Host controller）随 v1 方案一起废弃；v1 证据仍保留在 git 历史
> 与 [evidence/s0.md](evidence/s0.md)。本方案覆盖统一架构下的 Web 首期链路。

## 范围

**本单元做：**

- Web UI ↔ 标准 DSH Host（`dsh-base` + `dsh-web-app`，不替换 controller）；
- `moss-runtime-plugin`：Session 登记、`agent/pre-step` Turn 授权、终态/审计；
- `moss-tool-guard`：工具 allow/deny + 审计（多 session 适配）；
- 一个 Principal 一个 Host；多浏览器客户端共享当前会话。

**本单元不做：**

- 飞书/CLI 适配器接入同一个 Host（下一单元）；
- 多 Principal、登录/OIDC、公网/TLS；
- App/Mobile 原生客户端；
- DSH 标准会话/Agent/工具逻辑的修改。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 `moss web` 启动、浏览器加载标准 UI、只绑回环 | T1、T0 |
| A2 入口 token 拒绝无效访问；身份在启动时固定 | T1、T6 |
| A3 Principal → Workspace → Agent；Session 登记到 Moss | T2 |
| A4 新会话/刷新/历史按 DSH 标准行为 | T2、T5 |
| A5 一轮完成，工具/思考/步骤由标准 UI 投影 | T0（UI 投影）、T2/T3/T4、自动化 UAT（Moss 路径） |
| A6 工具经 Tool Guard 并可审计 | T4（guard on）、T4b（guard off 对照） |
| A7 界面收敛（隐藏不需要的入口） | T7 |
| A8 回归与文档 | T8 |

## 环境与数据

- **本机**：macOS（darwin 25.6.0），JDK 25，Maven 3.9+，Node 24.22.3，pnpm 11.28.5，Chrome；Docker/Testcontainers 不可用，依赖容器的 PG 用例记 skipped；本地原生 PG16（`127.0.0.1:55432/moss`）执行 Web 审计用例。
- **DSH**：版本 `0.2.3-alpha.3-841f76d` / 提交 `841f76d3`；Host profile 使用 `dsh-base` + `dsh-web-app`。
- **模型**：Xiaomi `mimo-v2.6-flash`，key 只从私有环境读取，不入库、不打印。
- **数据**：首期内存 stores；Web 审计使用 PG，新增 V4 `web_turns`、V5 `sessions.source`，其余复用现有表。
- **清理**：JUnit `@TempDir`；Node 插件测试用 `node:http` 假 Control；浏览器进程测试后结束；不保留带 token 的日志。

## 用例

### T0 · 基线：stock DSH Host（P0）

- 前置：DSH clone；profile `moss-web-baseline` = `dsh-base` + `dsh-web-app` + MiMo provider；Principal workspace；**不装任何 Moss 插件**。
- 步骤：
  1. 启动 `pnpm dsh --profile moss-web-baseline --no-open --host 127.0.0.1 --port 0`；
  2. 浏览器打开 URL，发送一条会触发工具的消息；
  3. 观察思考、工具调用、工具结果、最终回复；
  4. 新建会话、刷新页面。
- 期望：标准 DSH 的 UI/Agent/工具/历史全部正常；session id 为 `session-...`；没有 Moss 干预。
- 证据：`evidence/t0-baseline.png`、`evidence/t0-baseline.txt`。

### T1 · `moss web` 启动与身份固定

- 前置：Java core、profile 安装器、Control；一个 Principal。
- 步骤：
  1. `moss web --account-provider cli --account owner ... --file-isolation off` 启动，检查打印的 URL；
  2. 无 token / 错 token 打开；
  3. 检查 Host 绑定地址、Principal/Workspace/Agent 解析结果；
  4. 检查 Host 进程 UID（v9 预期与网关同 UID，仅记录，不作为通过条件）。
- 期望：只绑回环；URL 打印一次；无 token/错 token 401；Control 固定 `PrincipalContext`，不接受自报 Principal。Host 以 Principal UID 启动是部署单元目标，本机用 `off`，不宣称隔离。
- 证据：`MossWebConfigTest`、`MossWebControlTest`、`evidence/t1-start.txt`。

### T2 · Session ledger 采纳

- 前置：T1；`moss-runtime-plugin` 已装。
- 步骤：
  1. 浏览器打开 UI，标准 `session/create` 创建会话；
  2. 查 Moss Session ledger；
  3. 刷新页面；
  4. 新建会话，检查旧会话状态；
  5. 关闭/结束会话，检查 `session/disposed`。
- 期望：ledger 的 id 与 DSH `session-...` 一致；scope 为固定的 Tenant/Principal/Workspace/Agent；active/ended 正确；刷新仍是同一会话；旧会话按 DSH 历史保留。
- 证据：Control 日志/查询输出、`evidence/t2-ledger.png`。

### T3 · Turn 授权

- 前置：T2；Control `/moss/web/turn/authorize`。
- 步骤：
  1. 发送消息，检查 root session/turn 的授权请求；
  2. 重复同一 `(session, turn)` 请求；
  3. 停用 Principal / 结束会话后再发；
  4. 检查审计。
- 期望：allow 返回 `t_...`；幂等；拒绝时 `agent/pre-step` 返回 `{kind:'reject'}`，模型不执行；审计有记录；UI 有稳定错误。
- 证据：`web/test/moss-runtime-plugin.test.mjs`（Node 假 Control）、`MossWebControlTest`、`evidence/t3-deny.png`。

### T4 · Tool Guard（多 session）

- 前置：T2；guard on；权限 store 允许一个只读工具、拒绝一个未授权工具。
- 步骤：
  1. 让模型调用允许的工具；
  2. 让模型调用未授权工具；
  3. 触发一次子 agent 工具调用（如可用）；
  4. guard off 对照。
- 期望：允许工具执行；拒绝工具不执行并返回稳定 reason；审计 `sessionId` 为 root session、`turnId` 为 `t_...`；子调用 call id 不撞；guard off 无 guard 行。
- 证据：`evidence/t4-tool-guard.png`、`evidence/t4-tool-guard.txt`（含审计查询输出）。

### T4b · Guard off 对照

- 前置：T2；guard off（`--web-tool-guard=off` 或等价）；记录 PG 起始计数。
- 步骤：
  1. 让模型调用一个 guard on 时会被拒绝的工具（如 `bash`）；
  2. 查询 `tool_authorizations` / `tool_dispatches` / `web_turns`。
- 期望：工具按 DSH 正常执行；`tool_authorizations` / `tool_dispatches` 不新增行；`web_turns` 仍记录该轮。
- 证据：`evidence/t4b-guard-off.txt`（含查询输出）。

### T5 · 多客户端与刷新

- 前置：T2；两个浏览器上下文（同一 launch token）。
- 步骤：
  1. 两端同时打开同一 Host；
  2. 一端发送，观察两端是否看到同一轮；
  3. 两端并发发送（queue/steer）；
  4. 刷新/重连。
- 期望：同一 session id；事件一致；并发按 DSH inbox 语义处理；重连恢复；不出现重复消息。
- 证据：`evidence/t5-two-clients.png`、日志。

### T6 · 错误映射与脱敏

- 前置：T1/T3/T4 的错误路径。
- 步骤：
  1. 无/错 token；
  2. Principal 启动前停用，重新执行 `moss web`；
  3. Principal 运行中停用，再发一条消息；
  4. Control 停止后发消息；
  5. Host 退出后刷新；
  6. Turn 拒绝、工具拒绝；
  7. grep 日志与证据。
- 期望：启动前停用 → `moss web` 解析身份失败、Host 不启动（命令失败；入口层 403 是 P4 可选包装）；运行中停用 → 下一次 turn 被拒绝、对话内显示稳定错误；无效 token 401；Control 停止 → 对话内错误/连接提示且不泄露堆栈；不出现未定义的 503；持久化日志与证据无 token、Cookie、消息正文、工具参数原文。一次性 stdout 启动 URL 允许带 launch token（否则无法进入），但不得重定向进持久化日志。
- 证据：截图、`grep` 输出为空。

### T7 · UI 收敛

- 前置：T5 页面；界面文档第 1 节清单。
- 步骤：按 [interface.md](interface.md) §1 逐行检查：产品名、新会话、插件管理器、自动化任务、更多、工作区标题/新增/切换/重命名/搜索/视图、账号菜单、设置入口、附件/`@`/`/`、右侧布局按钮；另查模型选择器只有 MiMo、工具拒绝文案固定；打开会话列表确认旧会话可重开。
- 期望：不可见或 disabled；保留项（新会话、工作区只渲染当前一个 Workspace、DSH 历史会话列表与旧会话重开、模型只读、访问模式）正常。
- 证据：`evidence/t7-ui.md` + 截图。

### T8 · 回归与文档

- 步骤：
  1. `python3 scripts/check_docs.py`；
  2. `mvn -B -f core/pom.xml verify`；
  3. `node --test web/test/*.test.mjs`（插件契约测试）；
  4. 检查 Host profile 的 `cordis.patch.yml`：没有 `disabled: true` 的 `session-controller` / `workspace-controller`；
  5. `git status` 无 `target/`、`node_modules/`、日志、token。
- 期望：全绿；标准 controller 零覆盖；共享面增量按技术设计 §8.1.1 的唯一清单逐项评审：
  新增端口 `TurnEvent` / `WebTurnStore`；`SessionStore.adopt` / `revive` /
  `findLatestMossResumable`（改抽象）；`TurnObserver.onEvent`；
  `WebTurnStore.endedBySessionTurn`；`ToolPermissionStore.grantRole` / `grantTool`；
  `TenancyService.adoptSession` / `requireAdoptedSession` / `endAdoptedSession` /
  `ownsSession` / `ownedSessionStatus`；`SessionService.find`、`PrincipalContext`；
  `core/domain` 未改。
- 证据：`evidence/t8-regression.txt`。

## 未覆盖与已知限制

- 飞书/CLI 适配器接入同一 Host：下一单元。
- 多 Principal、OIDC、公网/TLS、App/Mobile 原生：不在本单元。
- 本机用原生 PG16 执行 Web 审计用例；仅依赖 Testcontainers 的 PG 用例 skipped，CI 有 Docker 时复跑。
- 子 agent 的 Turn 授权按“继承 root turn”处理；如果 DSH 子 agent 的 turn 生命周期与 root 不一致，T3/T4 需补充实测。
- Turn 拒绝的 UI 文案取决于 DSH 对 `PreStepDecision.reject` 的呈现，T3 需实测后再定 P4 映射。

## 结果

### T0 · 通过（2026-12-02，P0 基线）

- **环境**：macOS Darwin 25.6.0 arm64；DSH `0.2.3-alpha.3-841f76d`；profile `moss-web-baseline`
  = `dsh-base` + `dsh-web-app`；模型 `xiaomi/mimo-v2.6-flash`；Host 只绑 `127.0.0.1`。
- **工作区预注册**：无头浏览器调不起系统目录选择器，P0 在 profile 内放了一个 10 行脚手架插件
  `plugins/p0-workspace/index.mjs`，启动时调用标准 `workspaceRegistry.create('/tmp/moss-v9-p0-workspace')`。
  它不是 Moss 插件，也不改 DSH 的会话/Agent/工具逻辑；P1 由 Moss 的 workspace provision 取代。
- **启动**：`DSH_HOME=~/.config/moss/dsh-poc pnpm dsh --profile moss-web-baseline --no-open
  --host 127.0.0.1 --port 0`，标准 UI 正常加载，composer 解锁。
- **会话 id**：`session-fa58a93e-efc9-4e9f-b726-1173e48265c5`、`session-8ddd1dff-ffd9-408f-86bf-f344c757f02c`，
  符合 DSH 的 `session-...` 格式；落在 `$DSH_HOME/sessions/--private-tmp-moss-v9-p0-workspace--/`。
- **轮次 1**：提示“读一下 README.md 的第一行，然后原样告诉我”→ `read` 工具调用 → 结果原文 →
  最终回复 `# P0 workspace`，用时 6 秒。
- **轮次 2**（推理等级 High）：提示“先想一下 README.md 里可能写了什么，然后读 README.md，告诉我它一共有几行”
  → `read` 工具调用 → 最终回复“一共 2 行”，用时 15 秒。
- **投影**：对话页把一轮收进“已完成，用时 N 秒”，展开后依次可见“上下文注入”“思考”（reasoning 正文）、
  “已读取文件 / `read`”“最终回复”；轨迹页可见 `read` 入参与工具结果原文。思考/工具默认折叠，
  这是 stock UI 的行为，不是投影缺失。
- **刷新与会话**：刷新后同一会话历史恢复；新建会话后旧会话保留在侧栏，可重新打开。
- **证据**：`evidence/t0-baseline.png`（对话）、`evidence/t0-baseline-trajectory.png`（轨迹）、
  `evidence/t0-baseline-reasoning.png`（展开思考）、`evidence/t0-baseline.txt`（token 已脱敏）。
- **结论**：stock DSH Host + MiMo 基线成立；没有 Moss 插件介入时，标准 UI 已具备
  思考/工具/结果/最终回复/历史/多会话能力。P1 可以在这个基线上加 `moss-runtime-plugin`。

### T1 · 通过（2026-12-02，P1 骨架）

- **启动**：`moss web --account owner ...` 装配 Moss → 启动 Control → provision Workspace →
  安装 `moss-web` profile → 启动 stock Host；Java 进程打印一次 `moss web: http://127.0.0.1:54826/?token=...`。
- **身份固定**：启动日志 `tenant=t_default principal=p_4d59cfc8b6a3 workspace=ws_p_4d59cfc8b6a3
  path=/tmp/moss-p1-storage/tenants/t_default/principals/p_4d59cfc8b6a3/workspace`；
  Control 不接受 Host 自报 Principal（`runtime/ready` 只回显配置的 `cli/owner`）。
- **Host 健康**：带 service token 请求 Control `/moss/web/health` 得到
  `{"ok":true,"runtimeReady":true,"runtimeId":"runtime-5a0d6420-...","inFlightTurns":0}`；
  Host 只监听 `127.0.0.1:54826`（`lsof`）；无 token 打开 Host 返回 401。
- **插件绑定**：`moss-runtime-plugin` 以 `workspaceRegistry.create` 把 Moss provision 的路径登记进
  DSH 标准 registry；浏览器打开后工作区直接选中，composer 解锁，无需目录选择器。
- **标准 Agent 未受影响**：在 P1 工作区放 `README.md`，提示“读一下 README.md” → `read` 工具 →
  7 秒完成并给出摘要；会话 id 仍为 DSH `session-...`。
- **关闭**：SIGTERM → 插件上报 `moss runtime stopped id=runtime-5a0d6420-...` → Host 退出 143 →
  `server closed drained=true remaining=0`。
- **测试（当时快照）**：`MossWebControlTest` 8 项通过（含 `runtime/ready`、health、缺 id 400）；
  `node --test web/test/moss-runtime-plugin.test.mjs` 2 项通过（ready/stopped、未配置时 unbound）。
  当前该测试文件已扩到 14 / 7 项；未配置现在 fail-closed，不再是 unbound。
- **证据**：`evidence/t1-start.png`、`evidence/t1-start.txt`。
- **限制**：本次 macOS 验收用 `--file-isolation off`，Host 与网关同 UID，仍用共享
  `--dsh-home`；per-Principal `.dsh-home`、setpriv/UID 与生产隔离在部署单元验证。

### T2 · 通过（2026-12-02，P2 Session ledger）

- **采纳**：浏览器打开 P2 Host 后，插件上报首个 DSH 会话
  `session-b73b74fa-c3df-4072-b727-31bb7351e237`；Control 以该 id 落 ledger，
  scope 为 `principal=p_4231e04d6c0d / workspace=ws_p_4231e04d6c0d / agent=main@p_4231e04d6c0d`，
  没有生成 Moss `s_...`，也没有预建会话。
- **刷新**：重载页面恢复同一会话与历史；已采纳的 id 幂等，不产生重复行。
- **新会话**：点“新会话”得到 `session-682683d1-f67e-4fd9-807e-e74801c469e8`，
  同样被采纳；旧会话仍保留在 DSH 历史与侧栏。
- **结束**：Host 收到 SIGTERM 时插件上报 `session/disposed`，两条会话在 ledger 中结束。
- **重启复活（2026-12-02 修复）**：Host 重启后 DSH resume 的历史会话会再次触发
  `session/created`，ledger 把同一 DSH 会话从 `ENDED` 幂等拉回 `ACTIVE`；已用
  Control 直接重采纳验证。
- **测试（当时快照）**：`MossWebControlTest` 10 项（采纳、幂等授权、dispose 后拒绝、缺参 400）；
  `node --test` 6 项（采纳/结束上报、root session 归并、fail-closed）。当前为 14 / 11 项。
- **证据**：`evidence/t2-ledger.png`、`evidence/t2-t3-session.txt`。

### T3 · 通过（2026-12-02，P2 Turn 授权）

- **允许**：第一轮 pre-step 授权返回 `t_...`，模型执行 `read` 并完成，Control 记录
  `turn ended ... status=completed`。
- **幂等**：同一 `(session, turn)` 重复请求返回同一 `turnId`（`MossWebControlTest`）；
  插件按 `agent/pre-step` 的每个 root step 调用，Control 用 `(sessionId, dshTurn)` 收敛。
- **拒绝**：对已 dispose 的会话再发消息，授权返回 `allow:false/E_SESSION_ENDED`，
  插件返回 `{kind:'reject'}`；Control 记录 `turn ended ... status=blocked`，模型未执行。
- **拒绝审计（2026-12-02 补）**：第一轮自动化 UAT 发现拒绝轮只在日志里有 `blocked`，
  PG `web_turns` 没有对应行；已修 `turnAuthorize` 的拒绝路径，先生成 turnId 并写
  `DENIED`，`turn/ended` 再收口为 `BLOCKED`。复跑后该会话出现
  `dsh_turn=2, status=BLOCKED`，见 `evidence/uat-auto-verify.txt`。
- **fail-closed**：Control 不可达/500 时插件拒绝 step（Node 测试）。
- **UI**：拒绝后对话里只有一条空的“已完成，用时 1 秒”，没有稳定错误文案；
  P4 映射 reason（见 `technical-design.md` §12）。
- **证据**：`evidence/t3-deny.png`、`evidence/t2-t3-session.txt`。

### T4（guard on）· 通过（2026-12-02，P3 Tool Guard + PG 审计）；guard off 待验（T4b）

- **环境**：本地 PG16（`127.0.0.1:55432/moss`），Flyway 已到 V5；guard on；
  `--web-tool-guard-allow read,glob,grep`；单 Principal。
- **允许**：模型调用 `read` → Control `tool authorize decision=ALLOW` →
  `tool dispatched` → 工具执行；`tool_authorizations` 写 ALLOW，
  `tool_dispatches` 写一条。
- **拒绝**：模型调用 `bash` → Control `decision=DENY reason=E_TOOL_NOT_GRANTED`；
  工具体未执行（无 dispatch 行）；UI 显示模型转述的稳定原因。
- **子 session**：tool guard 沿 `session.header.parentSession` 归到 root，`toolCallId`
  用 `actorSessionId:callId`，不与 root 撞；runtime 插件对子 session 不采纳、不单独
  授权、不上报 turn/end。**未在真实 DSH 子 agent 上实测**，只有 Node 契约测试与代码
  修复；真实子 agent 证据留待 P4/T4 补。
- **Turn 审计**：`web_turns` 两轮均为 `COMPLETED`，有 authorized/ended 时间；
  `(session_id, dsh_turn)` 唯一。
- **PG 多会话**：两条 DSH 会话均为 `ACTIVE`（`source='DSH'`）；
  `sessions_one_open_moss` 只约束 Moss 自建会话；旧 V1 的唯一索引已由 V5 放宽。
- **测试**：`MossWebControlTest` 14 项（含 tool allow/deny/dispatch、audit、
  scope 隔离、会话复活）；`node --test web/test/*.test.mjs` 11 项（runtime 8 + tool guard 3）。
- **证据**：`evidence/t4-tool-guard.png`、`evidence/t4-tool-guard.txt`
  （含 `sessions` / `web_turns` / `tool_authorizations` / `tool_dispatches` 查询结果）。
- **限制**：审批（ask）未启用；`--web-tool-guard-allow` 只授 READ 风险；权限管理
  仍是运维/UAT 入口，不是产品化角色管理。guard off 对照**未执行**，单列为 T4b
  待验（只有 `moss-tool-guard.test.mjs` 证明插件 inert）；A6 当前只对 guard on
  部分签收，不宣称 guard off 的 PG 无审计行。

### T4 · 自动化 UAT（2026-12-02）

- **顺序**：无头 Chrome 打开 Host → 新会话「你好」→ 新会话 `read README.md` →
  同会话 `bash pwd` → 新会话 `read README.md`；随后停用当前会话再发一条。
- **结果**：问候完成；`read` 授权 ALLOW 并 dispatch；`bash` 返回
  `E_TOOL_NOT_GRANTED` 且无 dispatch；新会话仍可读；停用会话后的那一轮被拒绝，
  PG `web_turns` 记为 `BLOCKED`。
- **边界**：无 token 打开 Host 返回 401；Control health `runtimeReady=true`；
  刷新恢复同一会话历史。
- **测试**：`mvn -B -f core/pom.xml verify` Tests run 243（含 skipped 24）；
  `node --test web/test/*.test.mjs` 11 项通过。
- **修复后复跑**：循环审计修复后重启 UAT，新会话一轮完成，`read` 类工具可用、
  越界路径被 `E_PATH_ESCAPE` 拒绝、未授权工具 `E_TOOL_NOT_GRANTED`；PG `web_turns`
  正常落行；DeepSeek provider 不再出现在 Host 日志/模型目录。
- **第 2 轮修复后复跑（21:08，最新 classes）**：`runtimeReady=true`；无 token 401；
  DSH 注册表与界面侧栏都只有 1 个 Workspace；4 条历史会话可重开；新会话
  「你好」完成，`read README.md` ALLOW+dispatch，`bash pwd` DENY 且未执行；
  PG `web_turns` / `tool_authorizations` / `sessions` 均落行；界面模型只有 MiMo。
- **证据**：`evidence/uat-auto-read.png`、`evidence/uat-auto-deny.png`、
  `evidence/uat-auto-blocked.png`、`evidence/uat-postfix.png`、
  `evidence/uat-live-workspace.png`、`evidence/uat-live-history.png`、
  `evidence/uat-live-hello.png`、`evidence/uat-live-read.png`、
  `evidence/uat-live-deny.png`、`evidence/uat-auto-verify.txt`
  （含 `sessions` / `web_turns` / `tool_authorizations` / `tool_dispatches` 查询结果）。

### T5–T8

待 P4 起逐项填写。
