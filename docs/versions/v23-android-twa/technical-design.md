# v23 Android TWA 壳 · 技术设计

## 架构

```text
Android 手机
  └─ Moss APK（TWA，包名 cn.grandtheory.moss[.staging]）
        │  Chrome 内核，加载已验证域
        ▼
Moss Portal（HTTPS）
  ├─ /.well-known/assetlinks.json   包名 + 签名指纹（公开）
  ├─ /manifest.webmanifest           v22 已有
  └─ / → GT OIDC → 工作台
        │
        ▼
每 Principal 的 DSH Host（v22 已有）
```

- 壳只负责“安装、图标、全屏、Chrome 内核”，界面与工作流完全复用 v22；不打包静态资源，不引入第二套前端。
- TWA 与 Chrome 共用一个浏览器内核和 Cookie 存储（不是 WebView）；GT 登录域不是已验证域，跳转时 Chrome 显示 Custom Tab 地址栏，回到 Moss 验证域后恢复全屏——这是预期行为。
- Digital Asset Links 是壳与域名的唯一绑定：包名或签名指纹不匹配时，Chrome 回退 Custom Tab（带地址栏），不会白屏。
- 一个 APK 只有一个 `start_url`；预发与生产用**两个包名**共存：生产 `cn.grandtheory.moss` → 生产域名，预发 `cn.grandtheory.moss.staging` → 预发域名。两个 APK 可同时安装，互不覆盖。
- 网页更新即时生效：壳不缓存业务资源；重建 APK 只在包名/图标/启动 URL/签名等壳配置变化时发生。

## 数据模型

本单元没有数据库、表或迁移变更。

- **assetlinks 配置**（部署配置，不是表）：
  - `moss.portal.android.package-name` ← `MOSS_PORTAL_ANDROID_PACKAGE_NAME`：当前环境要声明的包名。
  - `moss.portal.android.sha256-fingerprints` ← `MOSS_PORTAL_ANDROID_SHA256_FINGERPRINTS`：逗号分隔的签名证书 SHA-256，支持同时登记“当前侧载密钥 + 未来 Play App Signing 密钥”。
  - 两个值都来自私有部署配置；`application.yml` 只做环境变量映射，公开仓不含指纹。
- **TWA 构建参数**（构建时环境变量，见接口）：目标环境、start URL、keystore 路径与别名。包名/应用名/版本在一次性 `init` 时确定，`build.sh` 只校验不重写。
- **签名 keystore**：所有者保管，不进仓库；仓库只保存生成/登记指纹的脚本与说明。

## 接口

### Portal：Digital Asset Links

| 方法 | 路径 | 响应 | 认证 |
|---|---|---|---|
| GET | `/.well-known/assetlinks.json` | 已配置时 `200 application/json`；未配置时 `404` | 公开 |

只开放这一个精确路径；子路径不属于契约。

响应体（Google 要求的 statement 数组）：

```json
[{
  "relation": ["delegate_permission/common.handle_all_urls"],
  "target": {
    "namespace": "android_app",
    "package_name": "cn.grandtheory.moss",
    "sha256_cert_fingerprints": ["AA:BB:..."]
  }
}]
```

实现位置：

- `core/portal/src/main/java/.../PortalAssetsController.java` 新增 `assetLinks()`：
  - 读取 `moss.portal.android.package-name` 与 `moss.portal.android.sha256-fingerprints`；
  - 任一为空 → `404`，不输出空 statement（空数组会让 Chrome 校验失败且难排查）；
  - 包名按 `[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+` 校验，指纹按 `(?i)[0-9a-f]{2}(:[0-9a-f]{2}){31}` 校验，防止配置注入非法 JSON；非法值抛 `IllegalStateException`，由容器映射为 500（配置错误要暴露，不伪装成 404；测试断言异常）；
  - `Cache-Control: public, max-age=300`，与 manifest 一致；
  - 不限制 `Accept`（响应里显式设 `application/json`），浏览器直接打开也能拿到 200。
- `core/portal/.../WorkbenchForwardController.java` · `isMossPath` 加入 `/.well-known/assetlinks.json`，避免 `/**` 兜底把它转给 DSH。
- `core/portal/.../MossSecurityConfig.java`：
  - `isDshRequest` 加入同一路径（视为 Moss 自有路径，不走 DSH 转发）；
  - `permitAll` 加入 `/.well-known/assetlinks.json`（未登录可读）。
- `core/portal/src/test/java/.../PortalPagesTest.java` + `PortalAssetsControllerTest.java` + `PortalAssetsUnconfiguredTest.java`：
  - 配置了包名与指纹时：`GET` 返回 200、content-type 兼容 `application/json`、`Cache-Control` 含 `max-age=300`、JSON 含包名与指纹；
  - 未配置时 404：`PortalAssetsUnconfiguredTest` 用完整 Spring 上下文验证 `application.yml` 空占位 → 404；standalone 类也有一条 404；
  - 带查询参数仍返回同一份内容；`Accept: text/html` 仍返回 200；未登录可访问；
  - 非法包名/指纹由 `PortalAssetsControllerTest` 断言抛 `IllegalStateException`。

### TWA 构建接口

`deploy/android-twa/` 只保存模板与脚本，生成物不入库（生成物是重出的）：

```text
deploy/android-twa/
  README.md                 构建、侧载、指纹登记、排障、随包许可
  twa-manifest.template.json  一次性 init 的答案参考（不被 build.sh 消费）
  build.sh                  校验 target/工程 → bubblewrap build
  fingerprint.sh            从 keystore 或 APK 打印 SHA-256（供 assetlinks 配置）
  .gitignore                忽略 build/
```

Bubblewrap 的 `init` 是交互式的，每个 target 只做一次（README 给出包名/应用名/域名/图标/签名密钥的答案）；生成目录 `build/` 不入库。`build.sh` 只构建已初始化的工程，并校验包名、host、`startUrl=/`，避免拿错工程出包；它不改写 `twa-manifest.json`，避免触发 Bubblewrap 的 checksum/版本升级交互。环境变量：

| 变量 | 必填 | 含义 |
|---|---|---|
| `MOSS_TWA_TARGET` | 是 | `staging` 或 `production`，决定包名与 `build/<target>` 目录 |
| `MOSS_TWA_START_URL` | 是 | 目标域名的 `https://.../`；校验 host 与 init 工程一致（不能带端口） |
| `MOSS_TWA_KEYSTORE` | 是 | keystore 绝对路径（不进仓库） |
| `MOSS_TWA_KEY_ALIAS` | 是 | 签名别名 |
| `MOSS_TWA_KEYSTORE_PASSWORD` / `MOSS_TWA_KEY_PASSWORD` | 否 | 两者要么都不设（Bubblewrap 交互询问），要么都设；只设 key 密码会失败，key 可省略并默认取 store |

目标映射：

| 目标 | 包名 | 应用名（name=launcherName） | start_url | assetlinks 所在域 |
|---|---|---|---|---|
| `production` | `cn.grandtheory.moss` | Moss | `https://moss.skillmasterai.com/` | `moss.skillmasterai.com` |
| `staging` | `cn.grandtheory.moss.staging` | Moss 预发 | `https://moss-preview.staging.grandtheory.cn/`（TWA host 不能带端口，必须 443 可达；8443 仅浏览器/curl） | 预发 host |

- Bubblewrap 版本在 README 中钉死；首次构建可交互下载 JDK/Android SDK，CI 不跑 TWA 构建。
- `bubblewrap build` 同时产出 `app-release-signed.apk` 与 `app-release-bundle.aab`；本单元只交付 APK，AAB 留给未来上架。
- 版本号在 `init` 时写入工程；要升版本用 `bubblewrap update` 或重新 init，不在 `build.sh` 里隐式改写。

### 客户端行为

1. **登录**：`start_url` 为 Moss 根地址；未登录时 portal 走 GT OIDC。离开验证域期间显示 Custom Tab 地址栏，回跳后恢复全屏。登录态是 portal 的 `MOSS_SESSION` Cookie（默认会话 Cookie，没有 `Max-Age`）；TWA 与 Chrome 共享 Cookie，**重开应用**通常仍在，但强制停止 Chrome/重启手机/清除浏览器数据后可能需要重新登录。A2/T3 只承诺前者。登出只清 `MOSS_SESSION`，不结束 GT 会话；再进入会重走 GT OIDC，GT SSO 有效时可能无交互回来——这是预期，不要求强制显示登录页。
2. **返回键**：TWA 交给网页历史；不新增原生导航栈。
3. **安全区 / 键盘 / 方向**：沿用 v22 的 `viewport-fit=cover`、`safe-area-inset-*` 与 `dsh-web-mobile` 行为；壳按 v22 manifest 设 `orientation=portrait`，即**竖屏锁定**，不额外支持横屏。
4. **更新**：网页部署即更新；TWA 只在壳配置变化时重建。若浏览器缓存导致旧页面，重开应用或刷新即可。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| P1 | portal assetlinks 路由 + 配置 + MockMvc；TWA 模板与 `build.sh`/`fingerprint.sh`；**443 可达的那个 host** 的 APK（默认生产；预发 443 可达时同时出 staging APK） | A4、A8；该 host assetlinks 200；APK 可安装并全屏打开 |
| P2 | 真机登录与主工作流、返回键/安全区/键盘/竖屏锁定；另一个 host 的 assetlinks/APK（预发 443 不可达时，预发只做浏览器验证并在证据里记 blocked） | A1–A3、A6 |
| P3 | 分发说明、指纹登记与换密钥流程、已知问题与证据 | A5、A7 |

## 决策记录

| # | 问题 | 决定 | 状态 |
|---|---|---|---|
| Q1 | 预发/生产共存 | 双包名：`cn.grandtheory.moss`（生产）与 `cn.grandtheory.moss.staging`（预发），两个 APK 可同时安装 | 已定 |
| Q2 | 签名密钥 | 由所有者用 `keytool -genkeypair` 新生成一把侧载专用 keystore（仓库外），README 给出命令；未来上架再登记 Play App Signing 指纹 | 已定 |
| Q3 | minSdk / targetSdk | minSdk 24（Android 7）；target 用 Bubblewrap 当前默认稳定值 | 已定 |
| Q4 | assetlinks 部署 | Spring 配置渲染；部署工作流把 `MOSS_PORTAL_ANDROID_*` 写进 `portal.env`/`instance.env`，公开仓不含指纹；未配置返回 404 | 已定 |
| Q5 | start_url | 根 `/`，与 manifest `start_url` 一致 | 已定 |
| Q6 | Bubblewrap 生成物 | 模板 + 脚本入库，生成目录不入库；README 钉版本与命令 | 已定 |
| Q7 | 错指纹验证 | 用另一把 keystore 构建错指纹测试包，不改部署配置 | 已定 |
