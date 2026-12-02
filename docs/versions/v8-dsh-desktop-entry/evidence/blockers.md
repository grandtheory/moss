# v8 接缝原型 · 实际阻塞与处理

记录对外部 Host 模式的实测结果。所有行号对应外部 clone `841f76d3` 加本单元原型补丁后的文件。

## B1 · `injections=[]` 无法启动

- 现象：桌面窗口打开后立即报错，renderer 控制台与主进程日志均为
  `Error: web boot: window.__ModuleLoader__ bootstrap facade is missing`
  （`apps/web/src/main.ts` 的 boot 流程）。
- 原因：桌面只提供 `dsh-web-frontend/dist` 的静态 `index.html`；外部 `dsh web` Host 的 `collectIndexInjections` 会在服务端 index 里注入 `__ModuleLoader__`、`__DSH_BOOT__`、主题与插件预加载等行。传 `[]` 等于让前端在没有模块系统的情况下启动。
- 处理：从外部 Host 的 `GET /` HTML 中提取注入行，重建为 `IndexInjection[]`：
  - head 前缀（`<head>` 到基础 `index.html` 的 `<meta charset>` 之间，去掉 `<base>`）；
  - body 前缀（`<body>` 到 `<div id="root">` 之间）；
  - 按 `style` / `script` / `script-src` / `script-preload` / `global` 分类。
  共 10 行（1 style、3 global、3 script、2 script-preload、1 script-src），传入 `MOSS_DESKTOP_EXTERNAL_INJECTIONS` 后模块系统可启动。
- 结论：**“保留桌面打包 UI、只换 Host”不是零成本接缝**；外部 Host 必须提供可重放的注入表，或者由 Moss Host 自己实现同一份注入。

## B2 · Welcome / locale / onboarding 是桌面壳的硬依赖

- 现象：注入修复后，renderer 报
  `dsh-desktop:locale-bootstrap: desktop welcome: backend unavailable`，随后
  `dsh-desktop:onboarding-api-key: desktop welcome: backend unavailable`；`dsh-client-locale` 失败，所有依赖 locale 的插件处于 pending，最终 `3 required entries did not activate`。
- 原因：`main.ts` 在外部模式下跳过了 `connectDesktopWelcome`，但预加载仍暴露 `__DSH_LOCALE__.read`，欢迎层仍调用 `onboardingApiKey`。桌面壳把 Welcome 后端当成 UI 启动的必要条件。
- 处理（原型内）：
  - `locale-bootstrap` 在外部模式返回 `{languages, preference:null}`；
  - `onboarding-api-key` 在外部模式返回 `true`；
  - `openInitialWindow` 直接 `enterWorkspace`。
- 结论：如果复用桌面壳，必须显式定义“无 Welcome 后端”模式；否则每个账号/语言/引导调用都要在 Moss Host 上实现或打补丁。

## B3 · 外部 Host 模式下桌面控制通道不可用

- 现象：`DesktopHostProcess` 没有 child，`updateTasks` / `inspectQuit` / `resolveDragResource` 都会以 `Host is unavailable` 失败。
- 影响：更新交接、退出前任务检查、文件拖拽授权在外部模式下不可用；spike 只验证聊天往返，没有验证这些原生能力。
- 结论：正式方案要么让 Moss Host 实现整套 IPC（包括控制消息），要么接受薄壳并去掉这些能力。

## B4 · 原型补丁范围

`prototype.patch` 只改两个文件：

- `apps/desktop/src/host-process.ts`：新增 `externalHostReady()`，在 `start()` 开头返回外部 URL/Cookie/注入表。
- `apps/desktop/src/main.ts`：外部模式跳过 Welcome、直接进入工作区；locale 与 onboarding 的兜底。

这不是产品代码；它只用于证明“桌面壳可以指向外部 Host”。补丁不进入 Moss 仓库。

## B5 · 最终结果

- 外部 `dsh web` Host（`127.0.0.1:51876`，Xiaomi provider）与桌面壳完成一次 UI → Host → 模型 → UI 往返：
  - 用户消息：`外部 Host 往返测试：请只回复 EXTERNAL-HOST-OK。`
  - 助手回复：`EXTERNAL-HOST-OK`
- 桌面进程没有 `dsh-desktop-host` 子进程；外部 Host 进程独立存活。
- 证据：`external-host-roundtrip.png`、`desktop.log`、`host.log`、`prototype.patch`。
