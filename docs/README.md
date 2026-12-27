# 文档地图

> 同一事实只有一个家。这里说明每类文档放哪、谁是权威。

| 想知道 | 读 | 权威性 |
|---|---|---|
| 系统怎么切、模块边界、安全模型 | [`architecture/overview.md`](architecture/overview.md) | 架构权威（目标态；实现状态见 README Status） |
| 框架代码写在哪一层、加代码前怎么判断 | [`architecture/code-map.md`](architecture/code-map.md) | 代码结构权威 |
| 系统图 | [`architecture/system-diagram.html`](architecture/system-diagram.html) | 图示，服从 overview |
| 多节点 Assignment 目标架构与路线图 | [`architecture/multi-node-assignment/ROADMAP.md`](architecture/multi-node-assignment/ROADMAP.md) | 目标方案（v37 已锁定；服从 overview） |
| Agent 网络早期调研与背景（历史资料，非现行架构权威） | [`architecture/agent-collaboration/agent-network-architecture.html`](architecture/agent-collaboration/agent-network-architecture.html) | 历史调研；现行架构以 overview 与 ADR 0042–0047/0049/0050/0051 为准 |
| Portal 接入 Lattice / 本地 Project Agent 只读视图 | [`versions/v47-portal-agent-onboarding/`](versions/v47-portal-agent-onboarding/) · [ADR 0051](decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md) | 该版本权威（默认关闭、严格 read-through、只读 5 op/SSE、v38 式项目列表融合） |
| v42 薄网络拓扑模型图（ADR 0042–0045） | [`architecture/agent-collaboration/agent-network-topology-v42.html`](architecture/agent-collaboration/agent-network-topology-v42.html) | 图示；服从 v42 技术设计与 ADR |
| Agent 协作架构重构工作清单 | [`architecture/agent-collaboration/ROADMAP.md`](architecture/agent-collaboration/ROADMAP.md) | 草案（工作清单；架构权威服从 overview 与 ADR） |
| 为什么这么定 | [`decisions/`](decisions/) | 决策权威（ADR） |
| 仓库协作策略（单核、agents、channels、部署边界） | [`repository-policy.md`](repository-policy.md) | 协作权威 |
| 分支与工作区规则 | [`../.dev-sop/profile.md`](../.dev-sop/profile.md) | 流程权威 |
| 某个交付单元的需求、设计、测试方案 | [`versions/`](versions/) | 该版本的权威 |
| 开发流程、验证命令、环境 | [`../.dev-sop/profile.md`](../.dev-sop/profile.md) | 流程权威 |
| 每关跑什么检查 | [`../.dev-sop/audit.md`](../.dev-sop/audit.md) | 审计权威 |
| 怎么发布、回滚边界 | [`../.dev-sop/release.md`](../.dev-sop/release.md) | 发布权威 |

## 写作约定

- 架构与代码地图用中文写，代码标识符保持英文。
- ADR 只写「决定了什么、为什么、影响」；不复述架构。
- 交付单元文档只描述相对现状的增量，不复述 `architecture/` 里已有的事实。
- 文档改动要能通过 `python3 scripts/check_docs.py`。
