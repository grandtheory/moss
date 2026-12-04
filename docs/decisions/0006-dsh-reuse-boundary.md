# 0006 · DSH 复用边界

- 状态：已接受（所有者确认“收窄 v6”基线，2026-11-30；远程入口编号顺延为 v8）
- 后续：决策 1、4，以及决策 6 中“每 Principal 一个 DSH Host 待 spike”的部分，已由 [ADR 0008](0008-dsh-web-host.md) 落定（2026-12-02，DSH Web Host / 一 Principal 一 Host）
- 日期：2026-11-30
- 编号注：远程入口原计划 v7；v7 改为工具治理执行面后，本决策中的远程入口编号顺延为 v8，决策内容不变。

## 背景

DSH 0.2.3-alpha.2 已经提供大量宿主能力：`dsh-sdk-jsonrpc-server`、Session 持久化/resume/压缩、审批与权限预设、`dsh-jobs`、`dsh-schedule`、`dsh-web-app`、`dsh-api-gateway`、`dsh-host-authentication-token`。Moss 不应该重复实现这些能力。

但 DSH 的能力有两种不同的暴露方式：

1. **SDK stdio JSON-RPC**：面向进程外客户端，`initialize` 设定模型路由，`session/*` 驱动会话，事件经 stdio 回流。Moss 现在用的就是它。
2. **Web Host/API**：面向 DSH 自己的 Web/Desktop 客户端，单 owner、进程 token/cookie、Typert 远程协议，不是多租户身份接口。

## 决定

1. **Moss 的集成面继续是 DSH SDK stdio**，不接 DSH Web Host/API。后者要接入必须先做 spike；不进入 v6。
2. **DSH 拥有会话事实**：持久化、resume、历史、压缩、投影、审批、权限预设、沙箱、后台作业、定时任务。Moss 不新建第二套会话存储、不实现压缩、不实现审批器、不实现作业队列/调度器。
3. **Moss 拥有归属与生命周期**：Tenant/Principal/Workspace/Agent/Session 归属、PG 元数据、每 Principal UID、Runtime 何时起停、idle 回收、优雅停机、渠道入口。
4. **一个 Session 一个 DSH 进程**。SDK 的 `initialize` 只有一条模型路由，`session/resume` 会把初始化路由写成该 Session 的选择；v5 的 per-Session 模型选择要求不同模型在不同进程。SDK 也没有逐会话关闭/取消，进程生命周期只能由 Moss 管。
5. **以后的调度复用 DSH**：需要 cron/延迟任务时，优先接 `dsh-schedule` / `dsh-jobs`，不在 Moss 里造队列。
6. **v8 远程入口仍走 Moss API**（[ADR 0005](0005-remote-access-boundary.md)）；“每 Principal 一个 DSH Host + SSO 代理”是 v8 的候选方案，需要 spike 后再定，不是本 ADR 的既成结论。

## 理由

- DSH Web Host 的鉴权是单进程 token，不是多租户 OIDC；它的 API 是给自家客户端用的内部协议，没有 Java 客户端。Moss 是 Java 多租户框架，直接接会把身份层和协议稳定性都变成风险。
- SDK 已经封装了 session 持久化、resume、压缩与事件投影；Moss 继续用 SDK，能把增量集中在“进程生命周期 + 归属”上。
- per-Session 模型选择是 v5 已确认的契约；SDK 的进程级 `initialize` 路由决定了必须按 Session 隔离进程。
- 不在 v6 里重造 session/job/scheduler/approval，能显著缩小交付面，也避免两套事实源。
- 上述判断针对 DSH `0.2.3-alpha.2` 的 SDK 契约（`initialize` 单模型路由、`session/resume` 固化会话选择、`shutdown` 只有进程级关闭）；若上游新增逐会话关闭/取消或多路由，另开 ADR 重评，不在 v6 内追认。

## 后果

- v6 的范围收窄为：`TurnGateway` + `MossServer` + 进程生命周期 + idle/stop/优雅停机 + health；不新增 HTTP、会话存储、调度器、审批器。
- SDK 没有逐会话关闭/取消，所以 stop 仍是“关闭进程”；Moss 用 `TurnResult.STOPPED` 区分用户显式停止与内核失败。
- 如果 DSH 以后发布稳定的外部 Host API（含多用户身份或可嵌入客户端），再评估是否替换 SDK stdio；届时另开 ADR。
- v8 远程入口不得直接暴露 DSH 进程/路径/密钥；是否复用 DSH Host 由 spike 决定。
