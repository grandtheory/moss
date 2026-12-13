# v29 SkillMaster 嵌入 · 需求

> 状态：已实现；真实 key 与浏览器验收待补，验证见 [test-plan.md](test-plan.md) 与 [evidence/local-2026-12-13.md](evidence/local-2026-12-13.md)（2026-12-13）。
>
> **2026-12-13 方向调整：改为纯 CLI。** 模型直接用 bash 跑 `skmr`（`skills search` / `skill invoke` / `skill read` / `skill get`）；不再有 `skill_search` 工具与搜索 provider，不再生成别名；官方守则注入固定事实层（第二句补加载方式）；新增客户端卡片插件 `moss-skillmaster-cards`，按命令文本渲染“搜索词 / 技能地址”卡片（与 bash 行并存）；`moss-skillmaster` 还在 `agent/pre-step` 给 DSH 的 skill catalog 提醒补通道边界。**全文凡提到工具、provider、别名、cache、stock 卡片的旧描述，均以本段与验收表为准。**

## 用户与场景

Moss 的两位用户（所有者与受邀同事）在工作台里让 Agent 干活。技能的新建、改版、提交、上线、共享、版本、用量由 SkillMaster 承接；Moss 只负责“按需发现、按需加载”，不再让个人把技能复制到服务器或工作区。

- **现在**：Moss 的 skill 来自 DSH 的 registry + 文件系统 provider。个人目录、项目 `.agents/skills`、插件自带 skill 混在一起；服务器上的个人目录基本是空的，即使放进去也只是一份没有版本与来源的副本。
- **期望**：说“按开发规范走”，模型自己到 SkillMaster 搜到 `code-dev-sop`，用 `skmr skill invoke` 加载正文并执行。会话里看到 bash 行，以及旁边的「搜索 SkillMaster / SkillMaster」单行卡片（查询词、地址、状态）；正文在 bash 结果里，不另做 `Instructions` 卡片。侧边栏能直接进 SkillMaster 控制台。
- **兼容是硬要求**：插件自带的本地 skill（例如 `@nagi-ovo/dsh-visualize` 的 `visualize`）必须继续可用；不允许的是**我们自己**再新建个人本地 skill。

## 范围

### 做

1. **保留插件 skill 的加载路径**：保留 `dsh-skill` registry、stock `dsh-tool-skill` 与所有插件 provider（`skill-office`、`upstream-skills`、CLI app 插件、`@nagi-ovo/dsh-visualize` 等）。插件 skill 的目录、`/name`、`Skill` 卡片行为不变。
2. **只关个人/项目根**：`skill-filesystem` 改为 `includeDefaultRoots: false`，只保留显式的插件目录（`customSkillDirs`）与 runtime 注册。个人 `$DSH_HOME/skills`、`$DSH_AGENTS_HOME/skills`、项目 `.dsh/skills`、`.agents/skills` 不再进入目录。
3. **纯 CLI 搜索**：不注册 SkillMaster provider、不新增工具；模型用 bash 直接跑 `skmr skills search "<任务一句话>"`，地址与描述来自 CLI 输出（版本在 `invoke` 的头部里）。没有搜索就不占目录。
4. **纯 CLI 加载**：模型用 bash 直接跑 `skmr skill invoke <地址>`；裸地址用上次 invoke 钉住的版本，需要固定或换版本时写 `@<版本>`。正文进入 bash 工具结果；子文件按需 `skmr skill read`，整版下载用 `skmr skill get`。
5. **客户端卡片**：`moss-skillmaster-cards` 匹配 `tool/call` 里的 bash 命令，按 `skmr skills search` / `skmr skill invoke` 渲染“搜索词 / 技能地址”卡片；只读命令文本，不解析 CLI 输出。卡片与 bash 行并存，不替换 stock 工具视图。卡片按 DSH 的结束标记显示状态：bash 非零退出、preparation 超时（`[timed out after …]`）、被 kill 显示“失败”；前台等待超时被 DSH 转后台（`[still running after …]`）显示“后台运行”，主动停止（`[stopped: …]`）显示“已停止”。
6. **不再需要 stock 卡片**：SkillMaster 不经过 stock `skill` 工具；stock `skill` 继续只服务插件自带 skill，行为不变。
7. **不再生成别名**：地址原样使用；中文名技能直接按地址搜索与加载。
8. **用户侧先不做**：SkillMaster 不进入 DSH 技能目录，`/` 菜单自然不列；插件 skill 的 `/name` 保持原样。用户侧 `/技能名` 入口后续再做，涉及 SkillMaster 侧改动。
9. **其余 `skmr` 动词不建模**：版本由 CLI 管理——裸地址用上次 invoke 钉住的版本，要别的版本写 `@<版本>`（`skmr skill versions` 可查）；资源文件由模型按需 `skill read` / `skill get`；secret、usage、提交/上线/共享都在 SkillMaster 控制台。
10. **侧边栏入口**：左侧边栏增加“SkillMaster”，点开在主面板内嵌控制台。未登录可在内嵌页完成登录；浏览器策略阻止嵌入时显示新标签打开的降级入口，不留空白页。
11. **凭据由所有者生成**：在 SkillMaster 控制台给 `lijinzhao` 与 `yysstt` 各生成一个 `skm_…`（`skills:read` 即可）。key 放私有部署配置，按 Principal 手动映射；Moss 不建表、不做设置页、不写用户 workspace。没配到的人，`skmr` 退出码 4，模型从 bash 结果如实说明，会话照常。
12. **用量**：加载走 `skmr skill invoke`，由 SkillMaster 记录 invoke 用量；Moss 不另建用量账本。
13. **文档**：新增 ADR（SkillMaster 作为 Moss 个人技能的唯一来源、插件 skill 保持原路径）、架构总览与代码地图同步、本版本三份文档。
14. **提示词加载 SkillMaster 守则**：官方守则五条（`skmr self rule print`）写死进固定事实层提示词（`persona suffix + 215`，紧跟 `moss:session-facts`），由 `moss-skillmaster` 插件注册；只把第二句补成“查到相关的就用 `skmr skill invoke <地址>` 加载”，其余不做命令映射，保留 `skmr skills search` / `skmr auth login` / `skmr help`。MAIN/WORKER/SUBAGENT 共享同一份。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 用户侧 `/技能名` 直接加载 SkillMaster 技能 | 需要目录或自定义 `/skill` 搜索，涉及 SkillMaster 侧改动；本版先做模型侧 | 下一版，和 SkillMaster 的搜索/标签一起做 |
| 把 92 个技能全部注入目录 | 目录 token 与弱相关干扰都不划算；搜索驱动已经覆盖 | 不计划 |
| 删除或重写 stock `dsh-tool-skill` | 会用掉插件 skill 的加载路径与 `visualize` 的兼容性 | 不计划 |
| 导入本机/服务器上的个人 skill | 本次明确只接 SkillMaster 线上 | 需要迁移历史资产时单独做 |
| OAuth 客户端 / GrandTheory 账号打通 | 当前两个用户，手工 key 足够；OAuth 要改 SkillMaster 的客户端注册与同意页 | 用户数增长或需要免手工 key 时 |
| 加密存储 API key 与设置页 | key 由所有者生成并放私有部署配置；明文只在服务器私有环境 | 多用户或安全要求提高时 |
| Moss 自己的技能编辑/提交/上线/共享界面 | 作者面已经在 SkillMaster 控制台；复制一份就是第二个真相 | 不计划 |
| 密钥租约注入（`credentials/lease`） | 租约值不能进模型上下文，需要按技能作用域注入工具执行环境 | 接入需要密钥的技能时 |
| 每个 Agent 的技能安装表 | P0 所有 Agent 用同一份库 | 需要按 Agent 差异化时 |
| 修改 SkillMaster 仓的 framing 策略 | 先验证 console 能否被 Moss 嵌入；被拦再开独立单元放行 | 真实浏览器验证失败时 |
| 离线目录 / 无网时用旧目录 | 技能是 SkillMaster 的事实；CLI 的版本钉住只服务已加载正文 | 有明确离线场景时 |
| 公开库发现 / 跨用户共享 | P0 只搜调用者自己的库 | 需要市场式发现时 |
| 把 `versions` / `read` / `stat` 等其余 CLI 动词做成工具或卡片 | 正常加载不需要；资源文件用 `skmr skill read` / `skill get` | 有明确使用场景时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/moss-skillmaster.mjs`（新增：固定事实层守则 section + pre-step catalog 边界 + Session 沙箱写权限） | 否 | DSH Host、主/子 Agent |
| `web/src/moss-skillmaster-cards/`（新增：client 卡片） | 否 | Web 工作台 |
| `web/src/moss-skillmaster-panel/`（新增：client 面板） | 否 | Web 工作台 |
| `web/src/cordis.patch.yml` | 是（profile 装配，v28 同时在改） | 所有会话 |
| `web/src/install-profile.mjs` | 是（插件安装清单，v28 同时在改） | 部署、所有 profile |
| `web/src/moss-session-prompt.mjs`（不再含 `skill_search`；技能事实由插件在固定事实层注入） | 否 | 所有 Agent 提示词 |
| `core/harness`（`DshWebHost` 注入 key / `SKILLMASTER_HOME`、`MossConfig` 解析 key map、`HostEnvironment` scrub） | 是（Host 运行时） | Host、部署 |
| `core/portal`（`MossPortalProperties` 透传配置） | 否（portal） | Host、部署 |
| 私有部署配置（`portal.env` 的 key 映射） | 是（部署面，不入公开仓） | 部署、两位用户 |
| `core/harness/src/main/resources/tool-catalog.json`（不改，保持 55 项） | 是（工具面基线） | Tool Guard、测试 |
| `docs/versions/v29-skillmaster-embed/*` | 否 | 交付文档 |
| `docs/decisions/0031-*.md`（新增） | 否 | 决策记录 |
| `docs/architecture/overview.md`、`code-map.md` | 否 | 架构事实 |

不改 `core/domain`、不建表；key 映射是私有部署配置 + portal 注入，不是新的领域模型。

## 多面对应

| 操作 | 界面 | DSH 模型面 | SkillMaster 面 |
|---|---|---|---|
| 用插件自带 skill | stock `Skill <名字>` / `Instructions` 卡片 | stock `skill`（目录已有） | 不经过 |
| 找 SkillMaster 技能 | bash 行 + 「搜索 SkillMaster」卡片 | bash `skmr skills search` | 自己的库 |
| 加载 SkillMaster 技能 | bash 行 + 「SkillMaster」卡片 | bash `skmr skill invoke <地址>` | 自己的库 |
| 读技能子文件 | bash 行（不建卡片） | bash `skmr skill read <地址> <路径>` | 自己的库 |
| 管理技能生命周期 | 侧边栏内嵌 console | 不提供 | SkillMaster 控制台 |
| 配置 key | 不提供（所有者部署时配） | 不提供 | 控制台 `/account/keys` |
| 看用量 | 内嵌 console / SkillMaster 页面 | 不提供 | `skmr usage`、控制台 |
| 读技能资源文件 | bash 行 | bash `skmr skill read` / `skill get` | 随命令读取或下载 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 插件自带 skill 继续可用：`@nagi-ovo/dsh-visualize` 的 `visualize` 出现在目录里，`skill` 能加载，卡片与今天一致 | 本地真实 Host 走查（装 `visualize`）+ 单元测试 | T1 |
| A2 | 个人/项目根被关掉：工作区 `.agents/skills` 放一个测试技能，目录里不出现；`$DSH_HOME/skills` 同样不出现 | 本地真实 Host 走查 + 生成 profile 的 `dsh --dump-config` 检查 | T2 |
| A3 | 模型用 bash 执行 `skmr skills search "<一句话>"`，输出含正确地址与描述；不新增 Moss 工具；客户端卡片显示搜索词 | 单元 + 本地 Host + 真实 key 走查 | T3 |
| A4 | `skmr skill invoke` 的 bash 行旁有客户端卡片，显示技能地址（命令带版本时一并显示）；正文进入 bash 工具结果；SkillMaster 不经过 stock `skill`，不使用 stock Skill 卡片 | 浏览器走查 | T4 |
| A5 | 裸地址加载按上次 invoke 钉住的版本；会话中途发布新版本不改变已加载正文；要新版本时用 `@<版本>`（`skmr skill versions` 可查）显式加载 | 本地走查 + 真实 key | T5 |
| A6 | 中文名技能直接用地址（如 `lijinzhao/博主筛选评估`）搜索与加载；不需要别名，不会出现 invalid skill name | 本地走查 | T6 |
| A7 | SkillMaster 不进入 DSH 技能目录，`/` 菜单自然不列；插件 skill 的 `/name` 不受影响 | 浏览器走查 | T7 |
| A8 | 未配置 `SKILLMASTER_API_KEY` 时 `skmr` 退出码 4；卡片显示“失败”；模型如实说明凭据不可用；会话不崩，插件 skill 仍可用 | 单元 + 本地 Host 走查 | T8 |
| A9 | 主机没有 `skmr`、或 API 超时/5xx 时，bash 结果带明确错误；卡片按 DSH 结束标记显示：非零退出、preparation 超时（`[timed out after …]`）、被 kill 为“失败”，前台等待超时被转后台（`[still running after …]`）为“后台运行”，主动停止（`[stopped: …]`）为“已停止”；会话不崩；恢复后下一次调用成功 | 故障注入测试 | T9 |
| A10 | 侧边栏出现“SkillMaster”入口；点击后主面板显示控制台；未登录可在内嵌页完成登录并回到控制台；被浏览器策略阻止时显示新标签打开的降级入口 | 真实浏览器走查（含未登录态） | T10a、T10b |
| A11 | 加载一次后，SkillMaster 用量新增一次 invoke（`skmr usage --skill <地址>` 可查） | 真实 API 走查 | T11 |
| A12 | `skmr skill read <地址> <路径>` 能读到子文件；需要整版时 `skmr skill get <地址>@<版本> --all --into <目录>` 落到 Principal home，普通文件工具能读到 | 本地走查 | T12 |
| A13 | 两个 Principal 各用自己的 key；key 映射按 displayName 命中，互不串；换人后 bash 里的 `skmr` 用的是对方的 key | 本地双用户配置走查 | T13 |
| A14 | `python3 scripts/check_docs.py` 退出 0；`node --test web/test/*.test.mjs` 全绿；`mvn -B -f core/pom.xml verify` 绿（本机无 Docker 的 PG 用例记为未执行，由 CI 补） | 命令退出码 | T14 |
| A15 | MAIN/WORKER/SUBAGENT 的固定事实层提示词都含 SkillMaster 官方守则五条（第二句按接入增补加载方式，保留 `skmr skills search` / `skmr skill invoke` / `skmr auth login` / `skmr help`）；守则由 `moss-skillmaster` 插件注册 | 单元测试 + 真实 Host system prompt 走查 | T15 |
| A16 | DSH 注入的 skill catalog 提醒末尾带通道边界：列出的是本机技能，SkillMaster 结果不在其中、用 `skmr` 加载；目录内容不变，重复经过不叠加 | 单元测试 + 真实轮次 | T16 |

观测指标（不设数字门槛，只看可追踪）：搜索命中率、`skmr` 调用次数与失败次数（退出码非 0）、卡片命中数、iframe 降级次数。

## 依赖与前置

- SkillMaster 生产 API 可从 Moss 主机出站访问；`lijinzhao` 与 `yysstt` 各有 `skills:read` 的 API key。
- `skmr` 由构建/部署按 `deploy/skmr.env` 钉住并安装到 `/usr/local/bin`（下载时校验 SHA-256；Host 子进程强制 `SKILLMASTER_AUTO_UPDATE=0`），所有 Principal 的 UID 都能执行；Host 给 `skmr` 设 `SKILLMASTER_HOME=<Principal home>/skillmaster`，状态不写 workspace。
- 私有部署配置里有一份手动映射：Principal displayName（OIDC `name`，不是登录用户名）→ `skm_…`。没命中的 Principal 不注入 key，`skmr` 以退出码 4 失败，不猜、不回退。
- `skmr skills search` 返回地址与描述；`skmr skill invoke` 的输出带 `address` / `version` 头；子文件用 `skmr skill read`，整版用 `skmr skill get <地址>@<版本> --all`。Moss 不解析输出、不落 cache。
- `dsh-tool-skill` 在 `agent/pre-step` 注入本机技能目录的 `<system-reminder>`；`moss-skillmaster` 在它之后补一句 SkillMaster 通道边界，避免模型把 SkillMaster 地址传给 stock `skill`。
- 插件 skill 的兼容性由 `ctx.skills.registerProvider` / runtime 注册保证；`@nagi-ovo/dsh-visualize` 已确认使用该路径，不依赖文件系统根。
- 关闭个人/项目根需要覆盖 stock `standard` preset 里的 `skill-filesystem` 配置（`includeDefaultRoots:false`，保留 `customSkillDirs`）；`install-profile.mjs` 在装配时从 DSH 安装包生成 override，读不到就 fail-closed。
- SkillMaster 控制台文档允许被 `https://moss.skillmasterai.com` 嵌入；第 2 关用真实浏览器验证登录态。被拦时 A10 的降级路径成立，跨仓放行另开单元。
- v28 同时在改 `web/src/cordis.patch.yml`、`web/src/install-profile.mjs` 与 `MossWeb*`；本分支可并行开发，合并顺序为 v28 先合、v29 再 rebase。v29 不改 `tool-catalog.json`（保持 55 项）。
- 本机没有 Docker：PG 用例在本地记为“未执行”，不冒充通过；本版预计不新增迁移。
- 所有者确认本需求后锁定；第 2 关再定界面细节。
