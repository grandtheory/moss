# Moss 仓库约定

## 开发流程：一律按 code-dev-sop 走

每个需求、每个 bugfix，先 `skmr skill invoke lijinzhao/code-dev-sop`，再读 [`.dev-sop/profile.md`](.dev-sop/profile.md) 与 [`.dev-sop/audit.md`](.dev-sop/audit.md)。**流程、关卡、判据都在 skill 里，本文件不重复**；这里只写项目约定：

- **默认检查点「中」档**：需求后一次、提 PR 前一次。动架构、动共享面时升「重」，由所有者定。
- **`.dev-sop/` 只有所有者能改**；agent 只能提议，不能改完继续跑。
- 开工前建独立工作区并用 VS Code 打开，开工单里写明路径。

## 四条红线

违反了**不会报错**，所以必须在上下文里等着被撞上：

1. **`core` 是唯一内核**。agents、channels 依赖它的端口，不 fork；依赖方向由 `ArchitectureTest` 守。
2. **公开代码、私有部署**。本仓不含密钥；`.env`、凭据、生产配置只在私有仓。
3. **文件隔离靠每 Principal UID + POSIX 权限**，不是 Tool Guard。Tool Guard 负责策略、审批、审计；它拦不住 `bash`（[ADR 0001](docs/decisions/0001-security-boundary.md)）。
4. **同一事实只有一个家**。架构写 `docs/architecture/`，决策写 `docs/decisions/`，交付单元写 `docs/versions/`；别处只放指针。

## 想知道什么，去哪找

| 想知道 | 读 |
|---|---|
| 项目规范、验证命令、环境 | [`.dev-sop/profile.md`](.dev-sop/profile.md) |
| 审计标准、每关跑什么 | [`.dev-sop/audit.md`](.dev-sop/audit.md) |
| 怎么发布 | [`.dev-sop/release.md`](.dev-sop/release.md) |
| 系统怎么切、模块边界 | [`docs/architecture/overview.md`](docs/architecture/overview.md) |
| 框架代码写在哪一层 | [`docs/architecture/code-map.md`](docs/architecture/code-map.md) |
| 安全边界与授权主体 | [`docs/decisions/0001-security-boundary.md`](docs/decisions/0001-security-boundary.md) |
| 仓库协作策略 | [`docs/repository-policy.md`](docs/repository-policy.md) |
| 分支与工作区规则 | [`.dev-sop/profile.md`](.dev-sop/profile.md) |
| 文档地图 | [`docs/README.md`](docs/README.md) |
