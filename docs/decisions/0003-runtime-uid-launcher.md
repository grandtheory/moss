# 0003 · Runtime 用 setpriv 切换到 Principal UID

- 状态：已接受（2026-11-30，随 v4 技术设计确认）
- 日期：2026-11-30
- 相关：[ADR 0001 安全边界](0001-security-boundary.md)、[v4 技术设计](../versions/v4-isolation/technical-design.md)

## 背景

ADR 0001 要求 DSH Runtime 以该 Principal 的 `os_uid` 运行，而不是网关 UID。Java 的 `ProcessBuilder` 没有 setuid API；可选做法：

- **A**：JNA/JNI 在子进程启动前调用 `setuid/setgid`；
- **B**：用 `sudo -u <uid>` 包一层；
- **C**：用 util-linux 的 `setpriv --reuid/--regid` 包一层；
- **D**：只做目录权限，Runtime 仍用网关 UID（不满足 ADR 0001）。

同时要决定 UID/GID 是否需要真实 `/etc/passwd` 条目。

## 决定

采用 **C**：

- `DshProcessLauncher` 默认实现是 `SetprivLauncher`，命令前缀：
  `setpriv --reuid=<uid> --regid=<uid> --clear-groups -- <原命令...>`。
- `os_uid` 同时作为 GID；不要求预建 OS 用户/组，`chown`/`setpriv` 都用数字 ID。
- 只有显式 `--file-isolation=off` 才使用 `SameUserLauncher`（当前 UID），并打印无隔离警告。
- `setpriv` 不存在、UID 无效、切换失败，或 Principal UID 与网关 UID 相同，都 fail-closed，不启动 Runtime。

## 理由

- `setpriv` 是 util-linux 的稳定工具，参数是逐项传入的，不需要 shell、不需要解析用户名，避免命令注入与用户名映射。
- 比 JNA/JNI 少一个本地库依赖，也比 `sudo` 少一层 sudoers 配置；部署时只需要 root/CAP_SETUID。
- 数字 UID/GID 让 provision 不依赖 `/etc/passwd`；这符合“UID 是资源标识，不是登录账号”的模型。
- D 被否：目录权限再好，Runtime 仍继承网关 UID，文件隔离不成立。
- A 被否：JNA 引入本地库与平台绑定，当前收益不足。
- B 被否：`sudo` 需要额外的 sudoers 策略，且默认会重置环境，调试成本高。

## 后果

- 生产/验收环境需要 util-linux 的 `setpriv`、root 或 `CAP_SETUID`/`CAP_SETGID`/`CAP_CHOWN`。
- 若 DSH 或 `npx` 依赖 `getpwuid`（例如查找用户名），没有 `/etc/passwd` 条目可能失败；技术设计 Q2 保留实测点。若实测失败，部署单元再补 OS 用户创建，本 ADR 的启动机制不变。
- macOS 没有 `setpriv`，本机只能用 `off` 模式；隔离验收以 Linux/CI 为准。
- `ps` 里能看到以数字 UID 运行的进程；这不属于本 ADR 的隔离保证。
