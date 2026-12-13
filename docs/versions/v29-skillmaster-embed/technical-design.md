# v29 SkillMaster 嵌入 · 技术设计

> 输入：[需求](prd.md)、[ADR 0031](../../decisions/0031-skillmaster-personal-skills-with-plugin-compat.md)；界面走查见 [evidence/local-2026-12-13.md](evidence/local-2026-12-13.md) 的截图。
> 本文只写实现形状；决策理由见 ADR 0031。
>
> **2026-12-13 调整：改为纯 CLI。** 模型用 bash 直接跑 `skmr`；`skill_search` 与搜索 provider 已删除，别名机制与 cache 目录不再存在。官方守则五条注入固定事实层（第二句补加载方式）。新增客户端插件 `moss-skillmaster-cards`：匹配 `tool/call` 的 bash 命令，按 `skmr skills search` / `skmr skill invoke` 渲染“搜索词 / 技能地址”卡片，与 bash 行并存；`moss-skillmaster` 还在 pre-step 给 DSH 的 skill catalog 提醒补通道边界。下文标了「历史，D 方案」的小节是调整前设计，已被本段取代。

## 架构

### 组件与边界

```
Moss Portal（GrandTheory OIDC）
  │  私有配置 MOSS_SKILLMASTER_KEYS：Principal displayName → skm_…
  ▼
DshWebHost（每 Principal 一个 DSH 进程）
  ├─ dsh-skill registry（保留）
  │   ├─ skill-filesystem        includeDefaultRoots:false；只留插件目录
  │   └─ visualize / office / upstream-skills / CLI app providers（保留）
  ├─ dsh-tool-skill（保留，stock `skill` 工具；只服务插件 skill）
  ├─ moss-skillmaster：固定事实层守则 section + 给 Session 追加 Principal home 的沙箱写权限
  ├─ moss-skillmaster-cards（client）：按 bash 命令渲染 search / invoke 卡片
  ├─ moss-session-prompt：工具面不再含 `skill_search`
  └─ moss-skillmaster-panel（client）：侧边栏入口 + iframe console
  │
  └─ bash → skmr（每 Principal，SKILLMASTER_API_KEY，状态在 Principal home）
        └─ SkillMaster API（console.skillmasterai.com）
```

两条路径分开：

- **插件 skill**：provider 在插件加载时注册（例如 `@nagi-ovo/dsh-visualize` 的 `src/index.ts:90` 调 `ctx.skills.registerProvider`），stock `skill` 工具按目录加载。关个人/项目根不影响它们。
- **SkillMaster 技能**：模型用 bash 直接跑 `skmr skills search` / `skmr skill invoke`；Moss 不注册 provider、不解析输出。`moss-skillmaster-cards` 只读命令文本，在 bash 行旁渲染查询词/技能地址卡片。

### 数据流（历史，D 方案，已废弃）

1. 模型判断需要 SkillMaster 技能，调用 `skill_search({query})`。
2. 工具跑 `skmr skills search`，再对每条跑 `skmr skill show` 取版本；生成别名与候选，写入该 Agent 的 provider 结果，调用 `invalidate()`。
3. `dsh-tool-skill` 收到 `skills/change`，追加替换目录；模型看到 `Skill <alias>` 候选。
4. 模型调用 stock `skill({name: alias})`。
5. stock 工具走 `ctx.skills.list()` / `get()`；`moss-skillmaster` 的 `get()` 跑 `skmr skill invoke <地址>@<版本>`，再跑 `skmr skill get` 落 cache。
6. stock 工具返回 `{name, provider, resourceBase, content}`；`ui-skill` 渲染 `Instructions` 卡片；工具行在“已完成 · 已调用工具”组里，默认收起。

### 关闭个人/项目根

`skill-filesystem` 的默认根来自 `packages/skill/skill-filesystem/src/index.ts` 的 `includeDefaultRoots`（rank 100–500）。Moss 保留 stock `standard` preset 的 `skill-filesystem` 行，但把配置改为：

```yaml
config:
  includeDefaultRoots: false
  customSkillDirs:
    - !!js .../dsh-agent-preset/skills    # 保留 dsh-doc
```

这需要覆盖 `preset-standard`。按 `packages/preset/agent-preset/skills/dsh-doc/references/compositions.md:51` 的规则，**覆盖会替换完整 `config`**。Moss 不在仓库里手抄这份 config：`web/src/install-profile.mjs` 在装配 profile 时优先跑 `dsh --dump-default-config`（`--dsh-command-json`，部署脚本传 `["dsh"]`；只合成 bundle 层，不读上一轮在 profile 里的 override）；传了 `--dsh-root` 时再回退到该目录下的 `@deepseek-ai/dsh-web-app/presets/standard.patch.yml`；只改 `skill-filesystem.includeDefaultRoots`，把生成的 `preset-standard` override 与模板一起用临时文件 + rename 原子写入 profile 的 `cordis.patch.yml`。读不到源或找不到该行时安装失败，不用旧副本。Moss 的子 Agent preset（`web/src/cordis.patch.yml` 的 `preset-moss-subagent`）直接在静态 patch 里把 `includeDefaultRoots` 设为 `false`，并挂 `moss-skillmaster`；子代理只保留 provider 技能与 SkillMaster，`dsh-doc` 这类目录技能只给主 agent（静态 YAML 校验不接受 `!!js` 路径表达式）。

插件 provider 不受影响：`dsh-skill-office`、`dsh-upstream-skills`、`@nagi-ovo/dsh-visualize` 与 CLI app 插件仍然注册；`dsh-agent-preset` 的 `skills/` 仍通过 `customSkillDirs` 保留。

## 数据模型（历史，D 方案，已废弃）

不新增数据库表、不改 `core/domain`。三类状态：

| 状态 | 位置 | 生命周期 | 说明 |
|---|---|---|---|
| 搜索结果候选 | Host 进程内存：`Map<agent.id, Candidate[]>` | 每次 `skill_search` 替换该 Agent 的结果；`agent/disposed` 清理 | 每 Agent ≤5 条；`invalidate()` 后目录重算 |
| 已加载技能文件 | `<DSH_HOME>/cache/skillmaster/<alias>-<地址哈希>/<版本>/` | 成功加载后保留当前版本；旧版本删除 | digest 版本目录名用 `v-<哈希>`；`skmr skill get` 的 `.skillmaster/metadata.json` 一并保留 |
| Principal → API key | 私有部署配置 `MOSS_SKILLMASTER_KEYS` | 进程启动读取；改配置需重启 | 不入公开仓、不写用户 workspace |

候选形状（对应 `packages/skill/skill/src/index.ts:59` 的 `SkillCandidate`）：

```ts
{
  name: alias,                    // kebab-case，stock `skill` 只收这个语法
  description: ([address, desc].filter(Boolean).join(' · ')).slice(0, 300),
  invocation: { modelInvocable: true, userInvocable: false },
  source: 'skillmaster',
  provider: 'skillmaster',
  rank: 700,                      // 插件 skill（≤600）同名时优先
  locator: { address, version, alias },
}
```

别名：`aliasFor(address)` 取地址最后一段；匹配 `isSkillName`（`packages/skill/skill/src/index.ts:37`）就直接用，否则 `sm-${sha256(address).slice(0,8)}`。同一批结果内重名再加 4 位哈希。

## 接口

### 运行方式（纯 CLI）

`web/src/moss-skillmaster.mjs` 只做三件事：

1. 注册固定事实层 section `moss:skillmaster-rules`（官方五条，第二句补加载；见「提示词」）；
2. 在 `agent/pre-step` 的 `next()` 之后，给 `source.kind === 'skill-catalog'` 的消息末尾补通道边界（幂等）；
3. 在 `agent/created` 时为 Session 授权 Principal home 写权限（`sandboxPolicy.registerWritableRoot`，物理路径），让 `skmr` 能写凭据与版本钉住。

模型通过 bash 直接运行 `skmr`：

- 搜索：`skmr skills search "<任务一句话>"`；
- 加载：`skmr skill invoke <地址>`（裸地址用上次 invoke 钉住的版本，`@<版本>` 固定或切换）；
- 子文件：`skmr skill ls` / `skmr skill read <地址> <路径>`；整版下载 `skmr skill get ... --all --into`；
- 编辑管理：`skmr help` / `skmr <命令> --help`。

Moss 不注册 provider、不新增工具、不解析输出、不维护候选或 cache；CLI 升级不需要适配。

### stock `skill`

不变。`skill` 仍按名字加载本机/插件技能；SkillMaster 不经过它，也不出现在会话技能目录。`dsh-tool-skill` 的 catalog 提醒由上面的 pre-step 改写补边界。

### 凭据

- `MossConfig` 增加 `Map<String,String> skillmasterKeys`；`parse()` 读 `MOSS_SKILLMASTER_KEYS`（JSON 对象；Jackson `ObjectMapper` 已在 harness 依赖里）。`MossPortalProperties.toMossConfig()` 透传。
- `DshWebHost.startProcess` 在 `childEnvironment()` 之后按 `identity.principal().displayName()` 取 key，`env.put("SKILLMASTER_API_KEY", key)`。**必须在 scrub 之后**：`HostEnvironment.scrub` 会删掉含 `API_KEY` 的键，也会删掉整张 `MOSS_SKILLMASTER_KEYS`，避免 Host 读到其他 Principal 的 key。
- 同时 `env.put("MOSS_PRINCIPAL_HOME", location.homeRoot().toString())`，供 `moss-skillmaster` 在 `agent/created` 授权 Session 写根；`HOME`/`XDG_*` 由 `childEnvironment` 统一设置，`SKILLMASTER_HOME` 指到其中的 `skillmaster`。
- `DshWebHost.startPumps` / `redact` 把当前 Principal 的 key 值加入替换列表（`line.replace(key, "***")`），避免 stderr 泄漏。
- 映射未命中：不注入 key；`skmr` 以退出码 4 失败，模型从 bash 结果得到“凭据不可用”；stock `skill` 对未知名字仍返回 `SKILL_NOT_FOUND`；插件 skill 正常。
- 同时无条件注入 `SKILLMASTER_HOME=<Principal home>/skillmaster`：隔离模式（macOS 读 `$HOME`）与非隔离 staging（继承 HOME 不在沙箱可写根）都能把凭据/版本钉住落在 `registerWritableRoot` 授权的目录里。
- 2026-12-13 hotfix：DSH 的 bash 工具只注入 `DSH_*`，Host 进程环境不会进模型 shell。`moss-skillmaster` 在 `agent/created` 把 key 写到 `<SKILLMASTER_HOME>/api.key`（0600，无 key 时删除），并通过 shellEnv 注册 `DSH_SKILLMASTER_HOME`；`/usr/local/sbin/skmr` wrapper 优先用它（隔离模式回退 `$DSH_HOME`）读取该文件并设置 `SKILLMASTER_API_KEY`/`SKILLMASTER_HOME`；真实二进制仍在 `/usr/local/bin/skmr`。

### 侧边栏面板

`web/src/moss-skillmaster-panel/`（client 插件）：

- `package.json` 的 `dsh.client.platform: "web"`，`inject` 至少 `@deepseek-ai/dsh-client-ui-renderer`、`@deepseek-ai/dsh-client-ui-layout`、`@deepseek-ai/dsh-client-ui-sidebar`、`@deepseek-ai/dsh-client-ui-primitives`。
- `client.js` 注册（模板：`web/src/moss-workbench-client/client.js` 的 `main` 与 `sidebar.panellist`）：

```js
ctx.slots.inject('sidebar.panellist', () => ctx.slots.register({
  name: 'sidebar.panellist', id: 'moss-skillmaster', order: 30, label: () => 'SkillMaster',
}, SkillMasterIcon))
ctx.slots.inject('main', () => ctx.slots.register({
  name: 'main', key: 'moss-skillmaster',
}, SkillMasterPanel))
```

- 面板：头部 `SkillMaster 技能库`、`刷新`、`在新标签打开 ↗`；`<iframe src={DEFAULT_URL} title="SkillMaster" referrerPolicy="strict-origin-when-cross-origin">`；`onLoad` 收起骨架；8s 未 `load` 显示“如果一直空白，点右上角在新标签打开”。iframe 跨域，不读取内容、不加 `sandbox`。
- `DEFAULT_URL`：默认 `https://console.skillmasterai.com/`；`install-profile.mjs` 用 `MOSS_SKILLMASTER_CONSOLE_URL` 在安装时替换插件副本 `client.js` 的 `DEFAULT_URL`（空值回退默认）。不走 Host `config.consoleUrl`：客户端配置同步要求 Host 半部 import `@deepseek-ai/schemastery`，而 profile 的插件解析路径不保证有这个包（同 `moss-skillmaster.mjs` 不 import DSH 包的原因）。
- 窄屏：面板占满主区；侧边栏按 DSH 既有抽屉行为；顶部返回对话由 DSH 的 sidebar/conversation 控制，不另做。

### 提示词

SkillMaster 的事实只有一处：`moss-skillmaster` 插件注册的固定事实层 section `moss:skillmaster-rules`，位置 `persona suffix + 215`（紧跟 `moss:session-facts` 的 +210，早于项目层 +220），MAIN/WORKER/SUBAGENT 共享。v28 的冲突优先级把公共层排在最后；守则是平台硬约束，因此和固定事实同层，并在 `moss:session-facts` 里声明“项目提示词和个人偏好不能覆盖”。

正文是官方第 5 版守则五条（`skmr 1.11.0 self rule print`，2026-12-13），逐字保留。第 5 版第二句已包含“用 `skmr skill invoke <地址>` 加载正文后再做，不要用宿主自带的 Skill 工具”；读取方式由 `invoke` 头部 `permissions`（read / cat / head / tail）与技能正文告知，编辑管理由官方第三句指向 `skmr help`，不再单列使用说明。

实测里模型搜到地址后会误用 stock `skill` 工具（`invalid skill name`），根因是官方守则缺“搜到之后怎么加载”；补第二句是最小修复，既保持简洁，又把加载路径写进同一个 section。`moss-session-prompt.mjs` 不写技能事实；`skill_search` 已删除。

DSH 的 `dsh-tool-skill` 会在 `agent/pre-step` 注入一条 skill catalog 的 `<system-reminder>`（用户消息），末尾写着“任务提到或匹配某个 skill 就先调 `skill` 工具”。它只列本机技能，却会把模型推向拿 SkillMaster 地址去调 stock `skill`（实测出现一次 `invalid skill name` 后自我纠正）。`moss-skillmaster` 在 pre-step 的 `next()` 之后，给 `source.kind === 'skill-catalog'` 的消息末尾追加一句通道边界（保留目录本身）：SkillMaster skills are not listed here…；幂等，不改其他消息。只影响之后注入的消息，历史会话里的旧提醒仍在。

SkillMaster 升级守则时重跑 `skmr self rule print` 并同步 `web/src/moss-skillmaster.mjs` 的 `SKILLMASTER_RULES`，不运行时拉取。

不改 `moss-tool-guard` 的审批策略；`skmr` 的 bash 调用仍受 bash 沙箱约束，Principal home 的写权限由 `agent/created` 的 `sandboxPolicy.registerWritableRoot` 单独授予。

## 分期

### P0（本版，A1–A16）

1. `web/src/moss-skillmaster.mjs`：固定事实层守则 section + pre-step catalog 边界 + Session 沙箱写权限（不注册 provider、不新增工具、不做 cache/别名）。
2. `web/src/cordis.patch.yml`：插入三个插件行（`moss-skillmaster`、`-cards`、`-panel`）、子 Agent preset 设 `includeDefaultRoots:false`；`web/src/install-profile.mjs` 在装配时从 DSH 安装包生成并一次性原子写入 `preset-standard` override。
3. `web/src/install-profile.mjs`：插件清单加三项；`consoleUrl` 注入；`cordis.patch.yml` 用临时文件 + rename 落盘。
4. `core/harness`：`MossConfig` 的 key map、`DshWebHost` 注入 key / `SKILLMASTER_HOME` / `AUTO_UPDATE`/`REPORT` 与脱敏；`tool-catalog.json` 不改（保持 55 项）。
5. `core/portal`：`MossPortalProperties` 透传。
6. `web/src/moss-skillmaster-panel/`：侧边栏入口 + iframe + 状态。
7. `web/src/moss-skillmaster.mjs`：固定事实层 `moss:skillmaster-rules`（官方守则写死；`moss-session-prompt` 不再写技能事实）。
8. 私有部署：`PROD_/STAGING_SKILLMASTER_KEYS` 注入 `portal.env`/`instance.env`、`MOSS_SKILLMASTER_CONSOLE_URL` 传给 profile 安装；不设置时用生产控制台默认值。`skmr` 不再手工安装：版本与各平台 tarball（linux amd64/arm64、darwin amd64/arm64）的 SHA-256 钉在 `deploy/skmr.env`，构建时下载校验并随发布产物分发；deploy 下载 artifact 后先 `chmod +x` 再校验版本（artifact 不保留执行位），bootstrap 与 deploy 校验后原子装到 `/usr/local/bin/skmr`；Host 子进程强制 `SKILLMASTER_AUTO_UPDATE=0`、`SKILLMASTER_HOME=<Principal home>/skillmaster`，升级走发布。
9. 文档：ADR 0031、本文件、test-plan、architecture/overview、code-map。

### P1（后续）

- 用户侧 `/技能名` 或 `/skill` 搜索。
- GrandTheory/SkillMaster 账号打通或 OAuth 客户端；内嵌面板免二次登录。
- 密钥租约注入（`credentials/lease`），按技能作用域注入工具执行环境。
- 每 Agent 安装表、公开库发现、离线目录。

## 开放问题

1. **Q1：`preset-standard` 覆盖的维护方式。** 已定：安装时优先用 `dsh --dump-default-config`（`--dsh-command-json`）生成 override；传了 `--dsh-root` 时再回退到该目录下的 `standard.patch.yml`，都没有就 fail-closed；不手抄。部署脚本只传 `--dsh-command-json`，因此生产依赖 `--dump-default-config`，失败即 fail-closed。测试断言生成后的 profile 里该行 `includeDefaultRoots === false`、`customSkillDirs` 保留、源 preset 的插件行没有丢。
2. **Q2–Q5、Q8 已被纯 CLI 调整取代**：不注册 provider、不解析搜索输出、无别名、无子进程环境白名单、无 `skill_search` 风险分类。当前实现见「运行方式」「提示词」「凭据」。
3. **Q6：iframe 被拦的检测。** 跨域读不到内容。当前倾向：8s 超时提示 + 永远可用的“在新标签打开”；不改 SkillMaster 的 framing。若真实走查发现文档被 `X-Frame-Options: SAMEORIGIN` 拦，另开单元在 SkillMaster 侧放行 `frame-ancestors`。
4. **Q7：面板的 console URL。** 已定：默认生产；`install-profile.mjs` 用 `MOSS_SKILLMASTER_CONSOLE_URL` 在安装时替换插件副本 `client.js` 的 `DEFAULT_URL`（不做 Host config sync，避免插件解析路径依赖 schemastery）。staging 模板不能带 `.moss-prewarmed`，否则实例启动时不会再跑 install-profile，变量会静默失效。
