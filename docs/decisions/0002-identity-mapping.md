# 0002 身份映射：一个 Principal 可绑定多个渠道身份

- 状态：已接受（2026-11-30）
- 日期：2026-11-30
- 相关：[ADR 0001 安全边界](0001-security-boundary.md)、[v3 需求](../versions/v3-pg/prd.md)、[v3 技术设计](../versions/v3-pg/technical-design.md)

## 背景

v2 的 `Principal` 自带一个 `accountId`，并且 `(tenant, account)` 唯一。接入飞书后，同一个人
可能既有 CLI 账号，又有飞书 `union_id`；如果只保留一个 `accountId`，两种渠道会变成两个
Principal，各自拥有 Workspace、Agent 和 Session，无法合并。

可选方案：

- **A**：继续用单一 `accountId`；飞书用 `union_id`，以后需要合并时再加表迁移。
- **B**：现在就把身份映射独立成 `principal_identities`，一个 Principal 可绑定多个渠道身份。

## 决定

采用 **B**：

- `Principal` 不再保存 `accountId`；身份只存在于 `principal_identities`。
- `principal_identities` 的主键是 `(tenant_id, provider, external_id)`，例如
  `('t_default', 'feishu', 'on_xxx')`、`('t_default', 'cli', 'acct_alice')`。
- 入口解析改为 `(tenant, provider, externalId)`；CLI 用 `cli`，飞书用 `feishu`。
- 绑定新身份是显式操作：同一个 Principal 重复绑定幂等；身份已属于另一个 Principal 时
  拒绝，不静默合并。

## 理由

- 渠道身份是长期存在的事实，不应该先塞进 Principal 再拆出来；B 让它只有一个家。
- 飞书是下一个交付单元，现在做避免飞书单元再改领域模型与端口。
- 当前没有生产数据，B 的迁移代价最低；晚做反而要迁移已有 `accountId`。
- A 被否：跨渠道合并会变成一次性数据迁移，且 `Principal` 会同时承担“业务身份”和
  “渠道账号”两种语义。

## 后果

- `Principal`、`PrincipalStore`、`PrincipalService`、`TenancyService.enter` 的签名改变，
  属于共享面变更；v2 的测试与 CLI 要同步改。
- 两个已有 Principal 的合并、身份解绑不在本单元；需要时另立交付单元，定义冲突与迁移策略。
- 每次入口都必须带 `provider`；渠道适配器不能再用“账号字符串”隐式代表身份。
