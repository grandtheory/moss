# 0007 · Tool Guard 的授权、审批与审计边界

- 状态：已接受（所有者确认，2026-12-02）
- 后续：决策 3 的“每个 Runtime 绑定一个 session”已由 [ADR 0008](0008-dsh-web-host.md) 调整为按 Principal 服务、按采纳 ledger 校验 session（2026-12-02）
- 日期：2026-12-02
- 关联：[ADR 0001](0001-security-boundary.md)、[ADR 0005](0005-remote-access-boundary.md)、[ADR 0006](0006-dsh-reuse-boundary.md)

## 背景

Moss 运行多个 Principal 的 Agent。DSH 0.2.3-alpha.2 的审批 seam 回答的是“当前会话/当前用户自己的操作是否继续”：

- `ApprovalOutcome` 只有 `allowed-once` 放行，`rejected`、`cancelled`、`unavailable` 都拒绝；
- 会话策略只有 `ask` / `never`，`never` 在应答者之前确定拒绝；
- `ApprovalRequest` 只带 agent、toolName、callId、reason，**不带工具参数**；
- permission presets 是面向当前用户的粗粒度预设。

它没有 Principal/Workspace/Agent 的资源所有权模型，也无法让“另一个 Principal”来批准。Moss 需要补的正是这层：平台授权，以及跨 Principal/外部资源的单次审批。另一方面，用户自己范围内的 Bypass/自动批准规则 DSH 已经有，Moss 再实现会变成第二套策略引擎；同一个动作也可能同时触发 DSH 和 Moss 两张审批卡。

## 决定

1. **Tool Guard 只做平台授权与跨边界审批**：
   - 平台授权：角色、工具目录、工具风险上限、自己 workspace 的路径约束、未知工具 deny；
   - 跨 Principal：资源 owner 不是调用方时，由资源所有者做单次审批（C2a 不提供预配置替代审批人/委托）；
   - 外部/租户资源：由配置的单个租户审批人 Principal 审批；
   - 自己范围内的“要不要做”交给 DSH 的 approval/presets，Moss 不返回 ask。
2. **工具分类由服务端目录决定**：每个工具声明 `scope = SELF | CROSS_PRINCIPAL | EXTERNAL`、`risk`、是否启用、是否需要 path。未知或未启用工具一律 deny；插件上报的风险不作为授权依据。
3. **内部传输**：Moss 在回环地址（`127.0.0.1:0`）上提供 `authorize` / `dispatched` / 审批状态接口；每个 DSH Runtime 一个随机 token，token 绑定该 Runtime 的 tenant/principal/workspace/agent/session，请求身份必须与绑定一致。token 通过子进程环境注入；不绑定公网地址。
4. **turn 身份由服务端解析**：插件只上报 `sessionId` + `toolCallId`；Moss 从 turn 账本取当前在途 turn，并把 `turnId` 写入审计。没有在途 turn、session 不匹配或 turn 已结束 → deny。插件不需要也不允许自报 turnId。
5. **审批是单次、可过期、不可提权**：
   - `ask` 只可能来自 `CROSS_PRINCIPAL` / `EXTERNAL`；`SELF` 永远只返回 allow/deny；
   - 调用方不能批准自己的跨 Principal 请求；
   - 批准只对当前 `turnId + toolCallId` 有效，过期/已用/拒绝即失效；
   - 平台授权是上限，审批不能把 deny 变成 allow，也不能扩大长期能力。
6. **审批通道不在本单元**：C2a 只交付 `ApprovalPort`、状态机和审计；飞书卡与回调是 C2b。没有审批通道时，`ask` 到期即 deny；v7 一期更严格，服务端在 would-be ask 时直接 deny（`E_APPROVAL_NOT_ENABLED`），不创建 pending 审批行。
7. **审计只追加、不记完整参数**：记录 actor、资源 owner、tool、scope、risk、path、args digest、decision、reason、approval、approver、dispatched 时间；不记录完整参数、密钥或文件内容。授权/审批/派发任一写入失败都 deny。
8. **不与 DSH 审批重叠**：同一动作只允许一个 gate 返回 ask。DSH 原生工具走 DSH 的 self-consent；Moss 的跨 Principal/外部工具不依赖 DSH `approval/request`。如果将来需要把 DSH 的自审批展示到飞书，那是 C2b 的 DSH approval 适配器，不是 Tool Guard 策略。
9. **取代关系**：本 ADR 取代 [ADR 0001](0001-security-boundary.md) §2 中 Tool Guard 的请求体身份、客户端上报 turn、风险/ask 规则；ADR 0001 关于文件边界与 `bash` 不可拦截的结论仍然有效。

## 理由

- **为什么不用 DSH 审批处理跨 Principal**：DSH 的 answerer 服务当前用户，会问错人；`ApprovalRequest` 不带 path/args，无法做资源所有者与路径校验；会话级 `ask/never` 也没有 Principal 资源模型。
- **为什么不让插件本地放行**：策略、角色、路径和审计都在 Moss；插件本地豁免会形成两套策略，无法保证一致。
- **为什么不用一个共享 token**：一个 token 被任一 DSH 进程拿到就能冒充其他 Principal；token 必须绑定 Runtime 身份。
- **为什么先回环 HTTP 而不是 UDS**：ADR 0001 的契约是 HTTP；回环 + token 足够先闭环，传输层做成端口，UDS 以后可替换。
- **为什么审批不能由调用方批**：跨 Principal 的核心就是资源所有者同意；调用方自批等于没有边界。
- **为什么 audit 失败也 deny**：没有记录的执行无法审计，也违反“先记录再执行”；可用性让位于安全边界。

## 后果

- 新增 PG 迁移（角色/授权、授权审计、审批、派发），生产启用要求 PG；内存模式只用于开发/测试，重启丢审计。
- `--tool-guard` 默认关闭；v7 的 DSH 执行插件安装后仍默认关闭，部署显式开启。开启前必须为 Principal 配置角色与工具授权，否则全部 deny。
- 每个 DSH Runtime 启动时签发 token、关闭时撤销；token 泄漏面限制在该 Runtime 的身份范围内。token 通过环境注入，拿到 `bash`/`plugin_manager` 的 Principal 可以读取并伪造自己会话的 authorize/dispatched 审计；这是 ADR 0001 “Tool Guard 拦不住 bash”的边界，不是跨 Principal 提权。
- 审批人配置最小化：跨 Principal 默认资源所有者；外部资源用租户管理员 Principal；预授权 ACL、审批人委托不在本单元。
- v7 已实现 `moss-tool-guard` DSH 执行插件与工具目录对齐（一期审批关闭，would-be ask 直接 deny，不进入过期流程）；插件安装在共享 `baseHome/plugins`（0444），Runtime 启动必须等到插件就绪标记，避免 DSH 忽略插件激活失败后裸跑。飞书审批卡与跨边界审批由后续单元实现，C2a 的接口形状仍是权威。
- 如果 DSH 将来提供多用户资源所有权或可携带参数的外部审批 API，另开 ADR 重评是否替换回环端点。
