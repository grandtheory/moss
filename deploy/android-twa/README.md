# Moss TWA（Android 壳）

把部署在 HTTPS 上的 Moss 移动 Web（v22）包成可侧载的 Android APK。壳提供“安装、图标、全屏、Chrome 内核”，界面与工作流仍由 Web 提供；v35 起壳内还有原生通知前台服务（`NotificationRelayService`），不依赖 Google Play 服务/FCM 或厂商推送 SDK。

## 目标

| target | 包名 | 应用名（name = launcherName） | start_url |
|---|---|---|---|
| `production` | `cn.grandtheory.moss` | Moss | `https://moss.skillmasterai.com/` |
| `staging` | `cn.grandtheory.moss.staging` | Moss 预发 | `https://moss-preview.staging.skillmasterai.com/`（必须 443 可达；TWA host 不能带端口，8443 只适合浏览器/curl） |

两个包可以同时安装、互不覆盖。预发包除包名/域名外，壳的图标与启动/主题/导航色使用**红色**（`#b3261e`）与线上绿色区分；`build.sh` 会校验这一差异。

## 前置

- Node.js 18+（`npx` 可运行）。
- JDK 17（Bubblewrap 也提供自动下载到 `~/.bubblewrap` 的选项）。
- Python 3（`build.sh` 用它对 `twa-manifest.json` 做只读校验）。
- Android SDK / `adb`（Bubblewrap 首次可自动下载；也可用 `npx --yes @bubblewrap/cli@1.28.1 updateConfig --androidSdkPath ...` 指定）。
- 一把**仓库外**的签名 keystore 与别名，由所有者保管；没有就先按下面「生成签名密钥」创建。
- 目标域名已经部署 v22，且 `https://<domain>/manifest.webmanifest` 可访问。

## 生成签名密钥（所有者一次）

```bash
export MOSS_TWA_KEYSTORE_PASSWORD=...   # 只从环境/交互输入，不要写进仓库
export MOSS_TWA_KEY_PASSWORD="$MOSS_TWA_KEYSTORE_PASSWORD"  # PKCS12 下 key 密码会被忽略，必须与 store 相同
keytool -genkeypair \
  -keystore /absolute/private/path/moss-twa.keystore \
  -alias moss -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass:env MOSS_TWA_KEYSTORE_PASSWORD \
  -keypass:env MOSS_TWA_KEY_PASSWORD \
  -dname "CN=Moss, O=Grand Theory"
```

keystore 和密码只放仓库外；备份 keystore，丢了就无法覆盖升级已安装的包。

## 一次性初始化（每个 target 一次）

Bubblewrap 的 `init` 是交互式的；生成物（Android 工程）不提交到仓库。

```bash
cd deploy/android-twa
npx --yes @bubblewrap/cli@1.28.1 doctor

# 预发
npx --yes @bubblewrap/cli@1.28.1 init \
  --manifest https://moss-preview.staging.skillmasterai.com/manifest.webmanifest \
  --directory build/staging

# 生产
npx --yes @bubblewrap/cli@1.28.1 init \
  --manifest https://moss.skillmasterai.com/manifest.webmanifest \
  --directory build/production
```

回答要点（[`twa-manifest.template.json`](twa-manifest.template.json) 是生产答案参考，[`twa-manifest.staging.template.json`](twa-manifest.staging.template.json) 是预发答案参考；模板不被 `build.sh` 消费）：

- Package ID：预发 `cn.grandtheory.moss.staging`；生产 `cn.grandtheory.moss`
- App name = Launcher name：预发 `Moss 预发`；生产 `Moss`
- Start URL：`/`
- Display：`standalone`；Orientation：`portrait`
- Theme / background / navigation：预发 `#b3261e`（红色，含 dark/divider）；生产 `#f3f5f1`
- Icon：预发 `/icons/icon-512-staging.png`（红底白 M）；生产 `/icons/icon-512.png`
- Signing key：选择**已有的 keystore**，填别名；不要让 Bubblewrap 生成新密钥
- Notifications：关（`enableNotifications` 保持 `false`；v35 的通知由壳内原生前台服务与 Portal SSE 提供，不使用 Chrome Web Push / Notification Delegation）

Bubblewrap 交互式 `init` 只询问部分字段；初始化后请按对应模板核对 `build/<target>/twa-manifest.json` 的 `themeColor*`、`navigation*`、`backgroundColor`、`iconUrl`、`enableNotifications` 与版本号；如与模板不一致，修改后用
`cd build/<target> && npx --yes @bubblewrap/cli@1.28.1 update --skipVersionUpgrade --manifest twa-manifest.json --directory .`
重新生成工程。

初始化完成后，`build/<target>/twa-manifest.json` 与生成的 `app/build.gradle` 应能通过 `build.sh` 的包名/host/`startUrl=/`/目标配色与图标/`enableNotifications=false` 及生成工程 `applicationId`/`hostName`/`launchUrl`/`webManifestUrl` 校验（预发必须红色 + `/icons/icon-512-staging.png`，生产必须 `#f3f5f1` + `/icons/icon-512.png`）。`build.sh` 会在调用 Bubblewrap 前执行 `apply-overlay.py`，把 `overlay/` 下的 Java/资源与 Manifest 权限/组件注入生成工程；脚本幂等，重复构建不会重复添加，Manifest 锚点缺失或已有其它自定义 Application 类时会失败退出（Bubblewrap 默认的 `Application` / `<packageId>.Application` 会被接受并替换为 `MossNotificationApplication`；不支持在生成工程里自定义 `Application.java`）。

## 构建签名 APK

```bash
export MOSS_TWA_TARGET=staging
export MOSS_TWA_START_URL=https://moss-preview.staging.skillmasterai.com/
export MOSS_TWA_KEYSTORE=/absolute/private/path/moss-twa.keystore
export MOSS_TWA_KEY_ALIAS=moss
export MOSS_TWA_KEYSTORE_PASSWORD=...   # 两个密码要么都设，要么都不设（Bubblewrap 交互）
export MOSS_TWA_KEY_PASSWORD="$MOSS_TWA_KEYSTORE_PASSWORD"  # 只设 key 密码会失败；PKCS12 下与 store 相同

./build.sh
```

版本号在 `init` 时写入工程；`build/<target>/twa-manifest.json` 的 `appVersion`/`appVersionCode` 要高于已安装旧版（v35 起建议 `0.2.0` / `2`，模板 `twa-manifest.template.json` 已同步）。升级用
`cd build/<target> && npx --yes @bubblewrap/cli@1.28.1 update --appVersionName 0.2.0 --appVersionCode 2`
（或重新 init），`build.sh` 不改写版本号。
产物：`build/<target>/app-release-signed.apk`（Bubblewrap 同时生成 AAB，本单元不用于上架）。
`build/` 已被 gitignore。

## 会话完成通知（v35）

- 壳内新增 `cn.grandtheory.moss.notifications` 原生组件：`MossNotificationApplication`、`NotificationPairingActivity`、`NotificationRelayService`、`NotificationStorage`、`NotificationApiClient`、`SseStreamClient`、`NotificationTargets`。
- 权限与组件：`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`WAKE_LOCK`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`；Service 使用 `foregroundServiceType="specialUse"`、`stopWithTask=false` 并声明 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`；`NotificationPairingActivity` `exported=true`，接收 `mossnotify://notifications/{pair,permission,settings,resume}`。
- 后台保活：前台服务运行期间持有 `PARTIAL_WAKE_LOCK` 与 Wi-Fi 高性能/低延迟锁，注册默认网络回调在可用/丢失时立即重连，SSE 读超时 35s（服务端 15s 心跳）；通知展示成功后才记入已见集合并 ACK，避免展示异常时事件被误确认。
- 通知渠道：`会话完成`（高重要性、顶部弹出、锁屏公开，标题与摘要按 v35 界面文案）与 `后台通知`（低重要性、无声无振动、常驻不可清除）。前台服务存活时保持一条“Moss 后台通知运行中”。
- 使用：在 Moss Web 设置 →「通知」点「开启本机通知」，按系统提示允许通知权限并绑定设备；状态变「已开启」后切后台/锁屏即可收到主会话或项目会话完成通知，点击回到对应会话。关闭本机通知/解绑设备/退出登录会撤销凭证并停止服务。
- 凭证：配对码与设备 token 只存服务端 SHA-256；手机端凭证用 Android Keystore AES/GCM 加密保存在私有 SharedPreferences，不写日志。
- 兼容：同一包名/签名可覆盖安装旧版；`minSdk 24` 不变；不新增 Gradle 依赖。Web 端更新后旧版 APK 仍可用（只是没有通知）。
- 边界：Android 系统可能限制后台；用户强制停止 App、撤销通知权限、关闭渠道或 OEM 深度清理后不保证必达。Android 14+ 使用 `specialUse` 前台服务避开 `dataSync` 6 小时限制；小米/OPPO/华为需在系统设置里允许自启动/后台运行（设置页「收不到通知？查看省电设置」有路径）。**vivo / iQOO** 真机验证（2026-12-23，Android 17）确认：默认「后台耗电管理 → 智能控制」会在切后台数秒后冻结 App 进程并断开 SSE；须设为「允许后台耗电」，并在系统通知设置中开启「熄屏通知 / 锁屏通知 / 悬浮通知」（以及声音/振动），否则后台不弹或仅静默显示。设备重启后首次打开 App 会恢复通知服务（不做开机自启）。

## 指纹与 assetlinks

```bash
./fingerprint.sh "$MOSS_TWA_KEYSTORE" "$MOSS_TWA_KEY_ALIAS"
# 或从 APK：
./fingerprint.sh --apk build/staging/app-release-signed.apk
```

把包名与指纹写进该环境的私有部署配置。部署工作流会从 GitHub Environment 变量渲染这两个键（不要手改主机上的 `portal.env`，预发是 `instance.env`；下次部署会覆盖）：

| 环境 | 包名变量 | 指纹变量 |
|---|---|---|
| 预发 | `STAGING_ANDROID_PACKAGE_NAME` | `STAGING_ANDROID_SHA256_FINGERPRINTS` |
| 生产 | `PROD_ANDROID_PACKAGE_NAME` | `PROD_ANDROID_SHA256_FINGERPRINTS` |

渲染后 portal 读到的是 `MOSS_PORTAL_ANDROID_PACKAGE_NAME` / `MOSS_PORTAL_ANDROID_SHA256_FINGERPRINTS`（`application.yml` 里的 `moss.portal.android.*`）。

重新部署 portal 后确认（浏览器直接打开也应 200）：

```bash
curl -i https://moss-preview.staging.skillmasterai.com/.well-known/assetlinks.json
curl -i https://moss.skillmasterai.com/.well-known/assetlinks.json
```

未配置时该路径返回 404（公开仓默认），这是预期；配置后才返回 200 JSON。

## 侧载

```bash
adb install -r build/staging/app-release-signed.apk
# 或把 APK 发给有权限的人，在手机上允许“安装未知来源应用”
```

应用列表出现“Moss 预发”/“Moss”。启动后走 GT 登录；离开 Moss 域去 GT 登录时会短暂出现地址栏，回跳后恢复全屏。

## 排障

| 现象 | 先查 |
|---|---|
| 启动后有地址栏 | assetlinks 是否 200（浏览器直接打开也应 200）；包名/指纹是否与当前 APK 一致；host 是否与 start_url 同域；证书是否被重新签名 |
| 打开是白屏/登录失败 | 目标域名是否部署了 v22；GT OIDC redirect URI 是否允许该域名；手机是否能访问该域名 |
| 设备没有可用的 Chromium TWA 宿主（Chrome / Edge）/ 被禁用 | TWA 需要 Chromium 内核宿主（本机真机使用 Microsoft Edge）；安装/启用 Chrome 或 Edge 后重试，或确认 Bubblewrap 的 fallback 设置 |
| 域名与 APK 不一致 | `build.sh` 会校验 `twa-manifest.json` 的包名、host、`startUrl=/` 与 `MOSS_TWA_START_URL`；不一致就重新 init 对应 target |
| 无法安装/覆盖 | 两个 target 包名不同，可共存；同包名不同签名不能覆盖，先卸载旧包（会丢应用数据） |
| 通知不弹 | 先在网页「设置 → 通知」确认状态为「已开启」并权限已授；检查是否已绑定本机设备；在系统设置允许 Moss 通知、自启动/后台运行（见 v35 省电说明）；被强停/深度省电后重新打开 App 或点「重新开启通知服务」；`enableNotifications=false` 仍是预期（通知走原生前台服务，不走 Web Push） |
| 设置页显示「不支持」或无法拉起配对 | 普通浏览器（非 TWA standalone）或 portal 未配置 `moss.portal.android.package-name` 会显示「不支持」；旧版 APK 无 v35 壳能力（设置页仍显示可开启，但拉起配对会失败），请重装最新 APK 并确认该环境变量已设置 |
| 构建提示缺 JDK/SDK | 跑一次 `npx --yes @bubblewrap/cli@1.28.1 doctor`，让 Bubblewrap 下载或 `updateConfig` 指向已有路径 |

## 安全

- keystore、密码、Cookie、Token 一律不进仓库；不贴进 PR/issue。
- Bubblewrap 在签名时会把密码作为 `apksigner`/`jarsigner` 的参数传给子进程，构建机上 `ps` 可见；构建机应是单用户/受信环境。
- 只把 APK 发给有 Moss 权限的人；不做公开下载站。
- 换密钥/未来上架 Play 时，把新指纹追加到 `sha256-fingerprints`，不要立刻删旧指纹。Play App Signing 的指纹从 Play Console → Setup → App integrity → App signing 页面获取。

## 许可

- Bubblewrap CLI 是 Apache-2.0，只用于构建，不随 APK 分发。
- 生成的 TWA APK 会打包 AndroidX Browser Helper 等 Maven 依赖（Apache-2.0 等）；完整清单见生成工程 `app/build.gradle`/依赖元数据。分发 APK 时保留该工程的依赖许可信息。
- Moss 自身代码与 vendored `dsh-web-mobile` 的许可见仓库根 `NOTICE`。
