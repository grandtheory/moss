# v23 Android TWA 壳 · 需求

## 用语

| 词 | 指什么 |
|---|---|
| TWA | Trusted Web Activity：Android 上用 Chrome 内核全屏打开一个已验证网站的可安装壳；不是 WebView，也不是原生重写 |
| PWA | v22 交付的 Moss 移动 Web：manifest + 图标 + 移动布局；“添加到主屏幕”也是 Web 应用 |
| APK / AAB | Android 安装包（侧载）/ Play 上架包；二者由同一个 TWA 工程生成 |
| assetlinks | `/.well-known/assetlinks.json`：声明“这个包名 + 签名指纹可以全屏打开这个域名” |
| 已验证域 | 在 assetlinks 里声明、由 TWA 全屏承载的域名；离开它（例如去 GT 登录域）会短暂显示 Custom Tab 地址栏 |
| Custom Tab | Chrome 的带地址栏标签页；assetlinks 不匹配或离开已验证域时出现 |
| 侧载 | 直接把 APK 装到手机（`adb install` 或文件安装），不经过应用商店 |

## 用户与场景

Moss 的用户主要在 Android 手机上移动办公。v22 已经能在 Chrome 里用 Moss 工作台，也能“添加到主屏幕”；但用户希望它**像应用一样存在**：应用列表里有 Moss 图标、点开全屏、可以把安装包发给别人装、以后可以上架。

现状替代：

- 手机 Chrome 打开 Moss 网址，手动“添加到主屏幕”；本质仍是浏览器应用，没有可分发的安装包。
- 社区 DSH Mobile 类客户端有自己的网关/配对，和 Moss 的 GT OIDC、每 Principal Host 冲突，不采用。

v23 只解决“可安装的 Android 外壳”，移动界面与工作流仍由 v22 的 Web 提供，不重做 UI。

## 范围

### 做

1. **TWA 工程**：在 `deploy/android-twa/` 用 Bubblewrap 建 Moss TWA，包名 `cn.grandtheory.moss`，应用名、图标、启动 URL、主题色来自 v22 的 manifest；生成签名 APK 供侧载。预发与生产用两个包名（`.staging` 后缀）共存。每个 target 先按 README 做一次交互式 `init`，之后用 `build.sh` 构建。
2. **Digital Asset Links**：portal 在 Moss 域名下提供 `/.well-known/assetlinks.json`，内容包含包名与构建签名证书 SHA-256；portal 的安全/转发清单同步放行该路径。
3. **登录与工作流**：在 TWA 内完成 GT OIDC 登录，回到 Moss 后正常使用 v22 的移动工作台：项目、会话、对话/工具/审批、文件上传预览、流式与断线恢复。
4. **全屏与系统行为**：assetlinks 验证通过时无浏览器地址栏；GT 登录跳转离开已验证域时允许短暂 Custom Tab，回到 Moss 后恢复全屏；系统返回键、刘海/底部安全区、键盘避让按 v22 行为；竖屏锁定与 v22 manifest 一致。
5. **分发说明**：写清侧载步骤、签名指纹、换密钥/未来上架 Play 时如何更新 assetlinks；keystore 与指纹私密信息不进仓库。本单元面向“自己用 + 有权限的人侧载”，不做公开分发。
6. **失败可诊断**：assetlinks 不匹配、Chrome 缺失、域名不一致时如何确认（日志/回退表现），写进验收与排障说明。
7. **网页更新免重装**：壳不打包业务资源；网页部署后重开/刷新即看到新版本，只有壳配置变化才重建 APK。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 原生推送（FCM/APNs） | TWA 可用 Chrome Web Push，但后台通知点击唤起在 Android 12+ 受限；加 FCM 会把“壳”变成“壳 + 原生模块” | 移动办公要求锁屏可靠提醒时，单独评估 v24 |
| 离线缓存 / Service Worker | v22 明确不做；v23 只换外壳，不引入第二套缓存与版本策略 | 有明确离线需求时 |
| iOS App / TestFlight / App Store | TWA 仅 Android；iOS 要走 PWA 或 Capacitor，且 App Store 对纯网页壳有 4.2 风险 | 需要 iOS 安装包时单独成单元 |
| Google Play 上架与商店资料 | v23 只交付签名 APK 给本人/有权限的人侧载；Bubblewrap 保留生成 AAB 的能力，但不上架、不做商店资料 | 所有者决定公开分发时 |
| 公开下载站 / 开放注册分发 | 只发给有 Moss 权限的人，避免把内网入口暴露给无关用户 | 需要更大范围分发时评估 |
| 原生 UI 重写 / 相机/文件等原生插件 | 会形成第二套移动 UI，与 v22 重复 | 不计划；确有原生能力缺口再评估 Capacitor |
| 修改 v22 的移动布局与文案 | v23 复用 v22；改 UI 属于 v22 或后续 Web 单元 | 真机反馈后回 Web 单元改 |
| GT 登录域也做 assetlinks / 全程无地址栏 | 需要 GT 侧配合发布 assetlinks 并加入 trusted origins；不是 Moss 单方面能保证 | GT 同意且登录体验成为硬需求时 |
| 应用内更新提示 / 强制版本 | 网页更新即时生效，壳只在原生配置变化时重建；不需要第二套版本门控 | 出现必须换壳的破坏性变更时 |
| 企业 MDM / 静默安装 | 当前是个人侧载试用，不是企业分发 | 公司统一部署时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v23-android-twa/**` | 否 | 本交付单元 |
| `deploy/android-twa/**`（Bubblewrap 工程、配置、构建说明；keystore 不在此） | 否 | Android 壳构建 |
| `core/portal/.../PortalAssetsController.java`（assetlinks 路由） | **是**，portal 静态资源面 | 所有 portal 用户 |
| `core/portal/.../config/MossPortalProperties.java`（`Android` 记录/构造参数） | **是**，portal 共享配置面 | 所有 portal 配置 |
| `core/portal/src/main/resources/application.yml`（`MOSS_PORTAL_ANDROID_*` 映射） | **是**，portal 配置 | 所有 portal 部署 |
| `core/portal/.../WorkbenchForwardController.java` · `isMossPath` | **是**，反代白名单 | 所有工作台请求 |
| `core/portal/.../MossSecurityConfig.java` · `isDshRequest` / `permitAll` | **是**，认证边界清单 | 所有 portal 请求 |
| `core/portal/src/test/.../PortalPagesTest.java`、`PortalAssetsControllerTest.java`、`PortalAssetsUnconfiguredTest.java` 及其它构造参数跟改的测试 | **是**，portal 回归 | 所有 portal 改动 |
| `.github/workflows/{online,staging}-deploy.yml`（`MOSS_PORTAL_ANDROID_*` 注入） | **是**，部署流水线 | 预发/生产部署 |
| `NOTICE` 或 `deploy/android-twa/README.md` 的随包许可记录 | 否 | 第三方归属 |

`core/domain`、`core/application/port` 不改；v22 的 `web/**` 不改。

## 验收与指标

| # | 验收标准 | 怎么判定 | 候选用例 |
|---|---|---|---|
| A1 | 签名 APK 能装到 Android 7+ 手机；应用列表显示对应应用名、图标正确；assetlinks 有效时从图标启动无浏览器地址栏 | `adb install` + 真机启动 | T1、T1b、T10 |
| A2 | TWA 内能完成 GT OIDC 登录并进入工作台；重开应用（不强制停止 Chrome）仍保持登录；登出后 Moss 会话失效，再进入会重走 GT OIDC（GT 会话有效时可能无交互直接回来，属 SSO 预期） | 真机走查 + 重启 | T3 |
| A3 | v22 主工作流在 TWA 内可用：项目、会话、发送/流式/断线恢复、工具详情、审批/提问、文件上传/预览、切换会话 | 真机走查 | T4 |
| A4 | 生产域名下 `GET /.well-known/assetlinks.json` 公开返回 200 且 JSON 含正确包名/指纹；预发 443 可达时同样 200，不可达时记 blocked（8443 仅供浏览器，不计入 TWA）；指纹不匹配表现为 Custom Tab 回退；Chrome 缺失/域名不一致能按 README 排障表定位 | curl/MockMvc + 错指纹真机 + T7 文档走查 | T2、T7、T9 |
| A5 | 网页发布新版本后，不重装 APK，重开或刷新即看到新版本 | 部署一次 Web 改动 + 重开/刷新 | T6 |
| A6 | 系统返回键/手势先走应用内历史；刘海/底部手势区不挡操作；键盘弹起不遮输入；竖屏锁定与 v22 一致、旋转时不破版 | 真机走查 | T5 |
| A7 | 分发说明完整：侧载步骤、签名指纹、Play App Signing 后如何更新 assetlinks；仓库无 keystore/密钥；随包第三方许可有记录 | 文件检查 + 按文档重走 | T7 |
| A8 | 自动检查：`check_docs.py` 退出 0；`mvn -B -f core/pom.xml verify` 绿；assetlinks 的 MockMvc 用例通过 | 命令结果 | T8 |

## 依赖与前置

- **前置条件：v22 已合并并部署到目标 host**。T1/T2 的生产分支在 production 443 可达时即可执行；T1b/T2 的预发分支等预发部署完成且 443 可达。
- 预发主机：`moss-preview.staging.grandtheory.cn`；生产主机：`moss.skillmasterai.com`（ADR 0024 的当前主域名；旧域名 301，不作为 start_url）。TWA 的 host 不能带端口，预发必须 443 可达；`:8443` 回退只适合浏览器/curl 验证，不能用于 TWA。若预发 443 被 ICP 阻断，需要另找一个 443 可达的预发域名，或先用生产 APK。
- 域名决定 assetlinks 的 `site` 字段；staging 与 production 是两个不同 host，需要各自可用的 assetlinks。
- 一个 APK 只有一个 `start_url`；预发/生产用两个包名共存。生产必须验证；预发 443 不可达时记 blocked（8443 只做浏览器验证）。
- 构建机：Node 18+、JDK 17、Python 3、Android SDK（含 build-tools 的 `aapt`/`apksigner`；Bubblewrap 首次可自动下载）、`adb`；签名 keystore 由所有者保管，不进仓库。
- 每个 target 先按 `deploy/android-twa/README.md` 做一次交互式 Bubblewrap `init`；之后 `build.sh` 只构建已初始化工程。
- 测试机：Android 7+ 且装有 Chrome；至少一台带刘海/手势导航的真机。
- GT OIDC 的 redirect URI 已允许目标 Moss 域名；v23 不新增认证方式。
- Play 上架不在本单元；若后续上架，需要 Google 开发者账号与 Play App Signing 指纹。

## 开放问题

技术选型决策见 [`technical-design.md` § 决策记录](technical-design.md#决策记录)，本文件不重复；本单元无遗留开放问题。
