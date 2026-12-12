# v22 移动办公 Web 入口 · 测试方案

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 登录与无横向滚动 | T1 |
| A2 抽屉项目/搜索/排序/新建项目 | T2、T15 |
| A3 项目详情/新建会话/归档 | T3、T15 |
| A4 待处理 | T4、T15 |
| A5 对话/流式/工具/键盘 | T5、T15、T17 |
| A6 审批/提问/停止/重试/切历史 | T6 |
| A7 文件上传/预览/下载 | T7 |
| A8 设置 | T8 |
| A9 桌面不变 | T9 |
| A10 PWA 安装与认证 | T10、T16 |
| A11 Profile 安装与启动 | T11 |
| A12 许可证/NOTICE | T12 |
| A13 自动检查 | T13 |
| A14 端到端移动办公 | T14、T17 |

## 用例

### T1 · GT OIDC 登录与主界面

- 前置：staging portal 可达；GT 测试账号具备 Moss 角色；iPhone Safari 18+ 与 Android Chrome 各一台。
- 步骤：打开 portal 根地址 → 完成 GT OIDC → 进入工作台；检查页面主体左右滑动；检查顶部/底部安全区。
- 期望：能看到 Moss 工作台（主会话、项目/待处理入口）；页面主体无横向滚动；刘海/底部手势区不遮挡操作；控制台无新增错误。

### T2 · 抽屉项目、搜索、排序、新建项目

- 前置：测试 Principal 下至少有 2 个项目，其中一个含会话。
- 步骤：打开抽屉 → 搜索项目名 → 打开“视图选项”切换“按项目/单列表”“最近更新/名称”“隐藏已归档/全部项目” → 点“新建项目”填名称/目标/验收并创建。再试一次故障：创建前停掉该 Principal 的 DSH Host（或断网）后提交。
- 期望：搜索过滤正确；排序与筛选立即生效；新建项目成功出现在列表并选中；空搜索显示空态；失败时保留输入并提示“创建失败，请重试。”。

### T3 · 项目详情、新建会话、归档

- 前置：至少一个未归档项目，主会话可用。
- 步骤：打开项目 → 查看目标/验收/会话/结果 → “编辑配置”改目标并保存 → “新建会话” → 打开新会话 → 返回项目 → “归档项目” → 紧凑 dialog 取消 → 再次归档确认 → 确认后仍停在项目详情，“…”菜单出现“取消归档”（桌面头部不新增按钮）→ 返回抽屉在“仅显示已归档”里找回 → 取消归档。再注入故障：归档确认时断网，确认提交。
- 期望：四段内容正确；编辑保存生效；新建会话成功打开；归档前出现移动端确认 dialog；取消不改变状态；归档后留在详情且从默认列表隐藏；可取消归档；加载失败显示“无法加载项目。你的登录仍然有效。”+重试；归档失败在弹层显示“归档失败，请重试。”，不改变归档状态，原“归档”按钮仍可再次提交（没有单独的“重试”按钮）。

### T4 · 待处理

- 前置：至少两条待处理事项——一条带服务端自定义 action label 的 `dismissible=true` 项，一条 `dismissible=false` 项（可由审批/提问或测试数据触发）。
- 步骤：打开抽屉“待处理” → 查看标题/项目/会话/正文 → 点主操作（服务端 label）→ 返回 → 点“刷新” → 点 dismissible 项的“标记已处理”。再注入故障：停掉该 Principal 的 DSH Host 后点另一条 dismissible 项的“标记已处理”，确认提示后恢复 Host。
- 期望：主操作跳到正确目标；刷新后列表/数量与服务端一致；标记后条目消失、数量减少；服务端失败显示“处理失败，请重试。”；不可 dismiss 的条目没有“标记已处理”；空态显示“没有待处理事项。”。

### T5 · 对话、流式、工具、键盘

- 前置：测试会话可用模型；准备一个会触发工具（如读文件/列目录）的 prompt。
- 步骤：输入并发送 → 观察流式输出 → 展开工具详情 → 聚焦输入框唤起键盘 → 旋转屏幕 → 滚动会话。
- 期望：流式逐块出现；工具详情可展开/收起；键盘弹起不遮挡输入框；无横向滚动；发送成功且消息进入会话。

### T6 · 审批/提问、停止/重试、切换历史

- 前置：准备会触发审批（如 bash）或提问的 prompt；至少两个会话。
- 步骤：触发审批 → 允许/拒绝；触发提问 → 作答；运行中停止 → 重试；从抽屉切换另一个会话再切回。
- 期望：审批/提问卡可点，结果生效；停止后轮次结束；重试产生新一轮；切换后上下文不串、草稿不串。

### T7 · 文件上传、预览、下载

- 前置：手机相册/文件里有一个可上传文件；会话里有一个可预览的生成文件或附件。
- 步骤：输入区“+” → 选择文件 → 发送；点文件名 → 全屏预览 → 下载/分享 → 返回；打开文件树，长按/菜单复制路径。再注入故障：上传超限/不支持的文件，或预览一个已被删除的文件。
- 期望：附件出现在输入区并随消息发送；预览全屏且不被裁切；文件树可展开且不被裁切；复制路径可用；下载/分享可用（按宿主能力）；失败有提示。

### T8 · 设置

- 前置：已登录。
- 步骤：打开设置 → 切换模型 → 改权限 → 切换语言 → 切换浅色/深色/跟随系统 → 调字号 → 打开“插件管理”与终端入口（只验证可进入）→ 返回再打开。再注入故障：保存时断网/停 Host。
- 期望：设置保存并生效；语言切换后界面文案更新；页面不破版；终端/插件管理能进入但复杂操作仍回桌面；保存失败有提示且不丢当前会话。

### T9 · 桌面回归

- 前置：桌面 Chrome/Safari，窗口 ≥1024px，精细指针。
- 步骤：先从 `main`（v21 结果）截桌面基线，再在本分支同尺寸截“改动后”，对比主界面/抽屉/项目详情/设置/对话；操作一遍主要按钮。移动基线见 `evidence/*-baseline.png`（stock DSH + 3.3.6，不含 Moss 面板）。
- 期望：布局、控件与交互无变化（移动专属入口不出现，`.mw-mobile-only` 保持隐藏）；移动 CSS 不生效（`matchMedia` 不匹配）；允许共享的空态/错误提示文案修正（空态“还没有项目，新建一个。”“请选择一个项目。”，创建/保存/归档失败提示），文案变长导致的换行/高度变化允许；无新增控制台错误。

### T10 · PWA 安装与认证

- 前置：HTTPS staging；iPhone Safari 18+ 与 Android Chrome。
- 步骤：打开 portal → 分享/菜单“添加到主屏幕” → 从主屏幕图标启动 → 如要求登录则完成 GT OIDC → 打开工作台 → 登出 → 再次从图标启动。
- 期望（必须，判定 A10）：图标、名称 Moss 正确；从主屏幕启动后能完成 GT OIDC 并进入工作台；登出后需要重新登录；未登录直接访问工作台被 OIDC 拦截。
- 期望（非阻塞）：standalone 独立窗口（无浏览器地址栏，不是设备全屏）；theme-color 随浅色/深色主题变化（由 `dsh-web-mobile` 管理）。若 iOS 主屏幕 OIDC Cookie 隔离导致只能降级为 Safari 快捷方式，记已知问题，不判 A10 失败；完整 PWA 留下一单元。

### T11 · Profile 安装与启动

- 前置：本机或 staging 的 Moss Host；可写 `DSH_HOME`。
- 步骤：跑一次 `moss web`（或等价启动）→ 检查 `$DSH_HOME/profiles/moss-web/plugins/moss-mobile-ui/` 是否有 `index.mjs`、`package.json`、`lib/`、`LICENSE`、`NOTICE`；打开页面检查 client module graph 与浏览器控制台；重启一次。
- 期望：插件目录完整；`dsh-web-mobile` 出现在 client module graph；Host 正常启动；重启后仍在；无 Host 报错、浏览器控制台无 error。

### T12 · 许可证与 NOTICE

- 前置：仓库。
- 步骤：检查 `web/src/moss-mobile-ui/LICENSE`、`NOTICE`、`FORK.md`、根 `NOTICE`；核对上游仓库/tag/commit、裁剪清单、本地 patch。
- 期望：MIT 文本保留；归属清楚；版本/commit 可追溯；无密钥/凭据。

### T13 · 自动检查

- 前置：仓库根；Docker 可选。
- 步骤：`python3 scripts/check_docs.py`；`mvn -B -f core/pom.xml verify`；`node --test web/test/*.test.mjs`。若改了 vendored 源码，按 `web/src/moss-mobile-ui/FORK.md` 从上游 tag 重建 `lib/` 后重跑本用例；npm 发行包不带构建脚本，本仓不跑上游 `npm run verify`。
- 期望：docs 退出 0；Maven BUILD SUCCESS；Docker 未启动时 PG 用例记“未执行”；Node 测试全绿。

### T14 · 端到端移动办公

- 前置：模型 Provider/Key 可用；测试 Principal；手机。
- 步骤：新建项目 → 新建会话 → 发一个带工具的 prompt → 看结果 → 处理一条待处理 → 切换会话 → 归档项目。
- 期望：全流程在手机上完成，不需要回桌面；每步有截图/录屏；无阻断性错误。

### T15 · 空/加载/错误/无权限/长文本/窄屏

- 前置：准备空项目、空会话、空结果、空待处理；准备长项目名/长目标；一个无权限或已删除的项目 id。
- 步骤：
  1. 逐个打开空态；
  2. **断网**：Chrome DevTools → Network → Offline，或关 Wi-Fi/飞行模式，等顶部提示与自动重连；
  3. **Host 故障**：停掉该 Principal 的 DSH Host，刷新工作台触发“无法加载…你的登录仍然有效。”；
  4. **服务端拒绝**：用无权限 Principal 打开项目/新建会话，确认文案不暴露资源 id；
  5. **触屏**：390×844、`hasTouch` 的真实设备或 DevTools 设备模拟（不是仅缩窗口），验证无 hover 时操作按钮常显、行高 ≥44px；320px 宽再走一遍抽屉/项目详情/对话。
- 期望：空态/加载/错误文案符合 interface §4；错误有重试；断网不假装已连接；长文本换行或省略；320px 无横向滚动、按钮不重叠。

### T16 · Portal manifest/icons 安全

- 前置：portal 可访问。
- 步骤：未登录 `GET /manifest.webmanifest`、`GET /icons/icon-192.png`、`GET /icons/unknown.png`、`GET /icons/%2e%2e/portal.css`；已登录打开工作台。
- 期望：前两者 200；未知图标 404；编码路径穿越 4xx；工作台未登录仍被 OIDC 拦截。

### T17 · 压缩、SSE、WebSocket

- 前置：手机 + 网络限速（Chrome DevTools / iOS 开发者工具）。
- 步骤：打开长会话；观察流式；断网再恢复；检查 WebSocket 重连。
- 期望：流式不中断；无双重压缩导致的解析错误；断线有提示并自动恢复；恢复后会话可用。

## 环境与数据

- **首选 staging**：`https://moss-preview.staging.grandtheory.cn` + GT 测试账号；真实 DSH Host、真实模型。
- **本机备选**：仓库根 `mvn -B -f core/pom.xml verify`；按 `.dev-sop/profile.md` 的环境起 `moss web`（macOS 用 `--file-isolation off`），profile 由启动流程安装。
- **模型**：A14/T5/T6 需要可用 Provider/Key；没有 key 时这些用例记“未执行”，不冒充通过。
- **测试数据**：新建 `v22 mobile UAT <日期>` 项目、1–2 个会话、两条待处理（一条 dismissible 且带服务端自定义 action label，一条非 dismissible）；不删除/归档所有者现有数据；不引入设备配对。
- **清理**：归档测试项目；测试会话留在测试 Principal 下；不清理生产数据。
- **证据**：截图/录屏存 `docs/versions/v22-mobile-web/evidence/`（或 PR 附件），按用例编号命名。

## 结果

实现完成后填写；未执行写“未执行”，不写“应该没问题”。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 未执行（需真机 + staging） | |
| T2 | 未执行（需真机 + staging） | |
| T3 | 未执行（需真机 + staging） | |
| T4 | 未执行（需真机 + staging） | |
| T5 | 未执行（需真机 + 模型 Key） | |
| T6 | 未执行（需真机 + 模型 Key） | |
| T7 | 未执行（需真机 + 测试文件） | |
| T8 | 未执行（需真机 + staging） | |
| T9 | 未执行（需桌面浏览器截图对比） | |
| T10 | 未执行（需真机 PWA） | |
| T11 | 部分通过：stock web profile + Moss-style 插件行，client module graph 已包含 `dsh-web-mobile`（743024 B，31 处 `pointer: coarse`）；完整 `moss web`/portal 启动未执行 | `evidence/t11-profile-module.txt` |
| T12 | 通过：LICENSE / FORK.md / NOTICE（根与 vendored）齐，tag/commit 可追溯 | `evidence/t12-license.txt` |
| T13 | 通过：docs 0；Maven BUILD SUCCESS（Portal 82、Harness 292）；Node 113 pass；PG 未执行 | `evidence/t13-checks.txt` |
| T14 | 未执行（需手机 + 模型 Key） | |
| T15 | 未执行（需真机/断网/Host 故障/320px） | |
| T16 | 通过（MockMvc manifest/icons/404/编码穿越；真机 PWA 未执行） | `evidence/t16-portal-assets.txt` |
| T17 | 未执行（需手机限速/断网） | |

## 已知问题

- `dsh-web-mobile@3.3.6` 是社区插件；已在 stock DSH `0.2.3-alpha.2` web profile 上验证 client module 可加载（T11 部分通过）。完整 Moss portal 启动与真机 T1–T10/T14–T17 尚未执行。
- iOS 主屏幕 PWA 的 OIDC Cookie 隔离待 T10 实测；失败时记录为已知问题，保留 manifest/icons，把完整 PWA 安装留到下一单元。
- Docker 未启动时 PG 用例未执行，按 `.dev-sop/profile.md` 记录，不算通过。
