# 0036 · Android App 完成通知：TWA 原生前台服务 + 配对设备长连接

- 状态：已接受
- 日期：2026-12-16

## 背景

v23 的 Android TWA 壳只提供安装、图标与全屏 Chrome 容器；v34 之后主会话与项目会话可在后台长时间运行，但手机锁屏或 App 退到后台时用户不知道会话是否完成，需要反复打开 App 查看侧栏活跃视图。

v35 要求在不依赖 Google Play 服务/FCM 的小米、OPPO、华为等设备上，锁屏/后台也能收到主会话或项目会话的**正常完成**通知，并支持点击回到对应会话；所有者已确认接受重建 TWA APK 与低优先级常驻通知。

可选路线：

1. 标准 Web Push（TWA `enableNotifications` + Service Worker + VAPID/FCM）：依赖 GMS/FCM，国内无 Google 环境不可靠。
2. 国内厂商推送 SDK：系统级可达，但需要按品牌接入 SDK、开发者账号与签名/包名登记，可能涉及上架资质；多品牌维护成本高。
3. 壳内原生前台服务 + 到 Portal 的认证长连接（SSE）：不依赖 GMS/厂商服务，通过一次性配对 token 订阅完成事件；受 Android 前台服务与 OEM 省电策略约束。
4. 仅 App 存活时本地通知：实现最轻，但锁屏/杀进程后不可靠，不满足已确认需求。

## 决定

采用路线 3，并把服务端、Web 设置与 Android 壳拆成独立模块：

1. **事件源**：沿用 `TURN_ENDED` 事件；`MossWebControl.workbenchEvents` 在 `deriveWorkerOutcome` 之后调用新的 `NotificationService`。`moss-runtime-plugin` 识别被 `main-report-*` 唤醒的主会话轮次，在 `TURN_ENDED` payload 写 `trigger:'CHILD_REPORT'`，Control 据此跳过主会话自动回执通知。只通知主会话/项目会话正常完成；失败/取消/待处理、DSH subagent、归档项目不通知。
2. **设备配对与鉴权**：Web（已登录 Moss 会话）创建一次性配对码，生成显式包名的 `intent://` 链接拉起壳内 `NotificationPairingActivity`；原生 Activity 请求通知权限后经 HTTPS 交换为高熵设备 token（服务端只存 SHA-256），用 Android Keystore 加密保存。Web 轮询配对状态并获得 `MOSS_NOTIFY_DEVICE` HttpOnly cookie 作为“本机设备”标识；轮询/领取 cookie 必须携带创建该配对的浏览器保存在本地的配对码（服务端校验哈希），其他浏览器/设备不能冒领本机 cookie 或伪造/读取本机配对态；同账号设备仍可按产品设计显式解绑。设备 token 只以 `Authorization: Bearer` 访问 `/portal/notifications/device/**`。
3. **长连接与补发**：壳内 `NotificationRelayService` 用 Android `foregroundServiceType="specialUse"` 前台服务维持到 Portal 的 SSE 长连接（`GET /portal/notifications/device/stream`，Bearer 鉴权，15s 心跳，见技术设计）；服务端按设备持久化未 ACK 的完成事件（至少 24 小时），重连先补发；客户端按 `eventId` 去重并在弹出后 ACK。前台服务显示低优先级常驻通知（渠道 `后台通知`）；完成通知用高优先级渠道 `会话完成`。
4. **状态与抑制**：设备状态由服务端按连接、通知权限与最近连接时间派生 `CONNECTED` / `RECONNECTING` / `OFFLINE` / `PERMISSION_DENIED`；Web 独立客户端模块 `moss-notifications-client` 在 standalone 显示模式下以 5s 心跳上报可见性，服务端对完成事件在 App 前台时标记 `SKIPPED`（测试通知不抑制）。
5. **点击跳转**：通知 `PendingIntent` 打开 `/portal/open?session=<id>`；未登录时 Portal 把目标会话存进会话属性，OIDC 登录成功后回到 `/?moss_open_session=<id>`，由 `moss-workbench-client` 调用现有 `actions.openSession`/`actions.openMain` 打开会话；找不到则回主会话并提示。会话参数不拼接任意重定向地址。
6. **存储**：新增 Flyway `V12__android_notifications.sql`（`notification_pairings`、`notification_devices`、`notification_events`、`notification_deliveries`）；PG 与内存实现均实现 `NotificationStore` 契约；无 Portal 的 `MossWeb`/CLI 投递使用 `NotificationDeliveryPort.NOOP`，存储沿用 `MossAssembly` 选择（未配置数据库时内存，配置数据库时 JDBC）。
7. **Android 壳**：不改 DSH 核心；在 `deploy/android-twa/` 增加 `apply-overlay.py` 与 `overlay/**`，在 Bubblewrap 构建前注入 Manifest 权限/Application/Service/Activity、Java 类与资源；`enableNotifications` 保持 `false`（不使用 Chrome Web Push/Notification Delegation）；保持包名、签名指纹、assetlinks 与 `minSdk 24`。

## 理由

- FCM/Web Push 在无 GMS 设备上不可靠；厂商推送需要多品牌账号/登记，且当前是侧载 APK，启动成本与不确定性更高。前台服务 + 自有长连接完全在 Moss 掌控内，不需要新增密钥或第三方服务。
- 复用 `TURN_ENDED`/ResultPack 与 Portal 同 JVM 的事实，避免在 DSH 核心或额外进程里复制会话状态。
- 设备 token 与配对码只存哈希、敏感凭证经 Keystore 加密、HTTP 与 SSE 均需显式认证；Web API 做同源 Origin + Principal 归属校验，避免多账号串号。
- 24h 待发送 + ACK + 客户端去重使短时断网/重连不丢通知；前台可见性抑制避免 App 正在使用时重复打扰；主会话自动回执抑制避免一次任务两次通知。
- 拒绝的替代方案：Web Push/FCM（无 GMS 不可用）、厂商推送 SDK（多品牌账号与登记成本、可能需上架）、仅存活本地通知（不满足后台/锁屏需求）、shell 外再装 ntfy 等第三方 App（不是 Moss App 自身通知）、直接修改/fork DSH 包（违反仓库红线）。

## 后果

- 共享面：`core/domain`、`core/application` 新增通知模型/端口/服务；`core/adapters/postgres` 新增 `V12` 与 store；`core/harness` 的 `MossAssembly`/`MossWebControl`/`MossWeb` 与内存 store；`core/portal` 的 security/config/web/通知控制器与 SSE；`web/src` 新增独立客户端插件并改 `moss-workbench-client` 深链；`deploy/android-twa` 壳 overlay 与构建；新增 ADR 0036、架构/构建文档。不新增 DSH API 工具，不改 `tool-catalog.json`。
- 需要重建并重装预发/生产 APK；旧版 APK 无通知能力但网页功能继续可用；网页更新仍无需重装。
- 行为边界：用户强制停止 App、禁用通知权限/渠道、OEM 深度省电或系统清理后不保证必达；设备重启后首次打开 App 或点击“重新开启通知服务”恢复；设置页提供小米/OPPO/华为/vivo（iQOO）电池白名单说明（vivo/iQOO 还需「允许后台耗电」并开启系统通知的熄屏/锁屏/悬浮通知与声音/振动，2026-12-23 真机验证后补充）。真正“杀进程必达”需后续单独评估厂商推送 SDK。
- 风险验证项（技术设计开放问题 Q1–Q5）：显式 intent URI 从 TWA 拉起原生 Activity、通知点击冷启动/后台落到会话、standalone presence 抑制、Bubblewrap manifest 锚点稳定性、`specialUse` 前台服务在目标 OEM/Android 版本上的保活。
- 本地开发/CLI 没有 Portal 时通知不对外推送（投递为 NOOP），存储按是否配置数据库选择内存或 PG；PG 迁移与 store 契约测试覆盖持久化语义。
