# v8 DSH Desktop 复用 spike · 测试方案

- 状态：测试方案已定；spike 结果已填（2026-12-02；T5 通过，T6 未单独执行）
- 需求：[prd.md](prd.md)
- 技术设计：[technical-design.md](technical-design.md)
- 上游：`deepseek-ai/deepseek-harness` @ `841f76d3`，`@deepseek-ai/dsh-desktop` `0.2.3-alpha.3`

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 官方桌面构建并可启动 | T1、T2 |
| A2 真实 Xiaomi 模型对话 | T3 |
| A3 接缝图与代码引用 | T4（并对照技术设计 §1.4） |
| A4 一次 UI → 后端往返或具体阻塞 | T5、T6 |
| A5 fork / 复用 / 自研决策 | T7 |
| A6 不改 Moss `core/**`，文档与构建保持绿 | T8 |
| A7 证据可复现 | T1–T8 的证据列 |

## 用例

### T1 · 依赖安装与构建

- 前置：外部 clone 在 `841f76d3`；Node 24、pnpm 11.28.5（以 `package.json` 的 `packageManager` 为准）；macOS arm64；网络可访问 npm registry（必要时走本机代理）。
- 步骤：
  1. 记录 `git rev-parse HEAD`、`node -v`、`pnpm -v`、`uname -m`；
  2. `pnpm install`；
  3. `pnpm run build:web`（如果 desktop 构建依赖前端产物）；
  4. `pnpm run build:desktop`；
  5. 记录退出码、耗时、产物路径和失败日志。
- 期望：构建脚本退出 0；`apps/desktop/lib/main.js` 与前端静态资源存在；产物可被 T2 启动。
- 证据：`evidence/versions.txt`、`evidence/build.log`、产物路径清单。
- 失败处理：记录失败包/脚本/错误；如果只是签名、公证或 Windows 交叉构建失败，记为“非阻塞”，不冒充 A1 通过。

### T2 · 桌面启动与 Host 就绪

- 前置：T1 产物；干净的 `DSH_HOME`（或专用测试 home），避免污染现有 profile；macOS 允许启动 Electron。
- 步骤：
  1. 用开发模式或打包产物启动桌面；
  2. 观察窗口是否出现；
  3. 从日志记录 Host 端口、profile 路径、是否出现 Welcome；
  4. 关闭窗口，确认 Host 子进程退出。
- 期望：窗口出现；Host 在 `127.0.0.1:<port>` ready；无未处理异常；退出后无残留 Host 进程。
- 证据：`evidence/desktop-startup.png`、`evidence/desktop.log`、`ps` 前后对比。
- 失败处理：如果窗口出现但卡在 Welcome，记录为“启动成功、进入工作区失败”，A1 只算部分通过。

### T3 · 真实 Xiaomi 模型对话

- 前置：T2；在桌面 profile 中配置 Xiaomi provider（密钥只在私有环境/进程环境，不写入仓库）；模型可用。
- 步骤：
  1. 在桌面 UI 新建/打开会话；
  2. 发送一条明确要求使用工具的消息（例如让 Agent 读取一个临时文件或列出目录）；
  3. 记录模型回复、工具调用/结果、错误（如有）；
  4. 如果模型未触发工具，再发一条明确要求工具的消息；仍不触发则记录“模型未触发工具”，不伪造。
- 期望：至少一轮真实模型回复；若触发工具，记录工具名、参数摘要、结果；无密钥/模型不可用时记为“未执行”。
- 证据：`evidence/chat-xiaomi.png`、`evidence/chat-xiaomi.log`（脱敏）。
- 失败处理：provider 配置失败、网络失败、额度失败分别记录；不把 mock/回放当真实模型证据。

### T4 · 接缝测绘复核

- 前置：上游源码；技术设计 §1.4 的接缝表。
- 步骤：
  1. 按表逐项打开文件/符号，确认行号与职责仍匹配；
  2. 补记技术设计未覆盖的接缝（例如 `apps/web` 的静态资源、`dsh-api-gateway` 的 WS 路径、`dsh-host-authentication-desktop` 的 provider）；
  3. 用一次实际启动日志验证 Host 端口、profile、认证 Cookie 路径。
- 期望：每个接缝都能在代码里找到；没有“只在文档里存在”的组件；新增接缝写回技术设计。
- 证据：技术设计 §1.4 的更新 diff；`evidence/seam-notes.md`。

### T5 · 外部 Host 原型（首选）

- 前置：T2；独立 `dsh web` 可启动；外部 clone 已按技术设计 §3.3 打最小补丁（只改 `host-process.ts` 与 `main.ts` 的开发期分支）。
- 步骤：
  1. 启动 `dsh web`（不带 `--open`），从输出取 `http://127.0.0.1:<port>/?token=...`；
  2. 用 `curl -i` 请求根路径，捕获 `303` 的 `set-cookie`（`dsh-auth-*`）；
  3. 设置 `MOSS_DESKTOP_EXTERNAL_HOST_URL`（去掉 query）、`MOSS_DESKTOP_EXTERNAL_HOST_COOKIE`、`MOSS_DESKTOP_EXTERNAL_INJECTIONS=[]`；
  4. 启动桌面；
  5. 观察 UI 是否加载、是否跳过 Welcome、是否能读取会话列表；
  6. 发送一条消息，确认 Host 日志出现对应请求/会话；
  7. 关闭桌面，确认没有杀掉外部 `dsh web`。
- 期望：桌面加载外部 Host 的 UI；至少一次 UI → Host 往返；外部 Host 不被桌面停止。
- 证据：`evidence/seam-prototype/commands.txt`、`evidence/seam-prototype/host.log`、`evidence/seam-prototype/roundtrip.json`、`evidence/seam-prototype/external-host-roundtrip.png`。
- 失败处理：按失败点分类记录：
  - `isOwnedHostUrl` 拒绝：记录 URL 形态；
  - `injections` 缺失导致 boot 失败：记录 IPC 错误；
  - Welcome 端点不可用：记录 `connectDesktopWelcome` 错误；
  - WebSocket 401：记录 Cookie/authority；
  - 其他：记录堆栈。
  失败后进入 T6。

### T6 · 替换 Host entry 原型（备选）

- 前置：T5 失败或只完成部分往返；外部 clone 可改 `host-process.ts` 的 entry。
- 步骤：
  1. 写一个最小 `moss-desktop-host` 假进程，实现 `starting` → 接收 `desktop-auth` → `ready {url, injections}`；`url` 指向一个本地 HTTP 服务；
  2. 该 HTTP 服务至少提供 `/` 静态页和一次 JSON 往返（例如 `/api/ping`）；
  3. 把 `DesktopHostProcess.start()` 的 entry 指向该假进程；
  4. 启动桌面，确认页面加载并完成一次 `/api/ping`；
  5. 记录需要但假进程未实现的桌面能力（Welcome、boot injections、WebSocket、文件拖拽等）。
- 期望：证明 IPC/URL/Cookie 接缝可被非 DSH Host 复用；列出 Moss 正式 Host 必须实现的协议清单。
- 证据：未执行（T5 已通过，未单独运行备选方案）。

### T7 · 路线对比与决策

- 前置：T1–T6 结果。
- 步骤：
  1. 按技术设计 §4.4 的维度填表：改动面、维护成本、升级风险、安全边界、首期速度；
  2. 对每条路线列出 Moss 侧必须新增的组件（Web 入口、Host 适配、Principal 绑定、Tool Guard 绑定）；
  3. 给出推荐路线与不推荐理由；
  4. 如果形成架构决策，按 `python3 scripts/next_number.py` 取 ADR 编号。
- 期望：所有者能据此拍板；推荐不是“都能做”，而是有明确取舍。
- 证据：技术设计 §4.4 结果表；ADR（如需要）。

### T8 · Moss 仓库回归

- 前置：Moss spike 工作区，未修改 `core/**`。
- 步骤：
  1. `git status --short` 确认只有 `docs/versions/v8-dsh-desktop-entry/`（以及必要的工作区配置）；
  2. `python3 scripts/check_docs.py`；
  3. `mvn -B -f core/pom.xml verify`；
  4. 如果构建失败，确认是否由本单元引起；不是则记录基线失败。
- 期望：文档链接通过；Moss 构建全绿；`core/**` 无 diff。
- 证据：命令输出、`git diff --stat`。

## 环境与数据

- **机器**：macOS arm64；Node 24；pnpm 11.28.5；Electron 44（由 `apps/desktop/package.json` 固定）。
- **DSH home**：T2–T3 使用独立测试 home（例如 `DSH_HOME=/tmp/moss-v8-desktop-home`），避免污染现有 `~/.config/moss/dsh-poc`；外部 Host 原型使用独立 profile。
- **模型**：Xiaomi provider 的 key 只在进程环境/私有 backup；仓库与证据中不出现 key。
- **网络**：npm registry 可能需要本机代理；代理地址不写入仓库。
- **清理**：关闭桌面与外部 Host；删除临时 home 前先确认路径；不删除现有 `dsh-poc` profile。

## 结果

执行后填写。格式：

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `evidence/versions.txt`、`evidence/build.log`：`pnpm install`、`build:artifacts`、`build:desktop` 均退出 0；首次直接 `build:desktop` 因缺少生成物失败，已记录 |
| T2 | 通过 | `evidence/desktop-startup.png`、`evidence/desktop.log`：`Harness Dev` 窗口出现，`DSH_HOME=/Users/lijinzhao/.dsh`，Host ready，退出后无残留 |
| T3 | 通过 | `evidence/chat-xiaomi.png`、`evidence/chat-xiaomi-tool.png`、`evidence/chat-xiaomi.log`：官方桌面完成 1 轮 Xiaomi `MiMo V2.6 Flash` 对话（2 步）；`bash` 工具执行 `echo v8-desktop-spike`，输出 `v8-desktop-spike` |
| T4 | 通过 | 技术设计 §1.4 与实际文件/符号复核；补记 `locale-bootstrap`、`onboarding-api-key`、WebSocket origin 过滤为额外接缝 |
| T5 | 通过（有前置补丁） | `evidence/seam-prototype/external-host-roundtrip.png`、`prototype.patch`、`blockers.md`：外部 `dsh web` Host 往返返回 `EXTERNAL-HOST-OK`；`injections=[]`、Welcome/locale/onboarding 是实测阻塞，已按原型补丁绕过 |
| T6 | 未执行（T5 已通过） | 备选 host-entry 方案未单独运行；T5 已满足 A4 的“一次 UI → 后端往返” |
| T7 | 通过 | 技术设计 §5 的路线对比与推荐；原型证明复用壳需要补 Welcome/locale/onboarding 与控制通道 |
| T8 | 通过 | `python3 scripts/check_docs.py` 退出 0；`mvn -B -f core/pom.xml verify` BUILD SUCCESS（harness 223 run / 24 skipped / 0 failures）；`git status` 只有 `docs/versions/v8-dsh-desktop-entry/` |

未执行项必须写明原因（无 key、网络、签名、平台限制），不得留空或写“通过”。

## 已知问题

- 本单元不验证 Windows/Linux 产物、签名、公证、Gatekeeper/SmartScreen。
- 外部 Host 原型只允许 `127.0.0.1`，不验证远程 Host；远程访问仍受 ADR 0005 约束。
- 桌面官方更新与遥测默认指向 DSH 官方；spike 只记录，不修改。
- 官方桌面是单 owner 壳；多 Principal/Workspace 切换不在本单元验证。
- 如果 T5/T6 都失败，A4 以“具体阻塞点 + 替代方案”验收，不强行做出往返。
