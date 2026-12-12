# Moss TWA（Android 壳）

把部署在 HTTPS 上的 Moss 移动 Web（v22）包成可侧载的 Android APK。壳只做“安装、图标、全屏、Chrome 内核”，界面与工作流仍由 Web 提供。

## 目标

| target | 包名 | 应用名（name = launcherName） | start_url |
|---|---|---|---|
| `production` | `cn.grandtheory.moss` | Moss | `https://moss.skillmasterai.com/` |
| `staging` | `cn.grandtheory.moss.staging` | Moss 预发 | `https://moss-preview.staging.grandtheory.cn/`（必须 443 可达；TWA host 不能带端口，8443 只适合浏览器/curl） |

两个包可以同时安装、互不覆盖。APK 用同一套代码，只是包名/域名不同。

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
  --manifest https://moss-preview.staging.grandtheory.cn/manifest.webmanifest \
  --directory build/staging

# 生产
npx --yes @bubblewrap/cli@1.28.1 init \
  --manifest https://moss.skillmasterai.com/manifest.webmanifest \
  --directory build/production
```

回答要点（[`twa-manifest.template.json`](twa-manifest.template.json) 只是答案参考，不被 `build.sh` 消费）：

- Package ID：预发 `cn.grandtheory.moss.staging`；生产 `cn.grandtheory.moss`
- App name = Launcher name：预发 `Moss 预发`；生产 `Moss`
- Start URL：`/`
- Display：`standalone`；Orientation：`portrait`
- Theme / background / navigation：`#f3f5f1`
- Icon：`/icons/icon-512.png`
- Signing key：选择**已有的 keystore**，填别名；不要让 Bubblewrap 生成新密钥
- Notifications：关（本单元不做推送）

初始化完成后，`build/<target>/twa-manifest.json` 应能通过 `build.sh` 的包名/host/`startUrl=/` 校验。

## 构建签名 APK

```bash
export MOSS_TWA_TARGET=staging
export MOSS_TWA_START_URL=https://moss-preview.staging.grandtheory.cn/
export MOSS_TWA_KEYSTORE=/absolute/private/path/moss-twa.keystore
export MOSS_TWA_KEY_ALIAS=moss
export MOSS_TWA_KEYSTORE_PASSWORD=...   # 两个密码要么都设，要么都不设（Bubblewrap 交互）
export MOSS_TWA_KEY_PASSWORD="$MOSS_TWA_KEYSTORE_PASSWORD"  # 只设 key 密码会失败；PKCS12 下与 store 相同

./build.sh
```

版本号在 `init` 时写入工程；要升版本用
`cd build/<target> && npx --yes @bubblewrap/cli@1.28.1 update --appVersionName ...`
（或重新 init），`build.sh` 不改写。
产物：`build/<target>/app-release-signed.apk`（Bubblewrap 同时生成 AAB，本单元不用于上架）。
`build/` 已被 gitignore。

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
curl -i https://moss-preview.staging.grandtheory.cn/.well-known/assetlinks.json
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
| 设备没有 Chrome / Chrome 被禁用 | TWA 依赖 Chrome；安装/启用 Chrome 后重试，或确认 Bubblewrap 的 fallback 设置 |
| 域名与 APK 不一致 | `build.sh` 会校验 `twa-manifest.json` 的包名、host、`startUrl=/` 与 `MOSS_TWA_START_URL`；不一致就重新 init 对应 target |
| 无法安装/覆盖 | 两个 target 包名不同，可共存；同包名不同签名不能覆盖，先卸载旧包（会丢应用数据） |
| 通知不弹 | 本单元没有推送；`enableNotifications=false` 是预期 |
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
