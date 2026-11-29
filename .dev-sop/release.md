# moss · 发布

> 开发流程的终点是绿 PR；从这里开始才是发布，由所有者决定。

## 版本

- Git tag：`vX.Y.Z`；`0.x` 表示框架尚未稳定，接口可改。
- 交付单元编号 `vN`（`docs/versions/`）与发布版本是两套编号，不互相推导。

## 环境与流水线（5 个 workflow）

沿用 SkillMaster 的标准：**CI 与 Build、Build 与 Deploy 分开**。

| # | Workflow | 触发 | 做什么 |
|---|---|---|---|
| 1 | CI | pull request（当前实现为任意目标分支）、push `main`、手动触发 | 跑 `check_docs`、ADR 编号、`mvn verify`；不产出发布物 |
| 2 | Staging Build | push `staging` | 打包候选产物并上传 artifact；不碰主机 |
| 3 | Staging Deploy | 手动，限 `staging` | 把指定候选放到预发主机；需审批 |
| 4 | Online Build | push `main` | 打包线上产物并上传 artifact；不碰生产 |
| 5 | Online Deploy | 手动，限 `main`，可指定 sha | 把指定产物放到生产；需审批 |

**当前状态**：只有 CI 已实现（还同时跑 `main` 的 push）。其余四个 workflow、`staging`
分支与部署目标，等第一个可部署产物出现时作为独立交付单元落地；在此之前不建空
workflow，也不宣称已有预发/生产环境。

## 发布步骤

1. 合并后的 `main` 上 CI 绿。
2. 写发布说明：有对应交付单元时取 `prd.md` 的验收结论；只有 bugfix 时取相关 PR 描述。写明「做了什么」与「没做什么」。
3. 打 tag 并创建 GitHub Release。
4. 更新 `docs/architecture/overview.md` 中与发布相关的状态描述（如果有）。

## 不做

- 暂不发布到 Maven Central，也无签名产物。
- 暂不打容器镜像；运行沙箱是后续建设。
- 发布不回滚：有问题的版本打补丁号，不移动已有 tag。

## 部署

生产部署清单、环境配置与密钥在**私有仓**，不在本仓。本仓只保证 `core` 的构建与测试可复现。
