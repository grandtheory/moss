# v22 移动办公 Web 入口 · 技术设计

## 架构

### 组件与边界

```text
手机浏览器 / 主屏幕 PWA
  │  GT OIDC（现有 portal 会话）
  ▼
Moss Portal（Spring Boot）
  ├─ PortalAssetsController     /manifest.webmanifest、/icons/*
  ├─ WorkbenchForwardController  /** → /workbench/**
  └─ ProxyService                /workbench/** → 每 Principal 的 DSH Host
        │
        ▼
DSH Web Host（每 Principal 一个）
  ├─ DSH Web App + client module graph
  │    ├─ dsh-web-mobile（vendored 为 moss-mobile-ui，客户端半部）
  │    └─ @moss/workbench-client（Moss 工作台 + 移动 CSS + PWA head）
  └─ Host 插件：moss-mobile-ui 的 host 半部（压缩、delete-session）
```

- **不改认证、不改 Host 路由、不加网关**：移动端仍是同一个 portal、同一个 Principal Host、同一个 DSH 会话。
- **不碰共享面**：`core/domain`、`core/application/port` 不动。
- 桌面端由 `dsh-web-mobile` 的 `(max-width: 1023px) and (pointer: coarse)` 门控；Moss 不新增/移动桌面控件、不改布局与交互。共享的空态/错误提示文案修正会同时出现在桌面，这是 A9 的显式例外。

### 引入方式

1. **Vendor `dsh-web-mobile@3.3.6`** 到 `web/src/moss-mobile-ui/`，保留 `LICENSE`、`NOTICE`、`package.json`、`cordis.patch.yml`、`lib/`、`src/`、`locale/`；裁剪 npm 包里的 `assets/` 与 `README.md`。npm 发行包不含 `tests/`、`docs/` 与构建脚本；需要打补丁时按 `FORK.md` 从上游 tag 取源码重建，不在本仓接上游构建链。上游代码默认不改；必须改时替换 `lib/` 并在 `FORK.md` 记录改动、原因与上游 PR/issue。
2. **Moss 自己的适配不写进上游**：移动布局的 Moss 面板样式、PWA head、项目详情移动操作菜单、归档确认，都放在 `web/src/moss-workbench-client/client.js` 与它的 `meta.stylesheets` 里。这样上游可整体替换，Moss diff 小。
3. **Profile 接入**：`install-profile.mjs` 的插件列表加 `moss-mobile-ui`；`cordis.patch.yml` 在 `moss-workbench-client` 之后加一行：
   ```yaml
   - id: dsh-web-mobile
     name: ./plugins/moss-mobile-ui/index.mjs
   ```
   插件根目录加 `index.mjs` re-export `./lib/index.js`（`name` / `apply`），与其它 Moss 插件一致。
4. **客户端模块发现**：`moss-mobile-ui/package.json` 已声明 `dsh.client`（`platform: web`、`inject` DSH client 包、`exports["./client"]`）。DSH 的 client scan 从 profile 的插件目录读取它，不需要 npm 安装 peer。
5. **Host 半部**：`moss-mobile-ui/lib/index.js` 只相对导入 `./compress.js`、`./delete-session.js`，不依赖裸包；可直接复制进 profile 运行。

### 关键代码位置

行号会漂，下表按符号定位：

| 位置 | 作用 |
|---|---|
| `web/src/install-profile.mjs` · `plugins` 列表 | 加 `moss-mobile-ui`，复制 vendored 目录到 profile |
| `web/src/cordis.patch.yml` · `moss-workbench-client` 行之后 | 加 `dsh-web-mobile` 行 |
| `web/src/moss-workbench-client/client.js` · `installPwaHead(ctx)` | PWA head effect，仅窄屏触屏注入 |
| `web/src/moss-workbench-client/client.js` · `module.inject` / `apply(ctx)` | 9 个 `ctx.slots.inject`；移动端沿用，不改契约 |
| `web/src/moss-workbench-client/client.js` · `TaskDetailPage` | 移动操作菜单、归档确认与错误态 |
| `web/src/moss-workbench-client/client.js` · `meta.stylesheets['moss-workbench.css']` 的 `@media` 块 | 移动端覆盖；桌面规则不动 |
| `core/portal/src/main/java/.../PortalAssetsController.java` · `manifest()` / `icon192()` / `icon512()` / `appleTouchIcon()` / `mossIconSvg()` | manifest 与图标显式映射 |
| `core/portal/src/main/java/.../WorkbenchForwardController.java` · `isMossPath` | 加 manifest/icons，避免转给 DSH |
| `core/portal/src/main/java/.../MossSecurityConfig.java` · `isDshRequest` / `permitAll` | 同步加 manifest/icons |
| `core/portal/src/main/java/.../ProxyService.java` | 已透传压缩/SSE/WS 头；不改 |
| `core/portal/src/test/java/.../PortalPagesTest.java` · `manifestIsServedPubliclyAtTheRoot` 等 | manifest/icons/404/穿越用例 |

## 数据模型

本单元**没有数据库、表或迁移变更**。

- PWA manifest 是静态 JSON；图标是静态 PNG。
- 移动/桌面判定是运行时媒体查询，不落库。
- 归档确认、菜单开合、PWA head 注入都是客户端瞬时状态。
- 第三方版本与归属见 `web/src/moss-mobile-ui/FORK.md` 与 `NOTICE`（上游仓库、tag、commit、裁剪清单、本地 patch）。

## 接口

### Portal 路由（新增）

| 方法 | 路径 | 响应 | 认证 |
|---|---|---|---|
| GET | `/manifest.webmanifest` | `application/manifest+json`，静态 manifest | 公开 |
| GET | `/icons/icon-192.png` | `image/png` | 公开 |
| GET | `/icons/icon-512.png` | `image/png` | 公开 |
| GET | `/icons/apple-touch-icon.png` | `image/png`（180×180） | 公开 |
| GET | `/icons/moss-icon.svg` | `image/svg+xml`（favicon 用） | 公开 |
| GET | `/icons/{unknown}` | 404 | 公开 |

实现：

- `PortalAssetsController` 用 `ClassPathResource("static/...")` 显式映射，图标文件名白名单，避免任意路径读取。
- `MossSecurityConfig`：
  - `isDshRequest` 的保留前缀加 `/manifest.webmanifest`、`/icons`（与 `WorkbenchForwardController.isMossPath` 保持同一组）。
  - `permitAll` 加 `"/manifest.webmanifest", "/icons/**"`。
- `WorkbenchForwardController.isMossPath` 同步加这两个前缀，避免 `/**` 兜底把 manifest 转给 DSH。
- `PortalPagesTest` 加：未登录 `GET /manifest.webmanifest` 返回 200 且 content-type 正确；`GET /icons/icon-192.png`、`/icons/apple-touch-icon.png`、`/icons/moss-icon.svg` 返回 200；未知图标 404；`/icons/%2e%2e/portal.css` 不返回静态资源（4xx）。

### Profile 插件行（新增）

```yaml
- id: dsh-web-mobile
  name: ./plugins/moss-mobile-ui/index.mjs
```

- 客户端模块 id 仍是 `dsh-web-mobile`；Moss 工作台模块 id 仍是 `@moss/workbench-client`。
- `@moss/workbench-client` 的 `dsh.client.inject` 不变；9 个 slot 契约不变。
- 不新增 remote 方法、不改 `mossWorkbench` 协议。

### 客户端行为

1. **移动 CSS 覆盖**（`client.js` 的 `meta.stylesheets['moss-workbench.css']` 内）：
   ```css
   @media (max-width: 1023px) and (pointer: coarse) {
     .mw-page { padding: 16px 16px calc(16px + env(safe-area-inset-bottom)); }
     .mw-page-header { flex-direction: column; align-items: stretch; gap: 12px; }
     .mw-page-actions { justify-content: flex-end; flex-wrap: wrap; }
     .mw-button, .mw-row, .mw-create-submit { min-height: 44px; }
     .mw-task-dialog { width: 100vw; max-width: 100vw; height: 100dvh; max-height: 100dvh; border-radius: 0; }
     .mw-field-textarea { min-height: 96px; }
     /* 抽屉内项目行、搜索框、待处理卡片同样按 44px 触控目标调整 */
   }
   ```
   具体数值在实现时按真机校准；不引入新设计 token，沿用 `--dsw-*` 变量。
2. **项目详情移动操作菜单**：`TaskDetailPage` 的 `headerActions` 拆成 action 描述；桌面继续渲染按钮，移动端渲染一个“更多”按钮 + `Menu`（复用现有 `Menu` primitive，见 `client.js` 的“视图选项”用法）。CSS 在移动/桌面二选一显示，不做 JS 媒体查询。
3. **归档确认**：项目详情“…”菜单里的“归档项目”在移动端打开紧凑确认 `Modal`，文案见 interface §6；桌面保持直接归档。抽屉项目行菜单的“归档项目”仍直接归档（不经确认），只有失败时提示；interface 的确认范围也只写项目详情。
4. **新建项目**：继续用现有 `Modal` + `.mw-task-dialog`；移动端 CSS 把它拉成全屏（`100dvh`），表单内部滚动。
5. **PWA head 注入**：`installPwaHead(ctx)` 在 `apply` 里注册一个 effect；只有 `window.matchMedia('(max-width: 1023px) and (pointer: coarse)').matches` 为真时才向 `document.head` 注入：
   - `<link rel="manifest" href="/manifest.webmanifest">`
   - `<link rel="apple-touch-icon" href="/icons/apple-touch-icon.png">`
   - `<meta name="apple-mobile-web-app-capable" content="yes">`
   - `<meta name="apple-mobile-web-app-title" content="Moss">`

   **不注入 `theme-color`**：工作台页面的主题色由 `dsh-web-mobile` 运行时按主题切换管理，Moss 重复声明会互相覆盖。Portal 自己的 Thymeleaf 页面（控制页/错误页）另在 `fragments.html` 静态声明：SVG favicon、manifest、apple-touch-icon、`theme-color`、`apple-mobile-web-app-capable/title`；这些标签只落在 portal 页面，与 DSH 工作台不是同一文档。
   幂等：已存在同 `rel`/`name` 的节点不重复插入；effect 销毁时只移除自己插入的节点。
   只在 `apply` 时判断一次媒体查询，不监听断点变化：平板横竖屏切换不会重新注入/移除。v22 验收只保手机（手机横屏宽 844 仍命中），平板与旋转专项不在承诺内。
   viewport 由 DSH Web 外壳与 `dsh-web-mobile` 维护（`width=device-width, initial-scale=1, viewport-fit=cover`）；portal 模板的 viewport 早已存在，本单元不改。
6. **PWA manifest**：`name/short_name = Moss`，`start_url = "/"`，`scope = "/"`，`display = standalone`，`orientation = portrait`，`background_color` 与 `theme_color` 都是 `#f3f5f1`，图标 192/512/180（`apple-touch-icon`）；不带 Service Worker。

### 压缩与实时链路

- `dsh-web-mobile` 的 host 半部会给大 JSON 加 gzip/brotli；`ProxyService.send` 复制请求头、`copyResponse` 复制响应头，`ProxyService` 不自动解压，因此不会双重压缩。
- SSE：`ProxyService` 已有 `text/event-stream` 的 `Cache-Control: no-cache` 与 `X-Accel-Buffering: no`；移动端不改。
- WebSocket：仍走 `/api/remote.mux`；`WebSocketConfig` / `MossHandshakeInterceptor` 不改。手机浏览器与 PWA 同 origin，`setAllowedOrigins(baseUrl)` 仍成立。
- `dsh-web-mobile` 的 host 半部还注册 `/api/mobile-nav.session.delete`（移动端删除会话）。它和其它 DSH API 一样经 `/workbench/**` 反代进入每 Principal 的 Host，不新增 portal 放行规则，也不绕过 Tool Guard/审计。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| P1 | vendor `moss-mobile-ui`、profile 两处接入、portal manifest/icons 路由与安全放行、PWA head 注入 | A1、A9、A11、A12；客户端模块出现在 DSH 的 client module graph；桌面符合 A9（布局/控件/交互不变，含共享空态/错误文案修正的例外） |
| P2 | 工作台移动 CSS、项目详情“更多”菜单、归档确认、新建项目全屏 | A2–A8；iPhone/Android 真机走查 |
| P3 | 真机 UAT、PWA 安装与登录、端到端移动办公 | A10、A14；全套回归与循环审计 |

每期收口都跑 `python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`（Docker 未起时 PG 记未执行），并保留真机截图/录屏。

当前分支状态：P1 与 P2 的代码已落地；T11 部分执行（stock profile 验证通过，完整 `moss web`/portal 启动未执行），T12/T13/T16 通过，T1/T9 与真机项未执行——**P1 尚未收口**。DSH 升级时需重新验证 `dsh-web-mobile` 兼容并更新 `FORK.md` 的版本，不在本单元顺带升级。

## 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| `dsh-web-mobile@3.3.6` 在 DSH `0.2.3-alpha.2` 上行为不一致 | 移动布局不生效/错位 | P1 先在 stock web profile 验证；必要时打 patch（优先）或升 `3.4.0-alpha.1`；若升版本，必须同步 PRD/NOTICE/FORK 的版本号并重跑 T11/T12 |
| 插件按 DSH DOM 类名做效果，DSH 升级会漂 | 移动交互失效 | 锁定 DSH 版本；加移动端冒烟；升级单独成单 |
| 移动 CSS 与插件布局互相覆盖 | 桌面/移动串味 | 所有 Moss 覆盖都限定在 `(max-width: 1023px) and (pointer: coarse)`；桌面截图回归 |
| iOS 主屏幕 PWA 的 OIDC Cookie 隔离 | 安装后要重新登录或跳 Safari | P3 真机验证；失败则降级为“Safari 添加到主屏幕快捷方式”，PWA 完整化留到下一单元 |
| Portal 动态注入 manifest 被 Safari 忽略 | 图标/名称不生效 | 先用客户端注入；失败再评估 `ProxyService` 对 HTML 的特殊处理 |
| 第三方代码体积与供应链 | 仓库变大、审计成本 | 裁剪 `assets/`、`README.md`；保留 LICENSE/NOTICE/FORK.md；不引入 npm 运行时依赖 |

## 决策记录

| # | 问题 | 决定 | 状态 |
|---|---|---|---|
| Q1 | Vendor 范围 | 保留 `src/`、`lib/`、`locale/`、`package.json`、`cordis.patch.yml`；裁剪 `assets/`、`README.md`；npm 包不含构建脚本 | 已定 |
| Q2 | 构建链 | v22 不改 CI；上游不改就不重建，`lib` 直接入库；打补丁按 `FORK.md` 从上游 tag 重建 | 已定 |
| Q3 | Service Worker | 不加；只做“添加到主屏幕”，推送/离线与 SW 留到下一单元 | 已定 |
| Q4 | PWA head 注入方式 | 客户端注入，且仅在窄屏触屏注入；iOS 真机失败再评估 portal 侧 HTML | 已定（真机待验） |
| Q5 | 移动操作菜单 | CSS 双渲染：桌面按钮常显、移动“…”菜单；不做 JS 媒体查询切换 DOM | 已定 |
| Q6 | 桌面调试开关 | 不加产品开关；QA 用 Chrome DevTools 设备模拟（`hasTouch`）或真机 | 已定 |
| Q7 | 插件版本 | 3.3.6 stable；兼容问题优先 patch，必要时再评估 3.4.0-alpha.1；换版本必须同步 PRD/NOTICE/FORK 并重跑 T11/T12 | 已定 |
| Q8 | iOS PWA 登录 | P3 真机先验；失败则保留 manifest/icons，把“独立 PWA 安装”留到下一单元 | 待真机 |
