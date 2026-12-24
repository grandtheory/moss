# v35 Android App 会话完成通知 · 测试方案

> 状态：已确认（2026-12-16 所有者确认；第 4 关锁定）。
>
> 关联：[v35 需求](prd.md)、[v35 技术设计](technical-design.md)、[v35 界面](interface.md)。
>
> 结果见文末「结果」表（2026-12-16 本地/模拟器验证；2026-12-23 vivo 真机预发验证；未执行项如实标注）。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1、T2、T4 |
| A2 | T3、T4 |
| A3 | T4、T5 |
| A4 | T6 |
| A5 | T7 |
| A6 | T8 |
| A7 | T9、T10 |
| A8 | T11 |
| A9 | T12 |

覆盖需求的每一条，不多不少。

## 用例

### T1 · 主会话/项目会话正常完成产生通知与文案

- 前置：内存 `NotificationStore`（PG 版本在 T12 契约测试同跑）+ 假 `NotificationDeliveryPort`；一个 Principal、一个项目（task title=`本地服务验证`）与一个会话（`subagentLabel=本地验证会话`）、一个 MAIN 会话；设备已绑定且在线；关闭前台抑制。
- 步骤：
  1. 通过 `MossWebControl.workbenchEvents` 或 `NotificationService.recordCompletion` 注入项目会话 `TURN_ENDED`（`reason.kind='completed'`，`lastAssistantMessage='结论：LOCAL_V34_OK。…'`；无 ResultPack 时先派生 ResultPack）。
  2. 注入 MAIN 会话 `TURN_ENDED`（completed，`lastAssistantMessage` 为长文本：换行/连续空白 + 超过 120 个 Unicode code point）。
  3. 注入项目会话 `TURN_ENDED`（completed，ResultPack summary 与 `lastAssistantMessage` 不同）。
  4. 注入项目会话 `TURN_ENDED`（completed，无摘要且无 ResultPack）。
- 期望：
  - 步骤 1 产生 `PROJECT_COMPLETED`，标题 `《本地服务验证》/《本地验证会话》已完成`，正文为摘要；步骤 2 产生 `MAIN_COMPLETED`，标题 `主会话已完成`，正文折叠连续空白且最多 120 个 Unicode code point，超出截断并追加 `…`（省略号不计入 120）；步骤 3 优先 ResultPack `summary`；步骤 4 正文 `本轮已完成。`。
  - 每事件只有一条事件记录；每设备一条投递；`NotificationDeliveryPort` 收到事件后投递状态为 `SENT`，未 ACK 前为待补发。

### T2 · 不产生通知的终态/角色

- 前置：同 T1；另有归档项目 `归档项目`、无 taskId 的 entry WORKER、DSH subagent 会话（不在 ledger）、ResultPack 含 `openQuestions` 的等待输入会话、存在 OPEN Attention 的主会话与重复 sourceKey。
- 步骤：
  1. 注入项目会话 `TURN_ENDED`，`reason` 缺失或 `reason.kind` 为空：按正常完成处理，产生完成通知（与 `deriveWorkerOutcome` 判据一致）。
  2. 注入 `TURN_ENDED` `reason.kind='aborted'`、`'error'`、`'blocked'`：不产生通知。
  3. 注入等待输入/审批：本轮 `result_submit` 提交非空 `openQuestions` 的项目会话 completed，以及存在 OPEN Attention 的主会话 completed，均不产生通知；将 Attention 置为 `RESOLVED` 后再次 completed 产生通知；worker 下一轮 `result_submit` 省略或清空 `openQuestions` 后 completed 恢复通知。
  4. 注入归档项目会话 completed；注入 entry WORKER completed；注入 DSH subagent 会话事件（通过 `/moss/web/events` 且该会话不在 ledger，或直接验证服务不为其建事件）；注入 `payload.trigger='CHILD_REPORT'` 的主会话 completed。
  5. 以同一 `eventId`/sourceKey 重复提交同一项目会话完成事件。
- 期望：步骤 1 产生通知；步骤 2 aborted/error/blocked 不产生事件/投递；步骤 3 等待输入/OPEN Attention 被排除，关闭 Attention 后恢复通知；worker 下一轮 `result_submit` 省略/清空 `openQuestions` 后完成恢复通知（不被旧 ResultPack 永久抑制）；步骤 4 归档项目、无 taskId WORKER、subagent、`CHILD_REPORT` 均不产生事件/投递；步骤 5 只保留一条事件，不重复投递；`MossWebControl` 不因通知失败返回 500（注入抛异常的 fake 服务只记录 warn，事件仍 accepted）。

### T3 · 自动回执抑制与重连去重

- 前置：真实 `moss-runtime-plugin.mjs` 契约测试环境（假 DSH ctx/sessionController）与 `NotificationService` 内存测试环境；设备已绑定；预先建立主会话回执 prompt（`requestId = main-report-<childId>-<turn>`）。
- 步骤：
  1. 在插件中模拟 `agent/inbox/claimed` 收到上述 `rpcId` 的 main turn，再触发该 turn 的 `session/event` `turn/end`；检查发往 `/moss/web/events` 的 `TURN_ENDED` payload。
  2. 把带 `trigger:'CHILD_REPORT'` 的事件送入 Control/NotificationService。
  3. 模拟普通用户主会话 turn 的 `TURN_ENDED`（无 trigger）。
  4. 对同一事件重复调用 `recordCompletion`；模拟 SSE 发送后断线，重连再次发送未 ACK 事件；客户端收到重复 `eventId`。
  5. 模拟 `session/disposed` 事件，确认 `reportTurns` 中该会话的未完成标记被清理（dispose 后无残留）。
- 期望：步骤 1 的 `TURN_ENDED` payload 含 `trigger:'CHILD_REPORT'`，`session/disposed` 与 dispose 后无残留；步骤 2 不产生主会话通知；步骤 3 产生主会话通知；步骤 4 服务端幂等不新增事件，未 ACK 重连会重发但客户端按已见 `eventId` 只弹一次通知并仍 ACK。

### T4 · App 前台抑制与后台/锁屏送达

- 前置：服务端测试用 fake `NotificationDeliveryPort` 控制 `isWebForeground`/`deliver`；真机部分完成 P3 后使用预发/生产 App 与可用 Moss 账号（设备 A）；另一台设备 B 在线用于对照。
- 步骤（服务端契约）：
  1. 模拟设备 A `isWebForeground=true`，注入项目会话 completed；随后切为 false 再注入另一完成事件。
  2. 模拟设备 A 前台提交测试通知。
- 期望（服务端契约）：步骤 1 第一条完成事件投递状态 `SKIPPED`/reason `FOREGROUND`，不进入补发；第二条切后台后创建 `PENDING`→`SENT`；设备 B 始终收到；步骤 2 测试通知不受前台抑制，设备 A 状态为在线时发送成功，离线时 API 返回 `E_DEVICE_OFFLINE`。
- 步骤（真机，P3 后填结果）：
  1. App 前台打开 Moss 时分别触发主会话完成与项目会话完成，确认都不弹系统通知；记录工作台状态变化。
  2. 切到后台并锁屏后，分别触发主会话正常完成与项目会话正常完成，记录从完成到通知栏出现的时间、标题与摘要（主会话 `主会话已完成`；项目 `《{项目}》/《{会话}》已完成`）；各重复 3 次验证前台/后台切换。
- 期望（真机）：前台不弹；后台/锁屏网络正常时主会话与项目会话完成通知均在 10 秒内出现在系统通知栏且各只出现一次；手机切回 App 后仍能看到工作台状态变化。

### T5 · 断线/断网补发与 24 小时保留

- 前置：内存 store 可注入 `Clock`；设备在线后断开连接；事件保留阈值 24h。
- 步骤：
  1. 设备离线，注入两条 completed 事件 A、B（时间 t1、t2）。
  2. 设备重连 SSE，检查先收到 A、B（顺序一致）；对 A ACK，不 ACK B 再次断开重连。
  3. 将时钟推进到事件 A、B 创建 24h 之后重连。
  4. 断言跨 Principal/跨设备不会看到彼此待发送事件。
- 期望：步骤 2 首次重连按创建顺序补发；A ACK 后不再重发，B 重发且客户端按 eventId 去重；步骤 3 超过 24h 的事件被清理不再发送；步骤 4 仅目标设备收到自己的事件。

### T6 · 前台服务、权限、常驻通知与关闭/解绑

- 前置：P3 后真机（Android 13+ 与 Android 12/以下各一台）；Moss App 已安装新版；已开启通知；另准备旧通知权限被拒绝场景。
- 步骤：
  1. 首次开启：点击 `开启本机通知`，出现 Android 权限对话框；先点 `不允许` → 设置显示 `权限未授权`；再点 `重新授权` 并允许，完成配对 → 设备列表出现本机、通知栏出现常驻通知，App 连上 SSE 后状态 `已开启`（连接前短暂 `重新连接中…`）。
  2. 点击常驻通知，确认打开 App。
  3. 在设置点 `关闭本机通知` → 点 `取消`；再点 `确认关闭`，检查常驻通知消失、服务停止、随后完成事件不再弹通知。
  4. 重新开启后，在系统设置关闭 Moss 通知权限，回到 App 设置检查 `权限未授权`；恢复权限并重新授权后恢复 `已开启`。
  5. 在另一台设备解绑当前设备，或在当前设备解绑其他设备，检查设备列表与状态。
  6. 在 `已开启` 状态点击 `发送测试通知`：按钮显示 `发送中…`，随后出现 `测试通知已发送，请查看通知栏。`，通知栏出现 `测试通知` 且点击打开主会话；离线设备调用测试接口返回 `E_DEVICE_OFFLINE`（对应设置内 `测试通知发送失败，请重试。`）。
- 期望：权限拒绝/恢复状态与文案符合 `interface.md` §3/§5；测试通知成功/离线失败与文案符合 §3；常驻通知为低优先级、无声、不可清除；关闭/解绑后服务与常驻通知停止；权限撤销后显示 `权限未授权` 且不弹完成通知；重新授权后恢复连接；其他设备解绑不影响本机。

### T7 · 配对与账号安全

- 前置：Portal MockMvc + 内存/PG store；已登录用户 A 与用户 B 的认证 ticket；内存 fake delivery。
- 步骤：
  1. 未登录调用全部 `/portal/notifications/api/**`；用户 A 创建 pairing、查询 pairing；用错误/过期/已使用 code 调 `/device/pair`；code 过期后轮询。
  2. 成功配对后检查数据库存储：`notification_pairings.code_hash`、`notification_devices.token_hash` 不含明文 code/token；应用日志不含明文。
  3. 用无 Bearer/错误 token/已解绑 token 调 `/device/stream`、`/device/status`、`/device/ack`；用户 B 尝试查询/解绑用户 A 的 deviceId；用户 A 解绑自己的设备后再用旧 token 访问。
  4. 退出登录（浏览器按 `MOSS_NOTIFY_DEVICE` 的 `Path=/` 真实携带 cookie 到 `POST /logout`，并验证 Set-Cookie 清除）与切换用户 B 登录；检查旧设备被删除、cookie 清除、旧 SSE 被关闭、设备列表只属于新 Principal。
  5. `/device/pair-denied` 后再用同一未过期 code 配对成功；浏览器 claim（localStorage 配对码）在重载后仍恢复 `权限未授权`，无 claim 的第二个浏览器不能领取第一台设备的 cookie、不显示其 DENIED 状态（同账号 Web 仍可显式解绑任一设备，见 `interface.md` §4.3）；`GET /pairings/{id}` 缺少/错误 `X-Moss-Pairing-Code` 返回 403 且不下发 cookie；已 PAIRED 的 code 再 pair 返回 `E_PAIRING_NOT_PENDING`；同一未过期 code 并发 pair 只允许一个成功。
  6. 对 `/portal/notifications/api/**` 的非安全方法不带/带错 `Origin` 发起请求。
- 期望：未登录 401；错误/过期/重复 code 对应错误码（404/410/409）；数据库/响应只出现哈希，token 只在 pair 响应出现一次；无/错/解绑 token 401；跨 Principal 404/403；退出登录只撤销本机设备并关闭 SSE；错误 Origin 403 `E_ORIGIN_DENIED`；DENIED 可重试；不产生跨账号事件投递。

### T8 · 通知点击目标会话与回退

- 前置：服务端事件带 `target.sessionId`（主会话/项目会话）；浏览器/Web 客户端测试可模拟 `moss_open_session` 参数与 DSH actions；P3 后真机完成冷启动/后台点击。
- 步骤：
  1. 已登录状态下点击主会话完成通知、项目会话完成通知（App 后台与冷启动各一次）。
  2. 清除登录会话（或过期）后点击通知，完成 GT 登录并检查落点；验证 `/portal/open?session=` 属性的保留与清理。
  3. 注入不存在的 sessionId、DSH 归档会话、Moss 已归档项目下的会话；检查回退主会话与提示。
  4. 验证 `moss-workbench-client` 首次加载不会先执行默认主会话导航覆盖深链；打开后 URL 查询参数被清除；`/portal/starting`、入口/错误页保留 `moss_open_session`；未登录访问 `/?moss_open_session=<id>`（含 Host 启动中 401 回根）时 `MossLoginRedirects.beginLogin` 保存该目标，登录成功仍回到目标会话。
- 期望：前两条落到正确主会话/项目会话；登录过期的目标在登录后仍落到目标会话；不存在/不可用目标落到主会话并显示 `目标会话不可用，已打开主会话。`；重复刷新不重复跳转；不会打开非目标会话。

### T9 · APK 构建、覆盖安装与兼容

- 前置：P3 overlay/构建脚本完成；仓库外 keystore（所有者保管）；JDK 17/Android SDK 与 Bubblewrap 环境；旧版生产 APK 可用。
- 步骤：
  1. 用 `deploy/android-twa/build.sh` 重建预发/生产 APK（正常与重复执行两次 overlay，检查幂等）；检查 `aapt dump badging` 的包名/minSdk/targetSdk/versionName（需高于旧版，例如 `0.2.0`/versionCode `2`）、`apksigner verify` 指纹、`assetlinks.json` 仍匹配；预发包图标/启动/主题/导航色应为红色（`#b3261e` + `/icons/icon-512-staging.png`），生产维持绿色（`#f3f5f1` + `/icons/icon-512.png`）。
  2. 在已安装旧版的设备上覆盖安装新版；检查旧版登录态/工作台入口。
  3. 检查生成的 Manifest 含权限、Application、Service（`specialUse`）、PairingActivity（exported；intent-filter），`enableNotifications=false` 未被改成 Web Push。
  4. 不重装 APK 更新一次 Web 静态资源/客户端插件，确认重开 App 看到新版本；安装旧版 APK 验证页面功能可用。
- 期望：APK 签名/包名指纹不变、覆盖安装成功；Manifest 与 overlay 契约一致；Web 更新免重装；旧版 APK 无通知但不崩溃。

### T10 · 既有功能回归

- 前置：新 APK + 本地或预发 Moss 服务；v34 已完成的功能基线。
- 步骤：在 TWA 内完成 GT 登录、主会话调度（plan/execute）、项目/会话打开、对话流式、文件上传/预览、审批/提问、活跃视图、会话详情、关闭/切换/退出登录；在无法安装真机的环境用 Web 测试与既有 `mvn verify` 回归替代部分路径并如实记录。
- 期望：既有功能不回归；登录/登出/切换账号后通知状态正确（旧账号不再收到）；无崩溃/ANR。

### T11 · 小米/OPPO/华为/vivo/iQOO 真机 OEM 走查

- 前置：至少一台小米、一台 OPPO、一台华为、一台 vivo/iQOO Android 设备（不同 Android 版本，含 Android 13+）；预发/生产新版 APK；Moss 服务可访问。
- 步骤：
  1. 按设置页省电说明或系统路径将 Moss 加入电池/自启动白名单（vivo/iQOO 需在后台耗电管理选择「允许后台耗电」，并开启系统通知的熄屏/锁屏/悬浮通知与声音/振动）；开启通知。
  2. 锁屏/切后台触发主会话/项目会话完成，记录通知是否到达、时间与点击跳转。
  3. 从最近任务划掉 App / 系统低内存杀进程后触发完成，记录是否到达；重新打开 App 检查恢复服务与 `重新开启通知服务` 状态；记录设备型号、系统版本、白名单设置与结果。
  4. 重启设备；确认未打开 App 前不会开机自动拉起服务（已知边界）；首次打开 App 后检查前台服务与常驻通知恢复、状态回到 `已开启`，再触发一次完成验证通知到达。
- 期望：已配置白名单且前台服务存活时，锁屏/后台通知与点击跳转通过；强停/深度清理导致未到达时如实记录为已知边界（不写成通过）；缺某品牌设备时该项结果写「未执行」并注明原因，不冒充通过。

### T12 · 文档、迁移与自动检查

- 前置：实现完成、文档更新完成；本地 JDK 25/Maven 3.9+、Node、Docker/Testcontainers 环境可用。
- 步骤：
  1. `python3 scripts/check_docs.py`；`git diff --check`。
  2. `node --test web/test/*.test.mjs`。
  3. `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock mvn -B -f core/pom.xml verify`（含 `V12` 迁移、`PostgresMigrationTest`、`StoreContractTest` 的 notification 契约方法、`MemoryStoreContractTest`、`PostgresStoreContractTest`、Control/Portal 测试）。
  4. 检查 ADR 0036、`docs/architecture/overview.md`/`code-map.md`、`deploy/android-twa/README.md` 与实际行为一致；扫描仓库无 keystore/密钥/token/配对码明文；抽查通知结构化日志含配对/解绑、连接/断开、入队（devices/pending/skipped）、发送/排队、ACK，且不含 token/code/正文。
  5. code-audit（`skmr skill invoke lijinzhao/code-audit`）五路审计，发现修复后重跑。
- 期望：各命令退出 0；迁移在 PG 测试通过；文档无失效链接且事实一致；审计无 blocker/high；所有真机项在结果中记录通过/失败/未执行与证据路径。

## 环境与数据

- **Web/Node 测试**：仓库根 `node --test web/test/*.test.mjs`；新增客户端/插件/同步测试用 fake fetch/ctx，不需要真实网络。
- **Java/PG 测试**：`DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock mvn -B -f core/pom.xml verify`（Postgres 16/Testcontainers；本地无 Docker 时按 profile 如实记录）；内存 store 与 PG store 共用契约测试；Clock 可控测试 24h 保留/重连宽限/配对过期。
- **本地/真机联调**：用现有 `MossWeb`/Portal 本地内存或 PG 启动；Web 测试账号登录后设置页预生成配对码；Android 真机使用同一局域网 HTTPS 或预发域名；测试 APK 用仓库外 keystore 签名（keystore/密码不写入仓库、不打印）。
- **测试数据**：临时 Principal/设备/项目/会话；测试后解绑设备并清理测试 token；PG 测试由 Testcontainers 隔离；生产/预发走查使用测试项目并记录 task/session id，不把真实 token/cookie/keystore 写入证据。
- **真机清单**：Android 13+ 手机至少一台（权限对话框/通知渠道）；小米/OPPO/华为/vivo 各一台（T11）；旧版 APK 与新版 APK 同设备覆盖安装（T9）。

## 结果

> 验证时间：2026-12-16（本地工作区 + 预发部署 + 预发红色 APK 构建与 Android 15 模拟器安装/启动）；2026-12-23（vivo V2337A / Android 17 真机 + 预发 APK 安装、配对、前后台/锁屏通知与点击验证；证据 `evidence/staging-real-device-2026-12-23.txt`）。真机/OEM 未执行项如实标注。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过（自动） | `mvn -B -f core/pom.xml verify`：`NotificationServiceTest` 6 项、`MossWebControlTest.turnCompletionCreatesNotificationsAndSkipsChildReportsFailuresAndArchived` 通过；摘要/标题/截断与投递行断言通过 |
| T2 | 通过（自动） | `MossWebControlTest.turnCompletionSkipsWaitingInputAndOpenAttention`、`turnCompletionCreatesNotificationsAndSkipsChildReportsFailuresAndArchived` 与 `NotificationServiceTest` 通过；`mvn verify` 全绿 |
| T3 | 通过（自动） | `node --test web/test/*.test.mjs`（345 pass）含 `moss-runtime-plugin.test.mjs` CHILD_REPORT/dispose 用例；`NotificationServiceTest` 幂等/去重、`NotificationApiTest.pendingNotificationsReplayOnStreamAndAckClearsThem` 通过 |
| T4 | 部分通过（自动 + vivo 真机主会话） | 服务端自动契约：`NotificationServiceTest`（前台 `SKIPPED/FOREGROUND`、测试通知不受抑制、离线 `E_DEVICE_OFFLINE`）与 `NotificationApiTest.testNotificationRequiresOnlineDeviceAndPresenceUpdatesForegroundState` 通过；2026-12-23 vivo V2337A / Android 17 + 预发 0.2.0 真机（配置后台耗电管理→允许后台耗电、通知设置→熄屏/锁屏/悬浮通知与声音/振动）：配置后切后台进程不冻结（`cgroup.freeze=0`）、SSE 保持连接；真实主会话前台完成 `ntf_ae5343bce26b` 投递 `SKIPPED/FOREGROUND` 且不弹通知；后台完成 `ntf_d540da71f81e`、`ntf_37c166e4e9f3` 1 秒内送达并 ACK、桌面顶部弹出横幅；锁屏完成 `ntf_34fa4ab96dbe` 送达并 ACK、锁屏显示通知卡片；证据 `evidence/staging-real-device-2026-12-23.txt`。未执行：项目会话真机通知、主/项目各重复 3 次、锁屏界面直接点击 |
| T5 | 通过（自动） | `NotificationServiceTest` 24h 保留/重连/跨 Principal；`StoreContractTest`（`MemoryStoreContractTest` 15、`PostgresStoreContractTest` 15，含 `PostgresMigrationTest` 6）通过；`NotificationApiTest` SSE 补发/ACK 通过 |
| T6 | 部分通过（模拟器 + vivo 真机） | 自动：`moss-notifications-client.test.mjs` 15 项（状态/文案/设备独立加载/关闭确认/解绑行内错误）与 `android-twa-overlay.test.mjs` 4 项通过；Android 15 模拟器安装预发 APK 后 `mossnotify://notifications/permission` 成功拉起系统权限对话框（`GrantPermissionsActivity`）；vivo 真机完成配对（`dev_d5aa5dfa4bdf`）、通知权限授予、常驻通知「Moss 后台通知运行中」可见、`发送测试通知` 成功送达并 ACK（16:49:45，`ntf_3ce14432ef82`）；系统通知设置开启悬浮/锁屏/熄屏与声音振动。未执行：权限先拒绝→`权限未授权`→重新授权流程、点击常驻通知打开 App、测试通知成功提示与点击打开主会话、关闭本机通知、解绑设备、撤销通知权限后重授、设备重启恢复 |
| T7 | 通过（自动） | `NotificationApiTest` 6 项（鉴权、Origin、cookie `Path=/` 登出解绑、跨 Principal、DENIED 重试、`X-Moss-Pairing-Code` 校验 403/Set-Cookie、设备 Bearer/ACK/解绑）、`NotificationApiControllerTest` 1 项、`NotificationServiceTest.pairingRejectsExpiredAndReusedCodesAndAllowsDeniedRetry` 内 claim 校验断言、`moss-notifications-client.test.mjs` 独立 claim/第二浏览器不可冒领用例与 `StoreContractTest.notificationPairingIsAtomicUnderConcurrency`（内存+PG 各通过）通过；日志无 token/code/正文断言按代码审查 |
| T8 | 部分通过（自动 + vivo 真机主会话通知中心点击） | 自动：`moss-workbench-client.test.mjs` 46 项（含 v35 主/项目/缺失/归档会话/归档项目/15s 回退）、`PortalPagesTest` 39 项、`NotificationApiTest.openRoutePreservesSessionThroughLoginAndLogoutUnbindsDevice`（含未登录 `/?moss_open_session=` 经 `MossLoginRedirects.beginLogin` 保存目标）、`PortalPagesTest`（root/enter 保留查询、entry 隐藏字段、proxy error 保留目标）、`ProxyControllerErrorRedirectTest`、`MossAuthenticationFailureHandlerTest` 与 `MossAuthenticationSuccessHandlerTest` 8 项通过；vivo 真机在通知中心点击 `主会话已完成` 后 `topResumedActivity` 为 Edge TWA（`TranslucentCustomTabActivity`）并显示主会话页面；未执行：项目会话通知点击、冷启动点击、锁屏直接点击（vivo 先进入解锁流程，待人工复测）、登录过期后目标保留、不存在/归档会话回退 |
| T9 | 部分通过（预发 APK + 模拟器） | 预发已部署（run `49815930133`）；`android-twa-overlay.test.mjs` 4 项通过；`build.sh` 两次幂等构建通过，APK `0.2.0`/`2`、minSdk 24/targetSdk 36、签名指纹与 assetlinks 匹配、红色 `#b3261e` 配色与红底白 M 图标；Android 15 模拟器安装/启动并跳到 GT 登录；证据 `evidence/staging-apk-2026-12-16.txt`。未执行：旧版 APK 覆盖安装、生产 APK 重建、真机 TWA 回归 |
| T10 | 部分通过（自动 + 模拟器 + vivo 真机冒烟） | 自动回归：`mvn -B -f core/pom.xml verify` BUILD SUCCESS（Portal 131 项、Harness PG/内存契约/迁移全绿）与 Node 345 项全绿；模拟器 TWA 启动到登录页；vivo 真机预发 TWA 打开主会话、发送消息接收回复、通知中心点击返回主会话通过；完整 TWA 主工作流回归（文件/审批/活跃视图/切换账号等）未执行 |
| T11 | 未执行（小米/OPPO/华为）；vivo 附加走查部分通过 | 小米/OPPO/华为真机暂缺，重启恢复步骤已写入用例，不冒充通过；vivo V2337A / Android 17 附加走查完成后台耗电白名单、锁屏/后台通知送达与解锁后在通知中心点击，见 T4 与 `evidence/staging-real-device-2026-12-23.txt`；锁屏直接点击待人工复测 |
| T12 | 通过 | `python3 scripts/check_docs.py` 通过；`git diff --check` 通过；`node --test web/test/*.test.mjs` 345 pass；`mvn -B -f core/pom.xml verify` BUILD SUCCESS（Portal 131 项、Harness 331 项含 PG Testcontainers 契约/迁移）；2026-12-16 code-audit 五路第 1–3 轮复核无剩余 blocker/high，发现项已修复并回归（claim/登录目标保留/刷新竞态/等待输入作用域、overlay 默认 Application 与 Builder 编译等）；2026-12-23 对增量 `5adc529..6bbd9b0` 做五路循环审计第 1–2 轮，第 1 轮确认项全部修复（重连竞态/单调时钟、build.sh 生成工程字段校验、预览/证据/状态/超时文档同步），第 2 轮无 blocker/high，剩余中低项已修复并通过上述检查与 `build.sh` 重建校验（按 R13 不触发第 3 轮） |

## 已知问题

- 真机验证已完成 vivo V2337A / Android 17 主会话链路（前后台/锁屏/点击），但仍未执行：项目会话真机通知、主/项目各重复 3 次、锁屏直接点击、关闭本机通知/解绑/撤销权限、设备重启恢复、旧版 APK 覆盖安装、生产 APK 重建、完整 TWA 回归与小米/OPPO/华为真机走查；不得把自动或模拟器结果当作真机通过。
- vivo 后台断连根因已定位：系统默认「后台耗电管理 → 智能控制」在切后台数秒后冻结 App 进程并断开 SSE；前台服务 wake/Wi-Fi 锁与网络回调重连已加固，但真机必须设为「允许后台耗电」，并在系统通知设置开启「熄屏/锁屏/悬浮通知」与声音/振动，否则后台不弹或只静默展示。APK SHA-256 `7ce91c86…f09e9` 已在该配置下真机复测通过（主会话）；2026-12-23 增量审计修复重连竞态与等待时钟后重建为 `c27da008…4d4e`，未重复完整真机走查。
- 同一 Principal 下存在旧的离线设备记录 `dev_6d77cce3f736`（同名 vivo V2337A），会持续排队 `OFFLINE` 事件；可在设置页解绑或后续清理。
- 预发 APK 构建于 `/Users/lijinzhao/Developer/moss-v35-app-notifications/deploy/android-twa/build/staging/app-release-signed.apk`（`build/` 不入库）；预发前端登录跳到 GT 登录页，需要可用 Moss 账号继续配对/通知走查。
- 旧版 APK（v23，无 v35 壳能力）无法通过前端能力探测与新版区分：设置页仍显示可开启，但拉起配对会失败；文档已说明需升级最新 APK，未声称旧版进入「不支持」态。
- 预发壳已改为红色图标/主题（`#b3261e`），线上保持绿色（`#f3f5f1`）；预发 `build/staging/twa-manifest.json` 与生成工程已按 `build.sh` 校验，线上生产 APK 需按 README 用生产 target 重建。
