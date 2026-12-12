# v8 DSH Desktop 复用 spike · 需求

- 状态：需求已确认；spike 已完成（2026-12-02），决策建议见[技术设计 §5](technical-design.md#5-spike-结果与路线建议)
- 交付单元：`v8-dsh-desktop-entry`
- 前置：[v7 工具治理执行面](../v7-tool-guard-execution/prd.md)、[ADR 0005 远程访问边界](../../decisions/0005-remote-access-boundary.md)、[ADR 0006 DSH 复用边界](../../decisions/0006-dsh-reuse-boundary.md)

## 用户与场景

- **所有者 / 内部开发者**：已经能在浏览器里用 `dsh --profile web` 和 Agent 对话，但希望有一个桌面 App 形态；不想从零写聊天 UI，想先确认官方 DSH Desktop 能不能作为种子。
- **后续产品用户**：希望在桌面端和手机端使用 Moss 管理的 Agent，而不是只有浏览器或 CLI；本期先不交付这个产品能力，只验证桌面壳的复用路径。
- **现在的替代**：直接用 `dsh --profile web`；或安装社区 DSH Desktop 包装；两者都绕开 Moss 的 Principal/Workspace/Tool Guard/审计。
- **本单元要回答的问题**：官方 DSH Desktop 的哪些部分可以复用、哪些必须替换；它能否在最小改动下接上 Moss/DSH 后端；第一期应该 fork 桌面壳、复用 UI，还是自研薄壳。

成功标准是**一个可运行的桌面 spike + 一个有依据的决策**，不是发布桌面产品。

## 范围

### 做

1. **构建官方桌面端**：从 `deepseek-ai/deepseek-harness` 的 `apps/desktop` 构建 macOS arm64 桌面应用；记录 Node/pnpm/Electron 版本、构建命令与产物路径。
2. **真实模型跑通**：用 Xiaomi provider 配置启动桌面端，完成至少一轮真实模型对话；如果模型能触发工具，记录工具调用结果。
3. **接缝测绘**：查清 Electron 主进程、打包的 DSH runtime、`dsh-api-gateway`、桌面认证/token、IPC/协议、client 插件 roster、更新与遥测的边界；标出 Moss 可以插入的层。
4. **最小接缝原型**：在外部 DSH clone 里做一个最小原型，验证桌面端能否指向外部 DSH Host，或验证替代接缝（例如把 desktop 的 runtime 启动换成可配置后端）；至少完成一次 UI 到后端的往返。无法跑通时，记录具体阻塞点与替代方案。
5. **产出复用决策**：比较“fork 桌面壳”“复用 UI/Electron 壳 + Moss 后端”“自研薄壳”三条路线的改动面、维护成本、升级风险与安全边界，形成 ADR/技术设计结论。
6. **保留证据**：构建日志、桌面窗口截图/录屏、真实模型对话、接缝原型的命令与输出、失败项与未执行项。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 发布产品级桌面安装包、签名、自动更新 | 本期是复用 spike，不承担发布链路 | fork/自研壳方案定下来后 |
| 多租户 OIDC/SSO、Principal/Workspace 切换 | 桌面壳当前是单 owner；身份桥接是 v8 正式实现的核心 | 决策通过后，另开实现单元 |
| 手机 App | 官方没有 DSH 手机端；社区方案另评估 | 桌面路径稳定后 |
| 新 GUI 设计、品牌、主题 | 先验证现成界面是否够用 | 用户确认需要定制时 |
| 飞书审批卡/审批 UI | 与桌面复用无关 | C2b/审批单元 |
| 修改 `core/domain`、`core/application/port` 或产品代码 | spike 不改 Moss 共享面 | 正式实现单元 |
| 合并/修改上游 DSH 仓库 | 只做外部只读/原型 clone | 决定 fork 后 |
| 生产部署、TLS、配额 | 不是本单元目标 | 部署单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `docs/versions/v8-dsh-desktop-entry/`（PRD、技术设计、测试方案） | 否 | 本单元 |
| `docs/decisions/0008-*.md`（若形成决策） | 是（决策权威） | 后续 v8 实现、桌面/远程入口 |
| 外部 `deepseek-harness` clone 的 `apps/desktop`（构建/原型） | 否（不在 Moss 仓库） | 本 spike |
| `docs/architecture/` 指针（若需要） | 是（架构事实） | 后续实现 |
| `core/**` | **不改** | — |

共享面只有 ADR 与架构指针；本单元不修改 Moss 代码、端口签名或运行时行为。

## 多面对应

| 操作 | 桌面 UI | 内部 API / 其他面 |
|---|---|---|
| 启动桌面 App | Electron 窗口 | 本地 DSH runtime / 外部 Host |
| 对话 | 现成 DSH Chat | DSH session/turn 协议 |
| 模型/Provider 配置 | 现成 Settings | DSH profile/patch |
| 接缝原型 | 不改 UI，验证后端指向 | DSH API gateway / IPC |
| Moss 身份/审计 | 本期不接 | 正式实现单元 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 官方 `apps/desktop` 在当前 macOS arm64 上从源码构建成功，产物可启动 | 构建命令退出 0；桌面进程/窗口出现；记录版本与产物路径 |
| A2 | 桌面端完成至少一轮真实 Xiaomi 模型对话 | 窗口截图/录屏 + 会话日志；无模型 key 时记为未执行，不冒充通过 |
| A3 | 产出桌面架构/接缝图，点名 Electron 主进程、runtime、API gateway、auth、IPC、client 插件、更新/遥测 | 技术设计文档含文件/包引用；复核人可按图找到对应代码 |
| A4 | 最小接缝原型完成一次 UI → 后端往返，或给出不可行的具体阻塞与替代方案 | 原型命令/日志；不可行时记录失败点、涉及文件与已验证的替代路径 |
| A5 | 给出 fork / 复用 UI / 自研薄壳的决策建议，含改动面、维护成本、升级风险 | ADR 或技术设计决策节；所有者能据此拍板 |
| A6 | 本单元不修改 Moss `core/**`，文档链接与现有构建保持绿 | `python3 scripts/check_docs.py` 退出 0；`mvn -B -f core/pom.xml verify` 全绿（未改代码也应回归） |
| A7 | 证据可复现：命令、版本、机器、未执行项都写清 | 测试方案结果表 + 证据路径 |

## 依赖与前置

- 官方仓库：`deepseek-ai/deepseek-harness`（MIT），`apps/desktop` 包 `@deepseek-ai/dsh-desktop`；源码在 monorepo，安装包由官方下载页提供。
- 构建环境：Node 24 当前可用；桌面包使用 Electron 44、pnpm/Node 版本要求以 `apps/desktop/package.json` 与实际构建为准；需要预装 pnpm 或按仓库说明。
- DSH profile：`~/.config/moss/dsh-poc/profiles/moss-poc` 已存在；真实模型 key 在私有 backup，不写入仓库。
- 本机 macOS arm64；本单元不验证 Windows/Linux 桌面产物、签名与 Gatekeeper/SmartScreen。
- 无 Docker：PG 相关用例不在本单元；本单元不依赖 Moss PG。
- 外部 clone 只作为参考/原型，不进入 Moss 提交；Moss PR 只含文档/决策。
