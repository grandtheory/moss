# v29 SkillMaster 嵌入 · 测试方案

> 输入：[需求](prd.md)、[技术设计](technical-design.md)。结果在第 6 关填写；未执行的写“未执行”。
>
> **2026-12-13 调整：改为纯 CLI。** T3–T9、T12 与文末“单元测试”里的“`skill_search` / provider / stock 卡片 / 别名 / cache / 子进程白名单”步骤均为调整前历史；调整后的验收是：模型用 bash 跑 `skmr`，客户端卡片插件按命令文本显示搜索词/技能地址。调整后的结果见文末“B 方案结果”。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 插件 skill 继续可用 | T1 |
| A2 个人/项目根关闭 | T2 |
| A3 纯 CLI 搜索 | B-T3 |
| A4 客户端卡片（不经过 stock skill） | B-T4 |
| A5 版本钉住（裸地址用上次 invoke 的版本） | B-T5 |
| A6 中文名地址 | B-T6 |
| A7 用户侧 `/` 不列 SkillMaster | B-T7 |
| A8 未配 key（`skmr` 退出 4） | B-T8 |
| A9 无 `skmr` / API 故障 | B-T9 |
| A10 侧边栏与内嵌控制台 | T10a、T10b |
| A11 用量 | T11 |
| A12 资源文件（`skill read` / `skill get`） | B-T12 |
| A13 双用户 key 不串 | T13 |
| A14 文档与构建 | T14 |
| A15 固定事实层 SkillMaster 守则 | T15 |
| A16 skill catalog 提醒的通道边界 | T16 |

调整前的 T3–T9、T12 保留作历史，不再作为本次验收映射。

## 用例

### T1 · 插件自带 skill 继续可用

- 前置：`moss-v29-local` profile 装 `@nagi-ovo/dsh-visualize@0.1.11`；新建会话。
- 步骤：检查首帧 `skill-catalog`；调用 `skill({name:"visualize"})`；在会话里让模型走一次 `visualize` 工具。
- 期望：目录含 `visualize`；`skill` 返回 `<skill_content>`；卡片为 `Skill visualize`；没有“技能不存在”错误；`visualize` 工具照常出卡。

### T2 · 个人/项目根关闭

- 前置：在 workspace `.agents/skills/test-local/SKILL.md` 与 `<DSH_HOME>/skills/test-local/SKILL.md` 各放一个测试技能；新建会话。
- 步骤：检查生成的 profile 里 `preset-standard` 的 `skill-filesystem.includeDefaultRoots`；检查首帧 `skill-catalog`；调用 `skill({name:"test-local"})`。
- 期望：`includeDefaultRoots === false`，插件数量与 DSH 源的 `standard` 一致；目录不含 `test-local`；`skill` 返回 `SKILL_NOT_FOUND`；T1 的插件 skill 仍在。

### T3 · 搜索 → 目录 → 加载

- 前置：`SKILLMASTER_API_KEY` 已注入；`skmr` 在 PATH；库里有 `lijinzhao/code-dev-sop`。
- 步骤：`skill_search({query:"按项目开发规范走这个需求"})`；检查结果与目录；调用 `skill({name:"code-dev-sop"})`。
- 期望：结果 ≤5 条，含 `lijinzhao/code-dev-sop`、别名 `code-dev-sop`、版本；调用后目录出现该别名；`skill` 返回正文，内容与 `skmr skill invoke` 一致；无 bash 行。

### T4 · stock 卡片与默认折叠

- 前置：T3 已加载；浏览器打开会话。
- 步骤：检查最终回答与工具组；展开“已完成 · 已调用工具”；展开 `Skill code-dev-sop`。
- 期望：工具行默认收在“已完成 · 已调用工具”组里；最终回答在组外；行是 `Skill <alias>`，展开是 `Instructions` 卡片；不是 bash，不是通用 JSON。

### T5 · 版本钉住

- 前置：`code-dev-sop` 当前 `1.3.0`；准备一个未上线的 `1.4.0` 草稿。
- 步骤：搜索得到 `1.3.0`；在控制台上线 `1.4.0`；加载别名；比较正文；重新搜索。
- 期望：本次加载仍是 `1.3.0`，cache 目录是 `.../1.3.0`；重新搜索能看到 `1.4.0`；新加载用 `1.4.0`。

### T6 · 中文名别名

- 前置：库里有 `lijinzhao/博主筛选评估`。
- 步骤：`skill_search({query:"账号筛选"})`；按结果里的别名加载。
- 期望：结果显示原地址与 `sm-<8位>` 别名；加载正文正确；没有 invalid skill name。

### T7 · 用户侧 `/` 不列 SkillMaster

- 前置：T3；浏览器。
- 步骤：在输入框输入 `/`；检查候选；输入 `/visualize`；输入 SkillMaster 别名。
- 期望：插件 skill 在候选里；SkillMaster 别名不在候选里；`/visualize` 正常加载；别名不触发加载。

### T8 · 未配 key

- 前置：该 Principal 在 `MOSS_SKILLMASTER_KEYS` 里没有条目；新建 Host。
- 步骤：`skill_search`；`skill({name:"code-dev-sop"})`；`skill({name:"visualize"})`。
- 期望：`skill_search` 返回“未配置 SkillMaster 凭据”；`skill` 因没有候选返回 `SKILL_NOT_FOUND`（stock 工具不变，不新增第二条错误语义）；`visualize` 正常；会话不崩、无堆栈。

### T9 · 无 `skmr` / API 故障

- 前置：`MOSS_SKILLMASTER_CLI` 指向一个退出 1 或 sleep 的 fake；或阻断 API。
- 步骤：`skill_search`；等超时；恢复；再 `skill_search`。
- 期望：错误明确（找不到/超时/网络），不是空白或成功；插件 skill 仍可用；恢复后成功。

### T10a · 侧边栏与内嵌控制台（正常/未登录）

- 前置：浏览器；面板 `DEFAULT_URL` 指向生产 console（源码默认值，或安装时的 `MOSS_SKILLMASTER_CONSOLE_URL`）；用户未登录。
- 步骤：点侧边栏 `SkillMaster`；在 iframe 里登录；回到控制台；点 `会话`；再点 `SkillMaster`。
- 期望：面板打开；未登录时是控制台自己的登录页；登录后回到控制台；会话不丢；再点登录态还在；“在新标签打开”可用。

### T10b · 内嵌被拦与窄屏

- 前置：安装 profile 时设 `MOSS_SKILLMASTER_CONSOLE_URL` 指向一个带 `X-Frame-Options: DENY` 的本地页（或 staging console 的 403 响应），重装 profile；浏览器 400px 宽。
- 步骤：点 `SkillMaster`；等 8 秒；点“在新标签打开”；缩到 400px。
- 期望：网络一直不返回时先骨架，8 秒后提示“如果一直空白，点右上角在新标签打开”；`X-Frame-Options` 场景浏览器会加载自己的错误页并触发 `load`，8 秒提示不出现，但顶部“在新标签打开”始终可用；真实 console 允许内嵌；新标签打开成功；窄屏面板占满主区，侧边栏走 DSH 抽屉，能回会话。

### T11 · 用量

- 前置：已用 bash 执行过一次 `skmr skill invoke`（见 B-T3/B-T4）；key 有效。
- 步骤：`skmr usage --skill lijinzhao/code-dev-sop --days 1`。
- 期望：新增一次 invoke，时间与加载一致，归属 key 的用户。

### T12 · 资源文件

- 前置：一个带 `references/x.md` 的测试技能（如 `code-dev-sop` 的 references）。
- 步骤：搜索/加载；用文件工具读 `<cache>/references/x.md`；按正文相对路径读一次。
- 期望：文件存在、内容与 `skmr skill get` 一致；相对路径能解析到 cache。

### T13 · 双用户 key 不串

- 前置：`lijinzhao` 与 `yysstt` 各一把 key；两个本地 Host/Profile（或两个 Principal）。
- 步骤：A 搜索/加载；B 搜索/加载；查各自 usage；移除 A 的 key 再试。
- 期望：两边各自用自己的 key 对应的账号；usage 归属正确；A 缺 key 只影响 A，B 正常。

### T14 · 文档与构建

- 步骤：`python3 scripts/check_docs.py`；`node --test web/test/*.test.mjs`；`mvn -B -f core/pom.xml verify`。
- 期望：`check_docs` 退出 0；web 用例全绿；Maven 绿（本机无 Docker 的 PG 用例记“未执行”，由 CI 补）。

### T15 · 固定事实层 SkillMaster 守则

- 前置：`moss-skillmaster` 插件已装；MAIN/WORKER/SUBAGENT 任一 Host。
- 步骤：单元测试断言 `moss:skillmaster-rules` section 的 name/order/interpolate/text；真实 Host 读一次 system prompt。
- 期望：section 位于固定事实层（persona suffix + 215，`moss:session-facts` 之后、项目层之前），三种角色都含官方守则；`moss:session-facts` 声明守则不能被项目提示词/个人偏好覆盖；正文含官方第 5 版五条原文（第二句含“用 `skmr skill invoke <地址>` 加载正文后再做，不要用宿主自带的 Skill 工具”）；读取方式由 invoke 头部与技能正文告知；不含 `skill_search`；不单列使用说明；来源注明 `skmr 1.11.0 self rule print`。

### T16 · skill catalog 提醒的通道边界

- 前置：`moss-skillmaster` 已装；会话首次进入 turn。
- 步骤：单元测试构造 `source.kind === 'skill-catalog'` 的消息，连续两次经过 `rewriteCatalogMessages`；真实 Host 跑一轮，检查落库的 `<available_skills>` 提醒。
- 期望：提醒末尾追加“SkillMaster skills are not listed here…”边界，目录内容不变；重复经过不叠加；真实轮次里模型不再先调 stock `skill`，直接 `skmr skills search` → `skmr skill invoke`。

## 环境与数据

### 单元测试

- Node 20+；`node --test web/test/*.test.mjs`（当前 204 个用例）。
- `web/test/fixtures/fake-skmr.mjs`：手工故障注入用的 PATH 替身（命名为 `skmr` 放进 PATH），不是单测夹具；场景由 `$HOME/fake-scenario` 文件切换（`ok` / `empty` / `exit4` / `timeout` 等），argv 写入 `$HOME/fake-argv.log`。
- `web/test/moss-skillmaster.test.mjs`（4 个用例）：只依赖 `systemPrompt`；断言官方五条 + 第二句加载、`moss:skillmaster-rules` 10415、catalog 边界改写（幂等、不改其他消息）、Principal home 沙箱写根。
- `web/test/moss-skillmaster-cards.test.mjs`（8 个用例）：按 bash 命令识别搜索/加载、卡片标题、状态更新、bash 非零退出与 preparation 超时显示失败、前台等待超时转后台/主动停止/正文示例标记的区分、前置 flag 与引号内 `&` 不作为目标、result 的 match 不依赖先看到 call（同一 callId 即可配对）。
- `web/test/moss-skillmaster-panel.test.mjs`：加载客户端 bundle，断言面板 id/顺序、`main` key、源码默认 console URL；安装时替换由 `install-profile.test.mjs` 覆盖；客户端渲染由 T10a/T10b 真实走查覆盖。
- `web/test/install-profile.test.mjs` + `web/test/fixtures/dsh-root/.../standard.patch.yml`：断言三个插件被复制、console URL 被替换、生成后的 `preset-standard` 只出现一次且 `skill-filesystem.includeDefaultRoots: false`；新增“同一 home 连续安装两次、fake dsh 的 stock preset 变了”的回归，断言第二次仍用 `--dump-default-config` 推导、不会沿用上一次的 override。

### 真实 Host

- macOS 或 Linux；JDK 25；Maven 3.9+；Node 20+；DSH `0.2.3-alpha.3`；`skmr 1.11.0`。
- 本地真实 Host：优先直接启动 stock DSH（`--dsh-home <共享目录>`、profile `moss-v29-local`）；需要登录态时用 `MossWeb`（`--file-isolation off`、`--tool-guard off`）。key 注入分两种：跑 `MossWeb`/Moss Host 时设 `MOSS_SKILLMASTER_KEYS`（displayName → `skm_…` 的 JSON，由 Host 翻译成单个 `SKILLMASTER_API_KEY`）；直接启动 stock DSH 时没有这层 Host，直接设 `SKILLMASTER_API_KEY`（并配 `MOSS_PRINCIPAL_HOME`）。没有真实 key 时把 `web/test/fixtures/fake-skmr.mjs` 命名为 `skmr` 放进 PATH。模型 key 从 `~/.config/moss/xiaomi.key` 注入。
- 浏览器：Chrome；headless Chrome + CDP 或手工。内嵌被拦用本地静态页 `X-Frame-Options: DENY` 复现；staging console 的 403 也可用。
- 数据：`code-dev-sop@1.3.0`、`博主筛选评估`、一个带 `references/x.md` 的测试技能、`@nagi-ovo/dsh-visualize`。
- 清理：删除测试本地技能、CLI 状态目录（`SKILLMASTER_HOME`）、临时 profile；测试 key 用完轮换。

## 调整前（D 方案）结果

本地结果见 [evidence/local-2026-12-13.md](evidence/local-2026-12-13.md)。

- T2、T10b（窄屏与 8 秒提示）、T14：通过。
- T15：通过；单元断言之外，真实 MossWeb Host 的 MAIN 会话 system prompt 已抓取（`moss:skillmaster-rules` 10415，紧跟 `moss:session-facts` 10410）。
- T3、T12：单元 + 真实 MossWeb Host 探针（`- insert:` 注入、fake `skmr`）走完搜索 → 目录 → stock `skill` 加载，资源目录落到 DSH cache；真实 SkillMaster API 轮次待 `skm_` key。
- T5、T6：单元/真实 profile 通过；真实 SkillMaster 轮次待 `skm_` key。
- T7、T8、T9：单元通过；真实 `/` 菜单、真实 Host 未执行。
- T10a：部分通过（生产 console 登录页可内嵌；iframe 内完成登录、会话往返未执行）。
- T1、T4、T11、T13：未执行（需要 `visualize` 或真实 key）。
- 真实 Host 的 `preset-standard` 生成、侧栏面板、控制台内嵌、`X-Frame-Options` 与 TCP 挂起两种失败态已本地走查。

## B 方案结果（2026-12-13 调整后）

| 用例 | 结果 | 说明 |
|---|---|---|
| B-T3 纯 CLI 搜索 | 单元 + 真实轮次 | 卡片识别 `skmr skills search "<查询>"`，数据含搜索词；真实轮次先跑搜索再加载 |
| B-T4 纯 CLI 加载 | 单元 + 真实轮次 | 识别 `skmr skill invoke <地址>`，卡片显示地址（命令带版本时一并显示）；正文进入 bash 工具结果；卡片与 bash 行并存 |
| B-T5 版本 | 单元 | 裸地址用上次 invoke 钉住的版本；`@<版本>` 固定/切换；Moss 不解析 |
| B-T6 中文名 | 待真实 key | 直接用地址，无别名 |
| B-T7 `/` 菜单 | 单元（构造保证） | 不注册 provider、不生成候选，`/` 菜单只有插件 skill；插件 `/name` 不受影响 |
| B-T8 未配 key | 单元 | `skmr` 退出 4；卡片显示失败；会话不崩 |
| B-T9 无 skmr / 故障 | 单元 | 非零退出与 preparation 超时（`[timed out after …]`）按失败显示；前台等待超时被转后台（`[still running after …]`）显示“后台运行”，主动停止（`[stopped: …]`）显示“已停止”，不冒充完成 |
| B-T12 资源文件 | 真实轮次 | 模型用 `skmr skill read` 读子文件；Moss 不落 cache |
| B-T15 守则 | 通过（单元 + 真实轮次） | 官方五条注入固定事实层（10415），第二句补 `skmr skill invoke`，无 `skill_search`、不单列使用说明 |
| B-T16 catalog 边界 | 通过（单元 + 真实轮次） | 提醒末尾带边界；改写后模型不再先调 stock `skill` |
| B-T14 构建 | 通过 | web 测试 204 全过；`mvn verify` 绿；`check_docs` 通过 |

## 已知问题

1. `X-Frame-Options: DENY` 时浏览器会加载自己的错误页并触发 iframe `load`，8 秒提示不会出现；顶部“在新标签打开”始终可用。生产 console 允许内嵌，实际不受影响。
2. 切到“会话”再回 `SkillMaster` 时 iframe 会重新挂载，页面内导航状态丢失；登录态只依赖 console 自己的 Cookie。
3. 真实 SkillMaster 数据路径与双用户 key 隔离需要在所有者生成 `skm_` key 后补跑。
4. 模型侧 `bash` 只得到 `DSH_*`；Host 进程里的 `SKILLMASTER_API_KEY` 不会进模型 shell。2026-12-13 hotfix 改为：`moss-skillmaster` 把 key 写到 Principal home 的 `skillmaster/api.key`（0600），`/usr/local/sbin/skmr` wrapper 读取并设置环境，凭据边界仍是该 Principal UID。
