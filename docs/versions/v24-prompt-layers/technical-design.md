# v24 会话提示词分层 · 技术设计

> 状态：技术设计（2026-12-12，C3 位置；中档不停检查点，随 C4 一起看）。
>
> 输入：[v24 需求](prd.md)（C1 已确认，范围收窄为只改默认提示词）、[提示词定稿](prompts.md)、[界面说明](interface.md)（无界面，跳过）、[ADR 0027](../../decisions/0027-default-prompt-layers.md)。

## 1. 范围与不变量

本版只新增/修改 Web 侧提示词插件与 profile：

- 新增 `web/src/moss-session-prompt.mjs`：公共层 + 角色层 + 默认简洁回答契约。
- 修改 `web/src/moss-role-tools.mjs`：暴露 `mossRole` 服务，角色判断仍只有这一处。
- 修改 `web/src/cordis.patch.yml`：安装新插件；`moss-subagent` persona 只保留一句身份。
- 修改 `web/src/install-profile.mjs`：把 `moss-session-prompt` 加入硬编码的插件复制列表。
- 修改 `docs/architecture/code-map.md`：补插件清单指针。
- 新增 `web/test/moss-session-prompt.test.mjs`；补 `moss-role-tools` 的服务测试。

不变量：

1. 不碰 `core/`、数据库、Control API、工作台界面。
2. 不改 MAIN/WORKER/SUBAGENT 的工具面；提示词只描述已经可见的工具。
3. 不 fork DSH；只用 `systemPrompt.section` 公开 API。
4. 提示词不是权限边界；安全仍由 Tool Guard、Principal UID 与 POSIX 权限负责。
5. 项目层、`Task.instructions`、个人偏好不在本版装配中。

## 2. 组件与职责

| 组件 | 职责 | 不做什么 |
|---|---|---|
| `moss-role-tools` | 角色分类的唯一事实；`agent/created` 与 `pre-step` 设置工具面；新增 `mossRole.roleOfSession(session)` | 不写提示词正文 |
| `moss-session-prompt` | 注册两个 system section：`moss:session-common`（静态）与 `moss:session-role`（按角色动态） | 不判断工具可见性、不查 Control、不写数据库 |
| `cordis.patch.yml` | 插件顺序；子代理 persona 收敛为一句身份 | 不承载提示词正文 |
| `install-profile.mjs` | 把单文件插件复制为 `plugins/<name>/index.mjs`；新增插件必须加入硬编码列表 | 不决定插件是否启用 |
| `prompts.md` | 提示词措辞的权威来源 | 不参与运行 |

## 3. 装配与顺序

### 3.1 section

```js
const base = ctx.systemPrompt.getSectionOrder('DEPLOYMENT_PERSONA_SUFFIX') // 10200
ctx.systemPrompt.section({
  name: 'moss:session-common',
  order: base + 100,        // 10300
  interpolate: false,
  text: COMMON,
})
ctx.systemPrompt.section({
  name: 'moss:session-role',
  order: base + 200,        // 10400
  interpolate: false,
  text: ({ session }) => roleText(session),
})
```

- 为什么放在 `DEPLOYMENT_PERSONA_SUFFIX` 之后：stock 的工具说明在 1000–3100，persona 在 0/10200；Moss 产品层排在最后，既在工具说明之后，也不覆盖 DSH 的身份与安全说明。
- `interpolate: false`：提示词里有反引号、路径和中文标点，避免 `{{...}}` 被误当变量；文本本身不使用变量。
- 两个 section 分开：公共层静态、可缓存；角色层随角色变化，但不随每轮变化。
- 名称稳定；插件卸载时由 `systemPrompt.section` 的 disposer 撤回，DSH 会按 retirement 规则处理。

### 3.2 组装结果

```text
DSH stock（身份、工具、安全、persona）
→ moss:session-common（语言、最终回答、产出、工具与失败）
→ moss:session-role（MAIN / WORKER / SUBAGENT 之一）
```

角色未知（PENDING 会话、尚无 cwd 且未采纳）时，角色层返回空字符串，公共层仍然注入；下一步 `agent/pre-step` 分类完成后角色层生效。

### 3.3 文本常量

`moss-session-prompt.mjs` 内维护三段角色文本与一段公共文本，内容与 [prompts.md](prompts.md) 一致。测试既校验关键约束（语言、结论先行、例外清单、角色工具名边界），也把导出的 `PROMPT_TEXTS` 与 `prompts.md` 的 ````text` 代码块做逐字同步检查（块数与内容都一致）；措辞改动必须两边同步。

## 4. 角色信号

### 4.1 `mossRole` 服务

`moss-role-tools.apply` 里新增：

```js
const roleBySession = new Map()
const roleOwnerBySession = new Map()

ctx.provide('mossRole', {
  roleOfSession(session) {
    const id = session?.id
    if (typeof id === 'string') {
      const known = roleBySession.get(id)
      if (known !== undefined) return known
    }
    return localRole({ session })   // 复用同一套 session 形状规则
  },
})
```

- `setRole(agent, role)` 同时写 `roleBySession.set(agent.session.id, role)` 与 `roleOwnerBySession.set(agent.session.id, agent)`。
- `detach(agent)` 只在 `roleOwnerBySession.get(sessionId) === agent` 时删除；同一 session id 的新 agent 写入后，旧 agent 释放不会删掉新缓存。
- `roleOfSession` 不查 Control、不发网络请求；提示词装配是同步路径，不能等网络。
- `localRole` 仍然只做预分类；归属与授权事实仍由 Control 校验，提示词不改变这一点。

### 4.2 为什么不让新插件自己分类

- 角色规则已经有唯一实现；复制一份会在 preset/cwd/seed 规则变化时漂移。
- 把提示词写进 `moss-role-tools` 也能工作，但会让“工具可见性”和“模型提示词”两个关注点挤在一个文件里，测试与审阅都更重。
- 用 `ctx.provide` 是 DSH 插件已有的服务协作方式（`mossAttention` 同款），不引入私有接口。

### 4.3 时序

```text
agent/created
  → moss-role-tools.attach() → setRole() → roleBySession
  → DSH 组装 system prompt（section text 读 mossRole）
  → agent/pre-step（PENDING 会话在这里补分类）
```

恢复会话时，`moss-role-tools.apply` 会对 `ctx.agents.list()` 补一次 `attach`；有 cwd / isSeeded / preset 形状的会话首帧可拿到角色。PENDING 会话（无 cwd、未采纳）首步只有公共层，`agent/pre-step` 分类后下一步补角色层。

## 5. 失败与兼容

| 情况 | 行为 |
|---|---|
| `mossRole` 未提供 | 角色层返回空字符串；公共层继续注入；`logger.warn` 一次 |
| `mossRole.roleOfSession` 抛错 | 角色层返回空字符串；公共层继续注入；每次抛错 `logger.warn` |
| `systemPrompt.section` 不存在或某个 section 注册失败 | 捕获并记录；不阻断 Host；失败的那个 section 不注册，另一个仍按原顺序注册 |
| `session` 缺失 | 角色层返回空；公共层仍注入 |
| 角色未知（PENDING） | 公共层注入；下一步分类后角色层生效 |
| 插件卸载 | section disposer 撤回；不遗留提示词 |

兼容性：目标 DSH `0.2.3-alpha.3`；`systemPrompt.section` 是该版本公开 API。本地真实 Host 证据跑在 alpha.2（npx 缓存与 profile 都钉 alpha.2），alpha.3 由预发/生产走查补。若未来 API 变化，按 DSH 迁移说明调整，不 fork。

## 6. 安全

- 提示词文本只含角色说明与输出纪律，不含密钥、生产路径、私有仓信息。
- 提示词不授予权限；工具可见性仍由 `moss-role-tools` + DSH `restrict` 决定。
- 提示词不改变文件隔离；Principal UID + POSIX 权限仍是边界（ADR 0001）。
- 子代理 persona 只保留身份句，职责由 SUBAGENT 层提供，避免两份文本给出不同约束。

## 7. 测试策略

| 层 | 测什么 | 文件 |
|---|---|---|
| 单元 | 两个 section 注册、名称、顺序、`interpolate:false` | `web/test/moss-session-prompt.test.mjs` |
| 单元 | 公共层含语言/最终回答/例外；角色层含各自工具名、委派形态判定（MAIN 交付物驱动、WORKER 并行拆分边界），且不提供对方/原生工具的调用指导 | 同上 |
| 单元 | 角色未知、原型键、`mossRole` 缺失/抛错时公共层仍工作 | 同上 |
| 单元 | `PROMPT_TEXTS` 与 `prompts.md` 逐字同步 | 同上 |
| 单元 | `roleOfSession`：setRole 后命中缓存、session 形状可分类、未知返回 undefined、旧 agent 不删新缓存 | `web/test/moss-role-tools.test.mjs` |
| 集成 | 真实 Host 首帧：MAIN/WORKER/SUBAGENT 各自看到正确层（本地 alpha.2 已完成） | 真实 Host 走查（本地 alpha.2） |
| 集成 | PENDING 首步只有公共层、下一步补角色层；alpha.3 首帧 | 预发走查（本地只覆盖单元行为） |
| 集成 | 委派形态判定（MAIN 直接回答/建项目/子代理；WORKER 并行拆分） | 本地 reasoning 已验；可见正文预发走查 |
| 安装 | profile 安装后 `plugins/moss-session-prompt/index.mjs` 存在 | 本地 Host 证据 / 预发 |
| 回归 | 现有角色工具面、task_spawn、结果包、待处理不变 | `node --test web/test/*.test.mjs` |
| 文档 | 相对链接 | `python3 scripts/check_docs.py` |

## 8. 部署与回滚

- 随 PR 合并；Host 重启或 profile 重装后生效。
- 回滚：从 `cordis.patch.yml` 移除 `moss-session-prompt` 并重装 profile；不涉及数据迁移。
- 上线后检查：MAIN/WORKER/SUBAGENT 首帧提示词各一次；简单问答的最终回答长度一次。

## 9. 风险

| 风险 | 影响 | 缓解 |
|---|---|---|
| 与 stock 提示词冲突 | 模型行为不一致 | 公共层明确“以本节为准”；首帧走查 |
| 角色信号缺失 | 只剩公共层 | 先缓存、再 session 形状；日志；下一步重试 |
| 提示词过长 | 输入 token 增加 | 公共层约 550 个汉字（758 字符）；角色层约 170–470 个汉字（253–832 字符）；静态层可缓存 |
| 子代理 persona 重复 | 两份职责描述漂移 | persona 只留一句身份 |
| 角色规则变化 | 新插件读到旧分类 | 复用 `mossRole`，不复制规则 |

## 10. 技术设计结论

1. 新插件只做提示词；角色判断仍只有 `moss-role-tools` 一处。
2. 两个 section：公共层静态、角色层动态；排在 stock persona 之后。
3. 角色未知时公共层兜底，不阻断会话。
4. v24 不注入项目层与个人偏好；v25 在角色层之后插入。
