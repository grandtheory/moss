# 0037 · 每 Principal UID（Host 与会话 runtime）的 cgroup v2 内存限额与门户整组兜底

- 状态：已接受
- **修订**：2026-12-26（`MOSS_HOST_MEMORY_HIGH` 由 `3G` 调为 `4G`，整组 `MemoryHigh` 由 `5.5G` 调为 `6.5G`，两层都与 MAX 相等；理由与后果见下文）
- 日期：2026-12-21
- 关联：[ADR 0001](0001-security-boundary.md)、[ADR 0011](0011-production-principal-uid-launch.md)、[deploy/online/README.md](../../deploy/online/README.md)

## 背景

生产门户的所有进程原先都在 `moss-portal.service` 一个 cgroup 里，且没有任何内存上限：
`java portal` → 各 Principal 的 `node dsh` Host → Host 派生的工具进程（例如数据分析
`python3`），共享 `memory.max=max`、`memory.swap.max=max`。

两次整机级假死都由此而来：

- 2026-12-14：用户会话加载 faster-whisper-small（483MB）叠加常驻容器，触发内存回收风暴，整机假死约 4 小时。
- 2026-12-21：另一 Principal 的后台 python 作业读取 68,895 条原文，涨到 3.15GB anon-rss 才触发全局 OOM；此前 15:53–20:14 整机近 4.5 小时无法采样/响应。OOM 杀掉 python 后，systemd 默认 `OOMPolicy=stop` 又因“单元内有进程被 OOM 杀”停了门户并重启（20:14:31–20:14:40）。

备选方案：

- **A. 只加整组上限**：`moss-portal.service` 设 `MemoryHigh/MemoryMax/MemorySwapMax` + `OOMPolicy=continue`。零代码，能阻止整机假死；但所有 Principal 共享一个上限，单个用户吃满会拖慢其他人和门户本身，只能靠内核按 OOM badness 杀进程兜底。
- **B. 全局共享池 + 每 Principal UID 子 cgroup（选中）**：在 A 的基础上，把同一 Principal UID 的 Host、会话 runtime 及其所有子进程放进独立子 cgroup 并设 `memory.high/max/swap.max`。单个用户失控只在自身 cgroup 内被杀；空闲用户的限额不预留内存，全局池仍弹性共享。
- **C. B + `systemd-oomd` 按 PSI 提前杀**：更早触发，但主机未装 oomd，且 `memory.max` 已把爆炸半径关进每个 Host；收益边际，留作后续选项。
- 硬件侧另把 `moss-prod` 从 2C4G 升到 2C8G（2026-12-21），给多 Host 与正常重任务留余量。加内存只提高容量，不改变“无上限的单任务可以吃光整机”的根因，所以不能替代本决策。

## 决定

1. **unit 层**（`deploy/online/moss-portal.service.in`）：
   - `Delegate=yes` + `DelegateSubgroup=init.scope`：把 unit 根 cgroup 委派给 `moss`，并把门户主进程放进 `init.scope`，使委派根没有直接进程，才能把 memory 控制器下发到子 cgroup（cgroup v2 no-internal-process 约束）。
   - `ProtectControlGroups=false`：放开 `/sys/fs/cgroup` 的只读挂载。普通 `moss` DAC 只可写委派给它的子树（其余文件仍属 root）；门户自身仍持有 `CAP_DAC_OVERRIDE` 等能力（ADR 0011），因此不把 `ProtectControlGroups=false` 当作门户失陷后的隔离边界；降权后的 Principal 子进程没有任何 caps，对 cgroup 文件无写权限。
   - `OOMPolicy=continue`：子进程被 cgroup OOM 杀不会停门户；Host 进程死亡后，用户下次进入 `/` 或 `/portal/enter` 时由 `HostManager` 自动重启。
   - 整组兜底（2C8G 预设）：`MemoryHigh=6.5G`（= `MemoryMax`，2026-12-26 修订；此前为 5.5G，同层软节流带与 per-UID 同构）、`MemoryMax=6.5G`、`MemorySwapMax=512M`，给 OS 与 support 服务留约 1.5G（portal 自身计入 6.5G 子树内）。
2. **每 Principal UID 子 cgroup**（`core/adapters/dsh` 的 `HostCgroup.java` + `SetprivLauncher`）：
   - 配置来自 unit 环境变量：`MOSS_HOST_CGROUP_ROOT=/sys/fs/cgroup/system.slice/moss-portal.service`、`MOSS_HOST_MEMORY_HIGH=4G`、`MOSS_HOST_MEMORY_MAX=4G`、`MOSS_HOST_MEMORY_SWAP_MAX=256M`。`MOSS_HOST_CGROUP_ROOT` 为空则关闭并忽略其余三个变量（本地开发、macOS、staging 不受影响）；设置后三个限额都必填，取值是带可选 `K`/`M`/`G` 后缀的正整数（1024 进制），且 HIGH 不得大于 MAX（代码只拒绝 HIGH>MAX；生产预设要求 HIGH 等于 MAX，2026-12-26 起由 `host-check.sh` 校验相等）。配置非法在门户启动即失败（fail-fast）；目录、权限或写入失败在 Host 启动时 fail-closed（拒绝启动 Host），不静默退化为无限额。
   - 按 Principal UID 汇总：同一 UID 的 Host、会话 runtime 与它们的全部工具子进程共享一个 `host-<uid>` 父 cgroup（写 `memory.high/max/swap.max` 并在 `cgroup.subtree_control` 启用 `memory`）；每个受管进程另占一个 `host-<uid>/lease-<uuid>` 子 cgroup，父级限额对整个子树生效。在 `setpriv` 命令外包一层 `sh -c 'echo $$ > "$0" || exit 1; exec "$@"'`，让即将 exec 的同一 PID 在 exec 前进入自己的 lease，失败立即退出。
   - 每个进程退出（或启动失败）只清理自己的 lease：写 `cgroup.kill`（内核 ≥ 5.14；更老内核回退为按 `cgroup.procs` 发 SIGKILL）清掉遗留后代，等待成员退出（最多 500ms）后尽力删除空目录；同一 UID 最后一个 lease 释放后再尽力删除父目录。删除失败只记日志，下次启动复用并重写限额；并发/先后退出不会误删其他进程正在使用的目录。
3. **校验与运维**：`deploy/online/host-check.sh` 在部署前校验 Delegate/DelegateSubgroup/OOMPolicy/ProtectControlGroups 的期望值、整组内存上限是正数且 `MemoryHigh=MemoryMax`、四个 `MOSS_HOST_*` 的生效值（`portal.env` 覆盖 unit `Environment=`）非空且格式合法（ROOT 等于 unit cgroup 路径、内存值可解析、`MOSS_HOST_MEMORY_HIGH=MOSS_HOST_MEMORY_MAX`），以及 cgroup v2 memory 控制器可用；若门户正在运行且其进程环境的 `MOSS_HOST_*`（ROOT/HIGH/MAX/SWAP_MAX）与生效值不一致，打印 warning 提示必须重启/部署后才生效。`moss-portal.service.in` 只由 `bootstrap.sh` 安装（`daemon-reload`，不重启门户），改模板后要在主机重跑 bootstrap，再 dispatch 部署（会重启门户）或手工 `systemctl restart moss-portal.service`，并用 `tr '\0' '\n' < /proc/$(systemctl show -p MainPID --value moss-portal.service)/environ | grep '^MOSS_HOST_'` 核对运行进程实际环境（`systemctl show -p Environment` 只反映 unit 配置），同时确认 `/etc/moss/prod/portal.env` 没有覆盖 `MOSS_HOST_*`（生产预设建议不覆盖；若覆盖，按生效值校验且仍要求相等约束）；`deploy/online/README.md` 记录阈值、journal 日志（`Host cgroup ready`、清理残留/失败日志）与观测方式（`host-<uid>/memory.current`、`memory.events`）。

## 理由

- **为何选 B（全局限额 + 每 Principal UID 天花板）而不是只做 A**：只做 A 时单个用户可吃到整组 6.5G，触发整组 OOM（可能杀到 portal 或其他 Host，连带重启所有 Host）或回收压力，无法把“谁失控”与“谁被杀”对齐到同一 Principal；每 Principal 上限把爆炸半径收在本 UID。限额是天花板而非预留，空闲用户的额度不会被切走，全局 6.5G/6.5G 仍是共享池。
- **为何每 Principal 是 4G/4G（HIGH=MAX）而不是更低（2026-12-26 修订）**：8G 机器上 OS 与 support 服务约 1.5G（portal 自身计入 6.5G 子树内），全局硬顶 6.5G；单用户空闲时可用到 4G，既覆盖 2026-12-21 那种 3.15G 的合法重任务，也保证单个用户最多占全局约六成，不把其他人挤死。**两层都去掉了软节流带**（per-UID `4G/4G`、整组 `6.5G/6.5G`）：原来的 `3G/4G` 在 3–4G 之间留了软节流带——2026-12-26 一个 3.3G 的 qlib 任务让 cgroup 到 3.85G，anon 回收不动（swap.max 256M 已用满）又没到 4G，整个 UID cgroup（含 DSH Host）被 `memory.high` 直接回收拖进 D 状态约 1 小时，页面 `getWorkbench` 挂起变 499；整组层的 `5.5G/6.5G` 是同一结构（两个 Principal 叠加超过 5.5G 时重演），所以一起改。HIGH=MAX 后该 UID 低于 4G 不触发自身 `memory.high`；超过 4G 时内核先尝试回收，失败后在 `host-<uid>` 内按 OOM badness 选中并杀掉一个进程（通常是占用最大的失控任务；不保证是工具，Host 也可能被杀，由 `HostManager` 下次进入时拉起）。整组 6.5G 硬顶仍先于多个 UID 的 4G 上限之和被触发：多用户叠加超过 6.5G 时 OOM 在整组内选进程（可能选中 portal，由 `Restart=on-failure` 拉起）。代价是没了渐进背压，在 8G 小机上这个缓冲换不来稳定。当前 Hermes 0.23 容器已停；若未来恢复它们，需要先复核 1.5G 的外部余量假设。
- **为何用 cgroup 委派而不是容器/外部守护进程**：现有 Host 已是主机进程 + `setpriv`（ADR 0011）；cgroup v2 委派无需新增服务、无需 root sudo 规则、无额外镜像，且 kernel 强制执行不可绕过。`systemd-run` 需要 root 或 D-Bus 权限，门户以 `moss` + 有限 caps 运行，不具备也不应具备该权限。
- **为何 `DelegateSubgroup=init.scope`**：cgroup v2 要求启用 `subtree_control` 的 cgroup 不能同时持有直接进程；门户主进程留在 `init.scope` 后，委派根为空，子 cgroup 才能创建并生效（已在主机 systemd 255 上实测）。
- **被否掉的选项**：只做 A 无法隔离 Principal；C（oomd）需要新增系统包，2026-12-26 修订后 `memory.high` 不再做提前软节流，PSI/oomd 提前杀更有价值但不在本次范围，留作后续；把重任务一律放进容器会大幅改动现有文件隔离与启动链路（ADR 0011/0012）。

## 后果

- 单个 Principal 的 `memory.current` 超过 4G 时，内核在该 UID 的 cgroup 内按 OOM badness 选中并杀掉一个进程（通常是占用最大的失控 python/tool 进程；不保证是工具，`node dsh` 也可能被杀，下次进入 `/` 或 `/portal/enter` 时由 `HostManager` 拉起）；这是预期的资源边界，不是故障。由于两层都改成 HIGH=MAX（2026-12-26 修订），3–4G 与整组 5.5–6.5G 的软节流死区消失；但 Host 与工具同在一个 UID cgroup 内，超过 4G 时若内核选中 Host，仍需等下次进入自动拉起（Host/tools 拆分另案）。多 Principal 叠加超过整组硬顶 6.5G 时，OOM 在整组内选进程（可能选中 portal，由 `Restart=on-failure` 拉起；portal 重启会按 `KillMode=control-group` 连带清掉该 unit 内所有 Host，在线工作台短暂不可用、下次进入自动拉起，旧 portal 进程退出时未走 `release` 的空 `host-<uid>/lease-*` 目录可能残留到下次 `acquire` 复用，清理另案）。
- 阈值写死在 unit 模板（随 8G 机型校准）；换机型或调参改 unit 模板并重跑 bootstrap。改完 `host-check.sh` 会校验新属性是否齐、格式合法、两层 `High=Max` 且 `MOSS_HOST_MEMORY_HIGH=MAX`。改 `moss-portal.service.in` 后只在主机重跑 bootstrap 不会重启门户（`bootstrap.sh` 只装 unit + `daemon-reload`），必须再 dispatch 部署或 `systemctl restart moss-portal.service`，否则运行中的门户仍用旧环境变量、新 Host 仍写旧限额。
- `ProtectControlGroups=false` 放宽了门户对 `/sys/fs/cgroup` 的只读保护：普通 `moss` DAC 只可写委派给它的子树，portal 进程本身仍持有 `CAP_DAC_OVERRIDE`，若门户被攻破，它不应被当作隔离边界（与 ADR 0011 的威胁模型一致）；Principal 子进程在 `setpriv` 时已清空全部 capabilities 且对 cgroup 文件无写权限，不能改限额或逃出本房间。
- 未实现：`systemd-oomd`/PSI 提前杀、CPU/IO 限额、按主机规格自动换算阈值；这些都不在本次范围。
