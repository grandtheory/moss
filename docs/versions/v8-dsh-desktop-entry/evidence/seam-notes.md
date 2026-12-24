# v8 接缝复核补充

技术设计 §1.4 已列主接缝；实测又确认了三个与“复用桌面壳”直接相关的接缝：

1. **Locale bootstrap**：`apps/desktop/src/main.ts:927` 的 `DESKTOP_IPC.localeBootstrap` 调用 `welcomeBackend.readLocalePreference()`；预加载在 `apps/desktop/src/preload-app.ts:138` 暴露 `__DSH_LOCALE__.read`。外部 Host 模式下 welcome backend 不存在，`dsh-client-locale` 失败，所有依赖 locale 的插件 pending。
2. **Onboarding API key**：`apps/desktop/src/main.ts:1005` 的 `DESKTOP_IPC.onboardingApiKey` 调用 `readWelcomeState()`；外部 Host 模式下会报 `desktop welcome: backend unavailable`。
3. **WebSocket origin**：`apps/desktop/src/main.ts:884-894` 的 `onBeforeSendHeaders` 只接受 `origin: dsh-app://app`，并把 Cookie/Origin 重写为 Host origin；如果改成直接加载外部页面，这段过滤要同步改，否则 WS 被 cancel。

另外，`DesktopHostProcess` 的控制方法（`updateTasks`、`inspectQuit`、`resolveDragResource`）都依赖 child 进程；外部 Host 模式下没有 child，这些能力不可用。
