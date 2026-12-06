# v13 个人工作台与 Agent 契约 · 测试方案

> 状态：契约版本；**无代码，C1–C10 全部未执行。**
>
> 本文件定义未来实现（v14+）必须通过的契约测试；v13 只执行文档/链接/HTML 结构检查。验收以 [`prd.md`](prd.md) 的 A1–A8 为准。

## 1. v13 实际执行的检查

| # | 检查 | 命令 | 期望 |
|---|---|---|---|
| E1 | 文档相对链接 | `python3 scripts/check_docs.py` | 退出 0 |
| E2 | ADR 编号唯一 | `python3 scripts/next_number.py` | 0013–0015 未被占用 |
| E3 | HTML 结构 | `python3` 解析 `data-model.html`；`xmllint` 校验每段 SVG | 无未闭合标签 |
| E4 | 无代码变更 | `git diff --stat origin/main...HEAD` | 只含 `docs/` |
| E5 | 无 CI/CD 部署 | GitHub Actions 无 deploy dispatch | 仅文档检查；不触发 staging/online |

## 2. 未来实现的契约测试（未执行）

| # | 用例 | 对应契约 | 通过标准 |
|---|---|---|---|
| C1 | 个人工作台身份 | ADR 0013 | 用 HumanPrincipal 登录，创建/恢复一个 `surface=personal` 的 Session；没有 AgentPrincipal |
| C2 | 多会话 | ADR 0013 | 同一人并行两个 Session；各自可恢复；互不覆盖 |
| C3 | 文件边界 | ADR 0013/0015 | 只能读自己的 workspace；跨 Principal `cat` 被 POSIX 拒绝 |
| C4 | 技能安装与权限 | ADR 0013 | 安装/停用/回滚一个 SkillInstallation；未授权工具调用被拒绝 |
| C5 | 定时与通知 | ADR 0013 | 创建 Schedule，以人的身份执行；失败产生 Notification；不能越权 |
| C6 | Package 固化 | ADR 0014 | 从个人 Workspace 导出 AgentPackageVersion；manifest 含 definition/skills/pipeline/evals/provenance |
| C7 | 评测门槛 | ADR 0014 | 没有通过的 EvaluationRun，PackageVersion 不能 published；Promotion 被拒 |
| C8 | Promotion 与 ownership | ADR 0014 | 无 business owner 不能 Promotion；test→prod；失败可回滚 |
| C9 | Share vs Reuse | ADR 0014 | Grant 共享同一实例；Reuse 创建新实例（新 owner/UID/workspace）；两者不混 |
| C10 | Session 存储与 lease | ADR 0015 | PG 元数据 + NFS 字节；重启可恢复；跨 Host 无 lease 不能写；旧 fencing token 被拒 |

## 3. 测试环境（未来）

- 本机：只跑文档检查；不冒充隔离验收。
- Linux + root + `setpriv`：C3 的跨 UID 验证。
- 两个人类账号 + 一个 Agent key：C1/C2/C8/C9。
- NFS：C10 需要实际 NAS 挂载；记录 NFS 版本、`flock`/`fsync`/`rename` 结果。
- Tool Guard：打开；C4 需要 allow/deny/ask 三类用例。

## 4. 证据

- v13：链接检查输出、ADR 编号输出、HTML/SVG 校验结果、`git diff --stat`。
- v14+：每条 C1–C10 的命令输出、审计日志、失败与未执行如实记录。
- 未执行不能写成通过；失败必须附最小复现。
