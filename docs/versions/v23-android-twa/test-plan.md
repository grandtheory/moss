# v23 Android TWA 壳 · 测试方案

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 安装、图标、全屏 | T1、T1b、T10 |
| A2 GT 登录与持久化 | T3 |
| A3 v22 主工作流 | T4 |
| A4 assetlinks 正确与回退 | T2、T7、T9 |
| A5 网页更新免重装 | T6 |
| A6 返回键/安全区/键盘/竖屏锁定 | T5 |
| A7 分发说明与无密钥 | T7 |
| A8 自动检查 | T8 |

## 用例

### T1 · 构建、安装与全屏启动（production）

- 前置：v22 已部署到生产 HTTPS（443 可达）；构建机满足 Node 18+、JDK 17、Python 3、Android SDK（含 build-tools 的 `aapt`/`apksigner`）与 adb；所有者提供 keystore 与别名；已按 `deploy/android-twa/README.md` 完成 `production` 的一次性 Bubblewrap `init`；配置好 `MOSS_TWA_*` 环境变量。
- 步骤：`build.sh` 以 `MOSS_TWA_TARGET=production` 生成 APK → `apksigner verify --print-certs build/production/app-release-signed.apk` 记录证书 SHA-256 → `aapt dump badging build/production/app-release-signed.apk` 确认 minSdk 24/包名/应用名 → `adb install -r build/production/app-release-signed.apk` → 从应用列表启动 → 观察首屏与地址栏。
- 期望：构建成功产出签名 APK；`aapt` 显示 minSdk 24、包名 `cn.grandtheory.moss`、启动器名“Moss”；应用列表显示“Moss”和 v22 图标；启动后无浏览器地址栏；未登录时进入 GT 登录流。

### T1b · 预发 APK（仅 staging 443 可达）

- 前置：T1 通过；v22 已部署到预发且 443 可达；完成 `staging` 的一次性 `init`。
- 步骤：`MOSS_TWA_TARGET=staging` 生成 APK → 用 `aapt` 核对包名 `cn.grandtheory.moss.staging`、启动器名“Moss 预发” → `adb install` → 启动 → 观察首屏与地址栏。
- 期望：与 T1 相同，只是包名/应用名/域名换成预发；两个 APK 可同时在应用列表。**若预发 443 不可达，本用例记 blocked（不判失败），预发只做浏览器 8443 验证并另记。**

### T2 · assetlinks 契约

- 前置：生产 portal 已配置 `MOSS_PORTAL_ANDROID_PACKAGE_NAME` 与 `MOSS_PORTAL_ANDROID_SHA256_FINGERPRINTS`（通过部署工作流写入，不手工改 host 上的 env）；预发 443 可达时同样配置；未配置 404 的反例由 `PortalAssetsControllerTest` 覆盖，不占用真实环境。
- 步骤：未登录 `curl -i https://moss.skillmasterai.com/.well-known/assetlinks.json`；预发 443 可达时请求 `https://moss-preview.staging.grandtheory.cn/.well-known/assetlinks.json`，不可达则记 blocked；带 `?v=1` 再请求一次可达 host；用浏览器 `Accept: text/html` 打开一次；跑 `PortalPagesTest`、`PortalAssetsControllerTest` 与 `PortalAssetsUnconfiguredTest`。
- 期望：生产必须 200、content-type 兼容 `application/json`、包名 `cn.grandtheory.moss`、指纹与 T1 APK 一致；预发 443 可达时同样 200 且包名 `cn.grandtheory.moss.staging`，不可达时记 blocked（不判失败）；查询参数不改变内容；浏览器打开也是 200；完整上下文的未配置 404 在 `PortalAssetsUnconfiguredTest` 断言，非法配置抛异常在 `PortalAssetsControllerTest` 断言；未登录可访问。

### T3 · GT OIDC 登录、保持与登出

- 前置：T1 的预发 APK 已安装；GT 测试账号有 Moss 角色；v22 工作台可用。
- 步骤：启动应用 → 完成 GT 登录（观察离开 Moss 域时的地址栏）→ 进入工作台 → 从最近任务划掉 Moss 后重开（不强制停止 Chrome）→ 登出 → 再启动。另记录强制停止 Chrome/重启手机后的行为。
- 期望：登录可完成；跳 GT 时短暂出现 Custom Tab 地址栏，回 Moss 后恢复全屏；划掉应用后重开仍保持登录；强制停止 Chrome/重启手机后如需重新登录，记为预期（会话 Cookie，见 TD）；登出后 Moss 会话失效，再进入会重走 GT OIDC——GT 会话仍有效时可能无交互直接回到工作台（SSO，属预期），不能据此判失败；未登录且 GT 无会话时必须先登录。

### T4 · v22 主工作流

- 前置：测试 Principal 下有 `v23 UAT <日期>` 项目、1–2 个会话、一条待处理；模型 Key 可用。
- 步骤：打开项目 → 新建会话 → 发送带工具的 prompt → 展开工具详情 → 触发一次审批/提问并处理 → 断网数秒再恢复，观察流式与重连提示 → 上传并预览一个文件 → 切换另一个会话 → 归档测试项目。
- 期望：与 v22 手机 Web 行为一致；流式、工具、审批、上传/预览、切换、归档均可用；断网时出现连接提示，恢复后会话可继续；无阻断错误。

### T5 · 系统返回、安全区、键盘、竖屏锁定

- 前置：带刘海/手势导航的 Android 真机；Chrome 已更新；键盘可用。
- 步骤：进入项目/会话 → 连续使用系统返回键/手势；旋转手机（应保持竖屏）；聚焦输入框弹键盘；滚动长列表。
- 期望：返回先走网页历史，不误退应用；刘海/底部手势区不挡按钮；键盘不遮输入；旋转时保持竖屏锁定、布局不破版、无横向滚动（与 v22 manifest `orientation=portrait` 一致）。

### T6 · 网页更新免重装

- 前置：预发可发布一次不影响契约的 Web 改动（例如文案）。
- 步骤：打开 TWA 记录当前文案 → 部署新版本 → 从最近任务划掉应用再打开（不强制停止 Chrome）→ 必要时下拉/刷新。
- 期望：不重装 APK，重开或刷新后看到新版本；壳的图标/包名不变；无需重新登录（Cookie 仍在）。强制停止 Chrome/重启手机后可能需要重新登录，不计入 A5。

### T7 · 分发说明、密钥与许可

- 前置：仓库工作区；T1 的 APK 与 keystore 在私有位置。
- 步骤：按 `deploy/android-twa/README.md` 用 `keytool` 生成仓库外 keystore → 从零走一遍 init/构建/侧载/指纹登记；`git grep` 检查 keystore/密码；核对 README「随包许可」与 Play App Signing 指纹来源；按排障表核对「Chrome 缺失/被禁用」与「域名与 APK 不一致」两支（无 Chrome 设备可跳过真机装 Chrome，只核对文档步骤可执行）。
- 期望：文档步骤可复现；仓库无 keystore、密码、生产指纹私密信息；`fingerprint.sh` 能打印与 `apksigner` 一致的 SHA-256；README 记录 AndroidX/Bubblewrap 等随包/构建依赖的许可来源，并说明 Play App Signing 指纹从 Play Console 的 App integrity 页面获取。

### T8 · 自动检查

- 前置：仓库根；Docker 可选。
- 步骤：`python3 scripts/check_docs.py`；`mvn -B -f core/pom.xml verify`；如改了 `web/**`，再跑 `node --test web/test/*.test.mjs`。TWA 构建不在 CI 跑。
- 期望：docs 退出 0；Maven BUILD SUCCESS（assetlinks 用例通过）；Docker 未启动时 PG 用例记未执行；Node 未改则注明未执行。

### T9 · 错误指纹回退

- 前置：先 `cp build/staging/app-release-signed.apk build/staging/app-release-correct.apk` 留存正确签名包；用另一把 keystore 构建同包名但指纹不匹配的测试 APK（会覆盖 `app-release-signed.apk`）。
- 步骤：卸载正确签名包（同包名不同签名不能覆盖，会丢应用数据）→ 安装错指纹包 → 启动 → 观察地址栏 → 卸载错指纹包 → 重装 `app-release-correct.apk`。
- 期望：错指纹时回退为带地址栏的 Custom Tab（或等效非全屏表现），不白屏；正确包恢复全屏；排障文档能对应。

### T10 · 预发/生产双包共存

- 前置：预发与生产 assetlinks 各自配置正确；两套 APK 用不同包名。
- 步骤：先后安装 `Moss 预发` 与 `Moss` → 检查应用列表图标/名称 → 分别启动 → 登录各自环境。
- 期望：两个应用可同时存在、互不覆盖；各自指向正确域名；Moss 会话按 host 隔离；GT SSO 会话在 IdP 域共享，登录过一个环境后另一个可能自动登录，属预期，不算串环境。预发 443 不可达时只能装生产包，本用例的共存部分记 blocked。

## 环境与数据

- **前置**：v22 已合并并部署到生产（`moss.skillmasterai.com`，443 HTTPS 且手机可达）；预发（`moss-preview.staging.grandtheory.cn`）只有 443 可达时才跑 T1b/T2 的预发分支，否则记 blocked。TWA 的 host 不能带端口，8443 回退只适合浏览器/curl，不计入 TWA 验收。
- **构建**：macOS/Linux + Node 18+ + JDK 17 + Python 3 + Android SDK/adb（Bubblewrap 首次可自动下载）；keystore 由所有者放在仓库外，通过环境变量注入。
- **真机**：Android 7+、装有 Chrome；至少一台带刘海/手势导航；准备一次断网/恢复用于流式与重连观察。
- **测试数据**：新建 `v23 UAT <日期>` 项目与 1–2 个会话、一条待处理；不改/不删所有者现有数据；结束后归档测试项目。
- **证据**：截图/录屏、`curl -i` 输出、`apksigner` 指纹输出、`adb logcat` 关键段；存 `docs/versions/v23-android-twa/evidence/` 或 PR 附件；不贴 keystore、密码、Cookie、Token。
- **清理**：卸载测试 APK（保留日常包）、归档测试项目、删除临时错指纹包。

## 结果

实现完成后填写；未执行写“未执行”，不写“应该没问题”。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 未执行（需 v22 生产部署 + 构建机 + 真机） | |
| T1b | 部分通过：预发 443 可达；构建并签名 APK 成功，包名/应用名/minSdk/指纹与 staging assetlinks 一致，所有者确认无问题；T3–T10 走查未执行 | `evidence/t1b-staging-apk.txt` |
| T2 | 部分通过：MockMvc 200/JSON/查询参数/未配置 404；真实域名 curl 未执行 | `evidence/t2-assetlinks.txt` |
| T3 | 未执行（需真机 + GT 测试账号） | |
| T4 | 未执行（需真机 + 模型 Key） | |
| T5 | 未执行（需真机） | |
| T6 | 未执行（需一个已部署的 host） | |
| T7 | 部分通过：脚本语法/模板 JSON/指纹脚本自测；已按 README 用仓库外 keystore 生成预发工程、构建并侧载；首次构建暴露并修复模板缺 `splashScreenFadeOutDuration`；生产侧载文档未走查 | `evidence/t7-build-assets.txt`、`evidence/t1b-staging-apk.txt` |
| T8 | 部分通过：docs 0；Maven BUILD SUCCESS（Portal 94、Harness 292）；预发 APK 构建已执行；Node 未改未执行 | `evidence/t8-checks.txt`、`evidence/t1b-staging-apk.txt` |
| T9 | 未执行（需错指纹包） | |
| T10 | 未执行（需两套 APK；预发 443 不可达时共存部分记 blocked） | |

## 已知问题

- GT 登录跳转时短暂出现 Custom Tab 地址栏：预期行为，验收接受；全程无地址栏依赖 GT 侧 assetlinks，不在本单元。
- TWA 通知点击唤起后台应用在 Android 12+ 受限：本单元不做推送，未验证。
- 预发与生产双包使用不同包名，应用列表同时出现两个 Moss 图标：预期，便于对比。
