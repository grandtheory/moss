# 0031 · SkillMaster 承接个人技能，插件自带技能保留原 provider

- 状态：接受（2026-12-13；含同日两次调整）
- 日期：2026-12-13
- 关联：[v29 需求](../versions/v29-skillmaster-embed/prd.md)、[0001](0001-security-boundary.md)、[0013](0013-personal-workbench-contract.md)

## 背景

Moss 今天的 skill 来自 DSH 的 registry 与 `dsh-skill-filesystem`：项目 `.dsh/skills`、`.agents/skills`、Principal 的 `$DSH_HOME/skills` 与 `$DSH_AGENTS_HOME/skills` 都会被扫进目录。个人技能因此只是服务器上的一份副本，没有版本、来源、共享或用量。

同时，**插件会自带 skill**，而且不是放在这些文件系统根里：

- `@nagi-ovo/dsh-visualize` 在 `src/index.ts` 里用 `ctx.skills.registerProvider(...)` 注册 `visualize`；
- `@deepseek-ai/dsh-skill-office`、`@deepseek-ai/dsh-upstream-skills` 与 CLI app 插件也各自注册 provider 或 runtime skill。

所以“关掉本地 skill”不能等于“关掉 registry 或 `dsh-tool-skill`”，否则 Visualize、Office 与飞书/钉钉入口一起失效。

约束：

- SkillMaster 是个人技能的唯一生命周期来源；Moss 不再让用户往服务器或工作区丢个人 skill。
- 插件自带 skill 必须继续可用，且加载交互与今天一致。
- SkillMaster 库有 92 个 live 技能；全量注入目录会带来 token 成本与弱相关干扰。
- 当前只有两位用户；每人一把 API key 可以接受，OAuth/SSO 后置。
- 侧边栏要能进 SkillMaster 控制台；控制台登录是浏览器会话，和运行时的 API key 是两套。

候选方案：

- **A**：把 SkillMaster 库全部注册成 provider，92 个进目录。简单，但目录太重，拒绝。
- **B**：用自定义 `skill` 工具替换 stock `dsh-tool-skill`。卡面可控，但会切断插件 skill 的加载路径与 `/name`，拒绝。
- **C**：定时把 SkillMaster 技能同步成本地文件，交给 stock provider。快，但引入第二份真相与陈旧版本，拒绝。
- **D**：保留 registry 与 stock `skill`，只关个人/项目根；加一个搜索驱动的 SkillMaster provider，搜索结果进入目录后由 stock `skill` 加载；插件 skill 不动。曾被采用，2026-12-13 调整后只保留其兼容部分。
- **E**：一个 meta-skill 教模型跑 `skmr`。当时因“加载显示成 bash 行、主机要替每个用户登录 CLI”被拒；2026-12-13 调整后改用纯 CLI（登录改由注入的 API key），卡片作为附加。

## 决定

采用 **D 的兼容部分（保留 registry / stock `skill` / 只关默认根）+ 纯 CLI 加载**。2026-12-13 的两次调整已取代 D 的搜索 provider、`skill_search`、别名与 cache；下文第 3–6、9 条按调整后的最终形态写。

1. **保留 stock 装配**：`dsh-skill`、`dsh-tool-skill` 与所有插件 provider 不动。插件 skill 的目录、`/name`、`Skill` 卡片与折叠行为保持今天的样子。
2. **只关个人/项目根**：`skill-filesystem` 设 `includeDefaultRoots: false`，只保留显式 `customSkillDirs`（插件自带目录）与 runtime 注册。个人 `$DSH_HOME/skills`、`$DSH_AGENTS_HOME/skills`、项目 `.dsh/skills`、`.agents/skills` 不再出现。覆盖 `preset-standard` 由 `install-profile.mjs` 在装配时优先用 `dsh --dump-default-config` 生成（只合成 bundle 层；传了 `--dsh-root` 时再回退到已安装包的 `presets/standard.patch.yml`），不手抄上游 config；读不到源或 `skill-filesystem` 行就 fail-closed。
3. **纯 CLI 搜索**：不注册 SkillMaster provider、不新增工具；模型用 bash 跑 `skmr skills search "<任务一句话>"`，地址与描述来自 CLI 输出。没有搜索就不占目录。
4. **纯 CLI 加载**：模型用 bash 跑 `skmr skill invoke <地址>`；裸地址用上次 invoke 钉住的版本，`@<版本>` 固定或切换。正文进入 bash 工具结果；子文件用 `skmr skill read`，整版用 `skmr skill get`。Moss 不解析输出、不落 cache。
5. **不生成别名**：地址原样使用；中文名技能直接按地址搜索与加载。
6. **凭据**：所有者给每位用户在 SkillMaster 控制台生成 `skm_…`（`skills:read`），放私有部署配置的 Principal→key 手动映射；Host 启动时注入 `SKILLMASTER_API_KEY` 与 `SKILLMASTER_HOME=<Principal home>/skillmaster`。Moss 不建表、不做设置页。
7. **侧边栏**：加“SkillMaster”入口，主面板内嵌控制台；控制台登录在它自己的页面里完成，与运行时的 API key 是两套。被拦时显示“在新标签打开”的兜底，不做状态条。
8. **用户侧 `/技能名` 后置**：本版 SkillMaster 候选对用户面不可见；插件 skill 的 `/name` 不受影响。
9. **固定事实层守则**：官方守则五条（`skmr self rule print`）写死进固定事实层提示词（`persona suffix + 215`，紧跟 `moss:session-facts`），由 `moss-skillmaster` 注册 `moss:skillmaster-rules` section；MAIN/WORKER/SUBAGENT 共享。只把第二句补成“查到相关的就用 `skmr skill invoke <地址>` 加载”，其余不做命令映射。插件还在 `agent/pre-step` 给 DSH 的 skill catalog 提醒补一句通道边界（SkillMaster 结果不在本机目录里，用 `skmr` 加载）。v28 的冲突优先级把公共层排在最后，守则是平台硬约束，因此与固定事实同层。
10. **CLI 随构建钉住**：`skmr` 是外部二进制，版本与各平台 tarball（linux amd64/arm64、darwin amd64/arm64）的 SHA-256 钉在 `deploy/skmr.env`；构建时下载校验并随发布产物分发；deploy 下载 artifact 后先 `chmod +x` 再校验版本，bootstrap/deploy 校验后原子装到 `/usr/local/bin/skmr`。Host 子进程强制 `SKILLMASTER_AUTO_UPDATE=0`：升级走发布与测试门，不在 Host 里静默换二进制。

## 理由

- **兼容优先**：插件 skill 走 registry 的 runtime/provider 路径，关个人/项目根不会碰它们；`visualize` 就是这条路径的现成证据。
- **一个事实源**：个人技能只在 SkillMaster；Moss 不复制、不缓存可编辑的 skill，模型用 `skmr` 每次按需取正文。
- **CLI 零适配**：模型直接用 bash 跑 `skmr`，Moss 不注册 provider、不解析输出、不维护候选；CLI 升级不需要改插件代码。
- **附加卡片**：`moss-skillmaster-cards` 只读 `tool/call` 的命令文本，渲染搜索词/技能地址；stock `skill` 与它无关，加载显示仍是 bash 行旁的一张附加卡片。
- **凭据分层**：运行时的 API key 给 Agent，控制台登录给人在浏览器里管理技能；两者混用会带来权限与审计问题。

## 后果

- `skmr` 由 bootstrap/deploy 按 `deploy/skmr.env` 安装到 `/usr/local/bin`，所有 Principal UID 都能执行；Host 设 `SKILLMASTER_HOME=<Principal home>/skillmaster`，CLI 状态不写 workspace。CLI 升级需要改 pin 并重跑发布，不会自更新。
- 关闭个人/项目根需要覆盖 stock `preset-standard`：`install-profile.mjs` 用 `dsh --dump-default-config`（只合成 bundle 层，不会读到上一轮在 profile 里留下的 override）生成 override；传了 `--dsh-root` 时可回退到已安装包的 `presets/standard.patch.yml`。部署脚本只传 `--dsh-command-json`，失败即 fail-closed。上游升级自动继承，不再手抄 136 行。
- 固定事实层守则的正文是写死的；SkillMaster 升级守则时要重跑 `skmr self rule print` 并同步，不是运行时拉取。
- 中文名直接用地址搜索与加载，不生成别名。
- 控制台第一次打开可能是登录页；用户需要登录一次。SSO/账号打通后置。
- 用户侧 `/技能名`、密钥租约、每 Agent 安装表都不在本版。
- 私有部署配置多一份 Principal→key 映射；key 泄露风险由私有环境与日志脱敏承担。

## 2026-12-13 调整：改用纯 CLI（原候选 E）+ 客户端卡片

需求方复盘后改变了取舍：优先“CLI 升级零适配”，接受加载显示为 bash 行，另加一个客户端插件把 `skmr` 的 search/invoke 渲染成卡片。原 E 被拒的两点不再成立或已被接受：

- **登录**：不再让主机替每个用户登录 CLI；运行时用注入的 `SKILLMASTER_API_KEY`（`skmr` 优先读它），`skmr auth login` 只作为官方守则里的兜底。
- **bash 行**：接受。卡片是**附加**的，不替换 stock 工具行；`tool.call.toolview` 按工具名 keyed，选择性替换 bash 渲染不可行。

据此，上文 D 的第 3–6、9 条被取代：

3'. 不注册搜索 provider，不新增 `skill_search`；模型直接用 bash 跑 `skmr skills search "<任务一句话>"`。
4'. 加载用 `skmr skill invoke <地址>` 直接执行（裸地址用上次 invoke 钉住的版本，`@<版本>` 固定或切换），正文进入 bash 工具结果；子文件用 `skmr skill read`，整版用 `skmr skill get`。
5'. 不再生成别名；搜索输出给地址与描述，版本在 invoke 头部。
9'. 官方守则五条注入固定事实层（`persona suffix + 215`），只把第二句补成“查到相关的就用 `skmr skill invoke <地址>` 加载”。

新增：

11. **客户端卡片**：`moss-skillmaster-cards` 匹配 `tool/call` 的 bash 命令，按 `skmr skills search` / `skmr skill invoke` 渲染“搜索词 / 技能地址”卡片；只读命令文本，不解析 CLI 输出，CLI 升级不需要改它。卡片与 bash 行并存。
12. **CLI 固定**：服务侧在 Host 子进程环境固定 `SKILLMASTER_AUTO_UPDATE=0`、`SKILLMASTER_REPORT=0`；CLI 版本由 `deploy/skmr.env` 钉住。
13. **沙箱写权限**：DSH 的 bash 沙箱默认 `workspace-write`，Principal home 在 workspace 外会被拒写。`moss-skillmaster` 在 `agent/created` 时用 `sandboxPolicy.registerWritableRoot(session, ...)` 追加 Principal home；Host 再把 `SKILLMASTER_HOME` 指到其中的 `skillmaster` 目录，保证凭据与版本钉住可写；授权仍在该 Principal 的 UID 边界内，不扩大成全局可写。

## 2026-12-13 调整二：用法说明并入守则 section

真实走查发现：模型跑完 `skmr skills search` 后，会把结果里的 `owner/name` 地址直接传给 stock `skill` 工具（`skill({name:"lijinzhao/web-design"})`），得到 `invalid arguments: invalid skill name`。官方守则只写了“什么时候搜、什么时候跑 `skmr help`”，没写“搜索之后怎么加载”；模型只能在两套都叫 skill 的入口里猜。

决定：SkillMaster 的用法只放一个家——`moss:skillmaster-rules` section。官方五条逐字保留，只把第二句补成“先搜；查到相关的就用 `skmr skill invoke <地址>` 加载，没有查到就按常规继续”。读取方式由 `invoke` 头部 `permissions` 与技能正文告知，编辑管理由官方第三句（`skmr help`）承担；不另加使用说明小节。不在 `moss-session-prompt` 的 facts 或别处再写 SkillMaster 事实。

这是行为约束而非硬拦截：模型若仍猜错，`skill` 工具照旧报错；要硬拦截只能改 DSH 的 `skill` 工具或恢复 provider，均不在本版。

补充（同日）：真实轮次里模型仍会先试一次 stock `skill`，原因是 DSH 的 `dsh-tool-skill` 在 `agent/pre-step` 注入 skill catalog 的 `<system-reminder>`，末尾命令“任务提到或匹配 skill 就先调 `skill` 工具”。这条提醒只列本机技能，却把模型推向 SkillMaster 地址。`moss-skillmaster` 因此在 pre-step 的 `next()` 之后给该消息追加一句通道边界（保留目录、幂等）：SkillMaster skills are not listed here，加载用 `skmr skill invoke`。改写只影响之后注入的消息，历史会话的旧提醒仍在。真实轮次复测：加边界后模型直接 `skmr skills search` → `skmr skill invoke` → `skmr skill read`，不再尝试 stock `skill`。
