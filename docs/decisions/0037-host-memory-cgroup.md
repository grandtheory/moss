# 0037 · 每 Principal UID（Host 与会话 runtime）的 cgroup v2 内存限额与门户整组兜底

- 状态：已接受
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

- **A. 只加整组上限**：`moss-portal.service` 设 `MemoryHigh/MemoryMax/MemorySwapMax` + `OOMPolicy=continue`。零代码，能阻止整机假死；但所有 Principal 共享一个上限，单个用户吃满会拖慢其他人和门户本身，只能靠内核“杀最大进程”兜底。
- **B. 全局共享池 + 每 Principal UID 子 cgroup（选中）**：在 A 的基础上，把同一 Principal UID 的 Host、会话 runtime 及其所有子进程放进独立子 cgroup 并设 `memory.high/max/swap.max`。单个用户失控只在自身 cgroup 内被杀；空闲用户的限额不预留内存，全局池仍弹性共享。
- **C. B + `systemd-oomd` 按 PSI 提前杀**：更早触发，但主机未装 oomd，且 `memory.high` + `memory.max` 已把爆炸半径关进每个 Host；收益边际，留作后续选项。
- 硬件侧另把 `moss-prod` 从 2C4G 升到 2C8G（2026-12-21），给多 Host 与正常重任务留余量。加内存只提高容量，不改变“无上限的单任务可以吃光整机”的根因，所以不能替代本决策。

## 决定

1. **unit 层**（`deploy/online/moss-portal.service.in`）：
   - `Delegate=yes` + `DelegateSubgroup=init.scope`：把 unit 根 cgroup 委派给 `moss`，并把门户主进程放进 `init.scope`，使委派根没有直接进程，才能把 memory 控制器下发到子 cgroup（cgroup v2 no-internal-process 约束）。
   - `ProtectControlGroups=false`：放开 `/sys/fs/cgroup` 的只读挂载。普通 `moss` DAC 只可写委派给它的子树（其余文件仍属 root）；门户自身仍持有 `CAP_DAC_OVERRIDE` 等能力（ADR 0011），因此不把 `ProtectControlGroups=false` 当作门户失陷后的隔离边界；降权后的 Principal 子进程没有任何 caps，对 cgroup 文件无写权限。
   - `OOMPolicy=continue`：子进程被 cgroup OOM 杀不会停门户；Host 进程死亡后，用户下次进入 `/` 或 `/portal/enter` 时由 `HostManager` 自动重启。
   - 整组兜底（2C8G 预设）：`MemoryHigh=5.5G`、`MemoryMax=6.5G`、`MemorySwapMax=512M`，给 OS 与 support 服务留约 1.5G（portal 自身计入 6.5G 子树内）。
2. **每 Principal UID 子 cgroup**（`core/adapters/dsh` 的 `HostCgroup.java` + `SetprivLauncher`）：
   - 配置来自 unit 环境变量：`MOSS_HOST_CGROUP_ROOT=/sys/fs/cgroup/system.slice/moss-portal.service`、`MOSS_HOST_MEMORY_HIGH=3G`、`MOSS_HOST_MEMORY_MAX=4G`、`MOSS_HOST_MEMORY_SWAP_MAX=256M`。`MOSS_HOST_CGROUP_ROOT` 为空则关闭并忽略其余三个变量（本地开发、macOS、staging 不受影响）；设置后三个限额都必填，取值是带可选 `K`/`M`/`G` 后缀的正整数（1024 进制），且 HIGH 不得大于 MAX。配置非法在门户启动即失败（fail-fast）；目录、权限或写入失败在 Host 启动时 fail-closed（拒绝启动 Host），不静默退化为无限额。
   - 按 Principal UID 汇总：同一 UID 的 Host、会话 runtime 与它们的全部工具子进程共享一个 `host-<uid>` 父 cgroup（写 `memory.high/max/swap.max` 并在 `cgroup.subtree_control` 启用 `memory`）；每个受管进程另占一个 `host-<uid>/lease-<uuid>` 子 cgroup，父级限额对整个子树生效。在 `setpriv` 命令外包一层 `sh -c 'echo $$ > "$0" || exit 1; exec "$@"'`，让即将 exec 的同一 PID 在 exec 前进入自己的 lease，失败立即退出。
   - 每个进程退出（或启动失败）只清理自己的 lease：写 `cgroup.kill`（内核 ≥ 5.14；更老内核回退为按 `cgroup.procs` 发 SIGKILL）清掉遗留后代，等待成员退出（最多 500ms）后尽力删除空目录；同一 UID 最后一个 lease 释放后再尽力删除父目录。删除失败只记日志，下次启动复用并重写限额；并发/先后退出不会误删其他进程正在使用的目录。
3. **校验与运维**：`deploy/online/host-check.sh` 在部署前校验 Delegate/DelegateSubgroup/OOMPolicy/ProtectControlGroups 的期望值、整组内存上限是正数且 High≤Max、四个 `MOSS_HOST_*` 的生效值（`portal.env` 覆盖 unit `Environment=`）非空且格式合法（ROOT 等于 unit cgroup 路径、内存值可解析、High≤Max），以及 cgroup v2 memory 控制器可用；`deploy/online/README.md` 记录阈值、journal 日志（`Host cgroup ready`、清理残留/失败日志）与观测方式（`host-<uid>/memory.current`、`memory.events`）。

## 理由

- **为何选 B（全局限额 + 每 Principal UID 天花板）而不是只做 A**：全局限额只能决定“整组到顶后杀谁”，单用户重任务仍会让其他人的 Host 与门户本身先被 `memory.high` 拖慢；每 Principal 上限把“谁失控”与“谁被杀”对齐到同一 Principal。限额是天花板而非预留，空闲用户的额度不会被切走，全局 5.5G/6.5G 仍是共享池。
- **为何每 Principal 是 3G/4G 而不是更低**：8G 机器上 OS 与 support 服务约 1.5G（portal 自身计入 6.5G 子树内），全局硬顶 6.5G；单用户空闲时可用到 4G，既覆盖 2026-12-21 那种 3.15G 的合法重任务，也保证单个用户最多占全局约六成，不把其他人挤死。当前 Hermes 0.23 容器已停；若未来恢复它们，需要先复核 1.5G 的外部余量假设。
- **为何用 cgroup 委派而不是容器/外部守护进程**：现有 Host 已是主机进程 + `setpriv`（ADR 0011）；cgroup v2 委派无需新增服务、无需 root sudo 规则、无额外镜像，且 kernel 强制执行不可绕过。`systemd-run` 需要 root 或 D-Bus 权限，门户以 `moss` + 有限 caps 运行，不具备也不应具备该权限。
- **为何 `DelegateSubgroup=init.scope`**：cgroup v2 要求启用 `subtree_control` 的 cgroup 不能同时持有直接进程；门户主进程留在 `init.scope` 后，委派根为空，子 cgroup 才能创建并生效（已在主机 systemd 255 上实测）。
- **被否掉的选项**：只做 A 无法隔离 Principal；C（oomd）需要新增系统包且在当前阈值下提前杀不是主要矛盾；把重任务一律放进容器会大幅改动现有文件隔离与启动链路（ADR 0011/0012）。

## 后果

- 单个 Principal 的总内存超过 4G 会被内核在该 UID 的 cgroup 内杀掉占用最大的进程（通常是失控的 python/tool 进程）；这不会自动保证 `node dsh` 存活。整个 Host 进程若被杀，下次进入 `/` 或 `/portal/enter` 时会自动拉起；这是预期的资源边界，不是故障。
- 阈值写死在 unit 模板（随 8G 机型校准）；换机型或调参改 unit 模板并重跑 bootstrap。改完 `host-check.sh` 会校验新属性是否齐、格式合法且 High≤Max。
- `ProtectControlGroups=false` 放宽了门户对 `/sys/fs/cgroup` 的只读保护：普通 `moss` DAC 只可写委派给它的子树，portal 进程本身仍持有 `CAP_DAC_OVERRIDE`，若门户被攻破，它不应被当作隔离边界（与 ADR 0011 的威胁模型一致）；Principal 子进程在 `setpriv` 时已清空全部 capabilities 且对 cgroup 文件无写权限，不能改限额或逃出本房间。
- 未实现：`systemd-oomd`/PSI 提前杀、CPU/IO 限额、按主机规格自动换算阈值；这些都不在本次范围。
