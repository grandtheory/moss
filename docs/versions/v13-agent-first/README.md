# v13 · Agent 第一公民

> 状态：2026-12-06 建目录与分支，**未过第 1 关**。`prd.md` / `technical-design.md` / `test-plan.md` 是骨架，不是已确认的需求或设计。
>
> 调研全文：[`research.html`](research.html)（现状架构、目标架构、业界/学界参考、DSH 边界、迁移路线）。它是本版的输入，不是权威架构。

## 这一版要做什么

让 Agent 成为 Moss 的一等 Principal：有且只有一个 human owner，可被显式分享给同事，有自己的工作区、会话、任务、申请和产物；Moss 自建产品层，DSH 退为每个 Principal 的执行内核。

本版建议先做一个**共享 Agent 试点**，而不是全面重写前端：

- 1 个营销 Agent、2–3 位同事、1 个内部工具、0 个外部写操作。
- 跑通「归属 → 分享 → 以谁的权限执行 → 任务 → 申请 → 文件 → 审计/用量」。
- 不做：前端全面改版、多 Agent 编制、小红书/淘宝写操作、per-session UID、计费。

## 为什么是现在

- GT 已有 `agent` / `agent_key` / `POST /agent/token`；Moss 已有 `PrincipalKind.AGENT`、`createAgent`、`enterAs`，但两端没有接线。
- Portal 是 BFF，真正的产品界面是 DSH Web Host；共享、任务、申请、文件都还没有一等对象。
- 生产 Tool Guard 未启用；共享前必须先打开，否则「共享」只是借用一个 UID。

## 交付流程

- [ ] 第 1 关 需求 —— 定下来后看一次
- [ ] 第 2 关 界面 —— 会动前端（Agents / Conversation / Tasks / Requests / Files），走
- [ ] 第 3 关 技术设计
- [ ] 第 4 关 测试方案 —— 和上一关一起看一次
- [ ] 第 5 关 实现
- [ ] 第 6 关 验证 / 循环审计 —— 提 PR 前看一次
- [ ] 收口 合并后收工作区 —— 需所有者确认

## 开工前要定的五件事

1. **共享 Agent 的会话隐私口径**：团队可见工作区（v1 可落地），还是 per-session UID（成本高，留到多机）？
2. **会话归属**：Agent-owned + `initiated_by`（推荐），还是发起人-owned？
3. **默认 authority mode**：同事发起默认 `delegated_user`，Agent 自己的资料 `agent_own`；是否接受？
4. **共享角色粒度**：owner / user / viewer 三档，还是一开始就加 operator？
5. **成本归属**：记到 Agent 所有者、发起人，还是两者分摊？

## 目录约定（本版例外）

按 [`docs/versions/README.md`](../README.md)，版本目录通常只放 `prd.md` / `technical-design.md` / `test-plan.md`。本版额外放：

- `README.md`：版本索引、流程与待决问题。
- `data-model.html`：名词与实例关系讨论稿，供第 1 关对齐。
- `research.html`：调研附录，供第 1 关讨论；不属于三份权威文档。

如果所有者不接受这个例外，把 `research.html` 移到 `docs/research/`、删除本文件，三份文档仍按原约定保留。

## 文档

| 文件 | 内容 | 状态 |
|---|---|---|
| [`prd.md`](prd.md) | 用户与场景、范围、验收 | 草稿，待第 1 关 |
| [`technical-design.md`](technical-design.md) | 组件、数据、接口、权限、分期 | 待第 3 关 |
| [`test-plan.md`](test-plan.md) | 验收映射、用例、证据 | 待第 4 关 |
| [`data-model.html`](data-model.html) | Definition / Instance / Session / Case 四层与实例拓扑 | 讨论稿 |
| [`research.html`](research.html) | 现状/目标架构与调研 | 调研输入 |
