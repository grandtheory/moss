# 0027 · 默认提示词分层放在独立插件，角色信号由 `moss-role-tools` 提供

- 状态：接受（2026-12-12）
- 日期：2026-12-12
- 关联：[0023](0023-session-role-tool-visibility.md)、[0025](0025-subagent-preset.md)、[0026](0026-persistent-sessions-as-roots.md)、[v24 技术设计](../versions/v24-prompt-layers/technical-design.md)、[ADR 0001](0001-security-boundary.md)

## 背景

v20 之后，三种角色（MAIN / WORKER / SUBAGENT）的工具面已经由 `moss-role-tools` 统一收口，但模型拿到的系统提示词仍是 DSH stock 的英文文本：

- 没有 Moss 的角色说明、语言要求或输出纪律；
- stock 提示词鼓励把主要结果放进最终回复，导致正文过长、结论被过程淹没；
- 模型在 v20 之后仍可能尝试已被隐藏的原生委派工具；
- 子代理 preset 里另有一段英文 persona，与新角色说明重复。

所有者决定 v24 **只改默认提示词**：公共层 + 三个角色层 + 默认简洁回答契约；项目层、`Task.instructions` 与个人偏好在 v25 再做。

约束：

- profile 的安装机制只复制单文件插件（`<name>.mjs` → `plugins/<name>/index.mjs`），插件之间不能直接 `import`。
- 不 fork DSH；只用公开 `systemPrompt.section` / `context`。
- 角色判断已有唯一实现；提示词不能复制一套分类规则。
- 提示词不是权限边界；安全仍由 Tool Guard、Principal UID 与 POSIX 权限负责（[0001](0001-security-boundary.md)）。

候选方案：

- **A**：把提示词直接写进 `moss-role-tools`，复用已有的角色表。
- **B**：新插件自己复制一份 session 形状分类。
- **C**：新插件通过 `mossRole` 服务读取 `moss-role-tools` 的分类结果。

## 决定

采用 **C**：

1. 新增 `web/src/moss-session-prompt.mjs`，注册两个全局 system section：
   - `moss:session-common`：静态公共层，order = `DEPLOYMENT_PERSONA_SUFFIX`（10200）+ 100。
   - `moss:session-role`：动态角色层，order = +200；`text({session})` 按角色返回 MAIN / WORKER / SUBAGENT 文本。
   - 两个 section 都 `interpolate: false`；公共层始终注入，角色未知时角色层返回空。
2. `moss-role-tools` 提供 `mossRole` 服务，暴露 `roleOfSession(session)`：
   - `setRole(agent, role)` 时写 `roleBySession` 缓存；
   - 未命中时复用同一套 `localRole` session 形状规则；
   - 不查 Control、不发网络请求。
3. 插件顺序：当前配置在 `moss-role-tools` 之后安装 `moss-session-prompt`；新插件 `inject: ['systemPrompt']`，`mossRole` 在 section text 里惰性读取，因此没有硬启动依赖。这样角色服务缺失时只丢角色层，公共层仍注入。
4. `moss-subagent` preset 的 persona 只保留一句身份，职责统一由 SUBAGENT 层提供，避免两份措辞漂移。
5. `install-profile.mjs` 的硬编码插件复制列表加入 `moss-session-prompt`；否则 profile 里没有这个目录，Host 装不上。
6. v24 不注入项目层与个人偏好；v25 在角色层之后插入。

## 理由

- **角色事实只有一个家**：`moss-role-tools` 已经是 MAIN/WORKER/SUBAGENT 的唯一分类器；新插件只消费，不复制。B 会在 preset/cwd/seed 规则变化时漂移。
- **关注点分离**：A 把“工具可见性”和“模型提示词”挤进同一个文件，测试、审阅和回滚都更重；C 让提示词插件可以独立开关与单测。
- **缓存友好**：公共层静态、角色层只在角色变化时变化；两个 section 分开，避免每轮重算整段文本。
- **只用公开面**：`systemPrompt.section` 与 `ctx.provide` 都是 DSH 已有 API；不引入私有接口，不 fork。
- **失败可控**：角色信号缺失时只丢角色层，公共层仍在；不会阻断 Host 或会话创建。

## 后果

- 当前把新插件排在 `moss-role-tools` 之后，便于首帧就拿到角色；但这不是硬依赖：`inject` 只保证 `systemPrompt`，角色服务在 text 里惰性读取，加载顺序变化最多让角色层晚一步生效。
- 角色未知（PENDING、尚无 cwd 且未采纳）时首步只有公共层；`agent/pre-step` 分类后下一步补上角色层。
- 恢复会话时 `moss-role-tools.apply` 会对已有 agent 补 `attach`；有 cwd / isSeeded / preset 形状的会话首帧可拿到角色。
- 提示词按 CJK 字符约 726–1017 个（JS 字符 1011–1590）；公共层可缓存，角色层随角色稳定。
- 子代理不再收到重复的英文职责描述；preset persona 只保留身份。
- v25 的项目层与个人偏好层在角色层之后插入，不需要改本 ADR 的分层机制；v24 的默认委派策略（MAIN 交付物驱动、WORKER 并行拆分）允许用户在 v25 用个人偏好覆盖阈值，但角色工具面与安全边界不可覆盖。
- 回滚只需从 `cordis.patch.yml` 移除 `moss-session-prompt` 并重装 profile，不涉及数据迁移。
