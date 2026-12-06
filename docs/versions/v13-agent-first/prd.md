# v13 Agent 第一公民 · 需求（草稿）

> 状态：草稿，**未过第 1 关**。范围、验收与「不做」都要在 C1 与所有者确认；完整调研见 [`research.html`](research.html)，名词与实例关系见 [`data-model.html`](data-model.html)。

## 用户与场景

（待补：营销 Agent 的所有者；被分享的同事；Agent 自身作为 API 调用方。现在他们分别用什么替代。）

## 范围

### 做（草案）

1. **Agent 身份桥**：GT 的 `agent_key` 换 `aud=moss` 的短时 token；Moss 把 GT agent `prn_` 映射到自己的 Agent Principal；没有 human owner 的 Agent 不能启用。
2. **Agent Host**：独立 osUid、`DSH_HOME`、workspace；按需启动、空闲回收、最大并发与队列；注入 `agent_id` / `grant_id` / `initiator` / `authority_mode`，不注入人类密钥。
3. **共享**：owner 创建 Agent，给同事发 grant（角色 + 有效期），撤销即时生效；同事从 Agents 页进入，不靠链接。
4. **会话**：Agent-owned Session，带 `initiated_by`、`grant_id`、`authority_mode`；发起人看自己的会话，owner 看元数据/任务/审计。
5. **任务与申请**：durable Task（A2A 风格状态）；Request/Approval 收件箱，单次、可过期、按权限路由；高风险动作才停。
6. **文件**：workspace / 会话 scratch / 已发布产物三层；列表、预览、下载、上传、发布；不做整台服务器的文件管理器。
7. **账本**：按 task / turn / actor 记 token 与外部调用；owner 能看到 Agent 用量。
8. **Tool Guard 前置**：共享试点前打开生产 Tool Guard，给出默认策略（自动 / 审批 / 禁止）。

### 不做（草案）

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 前端全面改版 | 先用最小产品面验证共享语义；改版放到 P3 | v13 试点通过后 |
| 多 Agent 编制 / 跨 Host 协作 | 一个 Agent 一个 Host 先跑通权限与账本 | 多机与队列稳定后 |
| 小红书 / 淘宝写操作 | 无个人官方 API；代操作有封号与合规风险 | 只读接入验证后，另开单元 |
| 每会话独立 UID / 沙箱 | 2c4G 上不现实；v1 先接受团队可见工作区 | 多机后评估 |
| 计费 / 收费 | 先有 usage 与配额，再谈计费 | 试点有真实消耗后 |
| 无主 Agent / Agent 自我授权 | 违反「每个人类可追责」的不变量 | 不做 |

## 拥有面

（待第 1 关确认。草案：`core/domain` 的 Agent/Grant/Session/Task/Request/Artifact；`core/application` 的端口与用例；`core/portal` 的产品 API 与页面；`docs/decisions/` 新 ADR。`core/domain` 与 `core/application/port` 是共享面，需串行。）

## 多面对应

（待第 2 关：Home/Agents、Conversation、Tasks、Requests、Files；API；CLI / 飞书后续。）

## 验收与指标

（待第 1 关确认；每条必须映射到 [`test-plan.md`](test-plan.md) 的用例。）

| # | 验收标准（草案） | 怎么判定 |
|---|---|---|
| A1 | 一个没有人类会话的 Agent 能用 `agent_key` 换 token，完成一次任务 | API 调用 + 审计能看到 acting agent + owner |
| A2 | 同事被 grant 后能进入 Agent、发起任务；撤销后下一次工具调用失败 | 两个账号实测 + 撤销后复测 |
| A3 | 同事看不到他人的会话正文；owner 能看到任务、用量与审计 | 越权读取被拒；owner 视图有数据 |
| A4 | 高风险工具触发 Request，批准后才执行；普通读/查不停 | Tool Guard 日志 + Request 状态 |
| A5 | 文件三层可浏览、可发布；跨 Principal 文件不可读 | UI 操作 + 跨 UID `cat` 被拒 |
| A6 | 所有执行都能归到 task / initiator / authority mode，成本可汇总 | 账本查询 |

## 依赖与前置

- GT：Agent 身份与 token exchange 的生产配置；邀请/预授权（任务 #80）用于同事 onboarding。
- Tool Guard 生产开关与默认策略；审批路由到 Moss Request。
- 一个内部工具（如内容库/表格）作为试点工具；外部渠道暂不接写操作。
- 单机 2c4G 容量评估：试点期限制 1 个 Agent、按需启动。
