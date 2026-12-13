# v28 成果呈现 · 需求

> 本版只做**聊天内联可视化**。HTML 报告文件交付、ResultPack 产物卡属于 v29；Office 编辑属于 v30（选型见记忆 `moss-office-editor-choice`）。

## 用户与场景

Moss 的用户里有大量非技术角色：项目负责人、运营、顾问、业务同事。他们让 Agent 分析、比较、解释、汇报，期望“一眼看到结论”，而不是读一大段文字。

- **现在**：Agent 的输出以纯文字 / Markdown 为主。流程、架构、对比、趋势只能靠文字，或者 Mermaid 代码块、指向文件的 Markdown 图片；非技术用户要读完才能得到结论，图片也常常不可见、不可放大。
- **典型场景**：
  - “比较 A 和 B 两个方案” → 希望看到并排对比图，而不是两段文字。
  - “解释一下这个流程 / 系统怎么跑” → 希望看到流程图或架构图。
  - “这周销售数据怎么样” → 希望看到柱状/折线图，配一句结论。
  - “做一个能调参数的排序算法演示” → 希望看到可交互卡片。
- **现在怎么替代**：去 WorkBuddy 生成、人工画图/截图、或者让用户自己读文字。
- **期望**：像 WorkBuddy 一样，Agent 在聊天里直接渲染 SVG/HTML 卡片；文字只做解释和串联；卡片跟随明暗主题，可打开/放大；需要时展开成独立页面。
- **产品目标（2026-12-13 校准）**：用户在跟 AI 共创时，**先看到一句结论，再看到承载结构与关系的图**；文字只做串联，不是一堵墙。对话面不是“支持画流程图”，而是“让结论可视化”。

## 呈现原则

1. **结论先行**：最终回复第一句是结论（现有 `moss-session-prompt.mjs` 已要求“第一句就是结论”，本版不重复改）。
2. **图承载**：结构、关系、趋势、对比优先用 widget；一张图只讲一件事，单图节点 ≤ 7–8 个。
3. **文字串联**：多张卡片之间必须穿插文字，禁止 `visualize` 背靠背堆叠；正文不复述图内信息。
4. **对话面 vs 文件面**：widget 是即时解释；要保存、分享、归档时再升级为 HTML/Office/飞书/PDF。
5. **不暴露机制**：用自然导语（“这是该流程的示意图”），不说“加载图表模块”。
6. **模型分级**：MiMo 先做简单 SVG/标准图表；复杂交互、D3/Three.js 不在本版验收范围。

## 范围

### 做

1. **安装并启用内联可视化插件**：把 `@nagi-ovo/dsh-visualize@0.1.11` 作为 `moss-web` profile 的依赖写入 `web/src/install-profile.mjs`，在 `web/src/cordis.patch.yml` 挂载；版本 pin，升级走独立改动。
2. **聊天内联卡片**：Agent 通过 `visualize` 输出内联 HTML/SVG fragment，Moss Web UI 在对话中原位渲染；支持 `inline`、`wide`、`page` 三种 surface，以及 `update` 局部修正。
3. **触发约定**：显式请求（“画 / 可视化 / 图 / 对比”）、主动请求（讲解、比较、架构设计）、规格请求（用户给的是视觉产物名词短语）都应出图；复杂主题拆多个 widget，widget 之间穿插文字；不向用户暴露“加载模块”这类机制。约定分三层且不重叠：角色层决定“这个角色能不能用卡片、怎么交付”，`web/src/moss-visualize-guidance.mjs` 只对非 SUBAGENT 会话说明“什么时候值得出图、怎么摆”，Moss 版 `visualize` skill 负责 fragment 契约与静态优先。
4. **主题与可读性**：卡片跟随 DSH 明暗主题；浅色主题用浅背景深文字，深色主题用深背景浅文字；每个形状显式 `fill`，避免回退成黑色。
5. **安全边界**：fragment 先过插件 lint；卡片走不透明源 sandbox iframe + CSP，禁止 `fetch`/XHR/WebSocket/表单；外部静态资源只允许固定 CDN；`data-viz-src` 图片由 Host 嵌入，拒绝 loopback/内网/link-local；卡片不能读宿主页面、cookie、localStorage。
6. **移动端 / TWA**：390px 宽下卡片不横向滚动；高度随内容自适应；卡片可在新窗口打开，`page` 模式显示 launcher。若插件在 TWA 下有限制，写进「已知限制」，不静默降级。
7. **安装与运维**：依赖集变化可被 bootstrap 检测；重复安装幂等；回滚到不含插件的 profile 仍能启动；许可证与第三方通知入库。
8. **验证与记录**：用 MiMo 跑一组代表性提示，记录哪些稳定出图、哪些失败；失败场景写进限制，不假装通过。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 自建 SVG/HTML 渲染器 | DSH 插件已覆盖；自建成本高、安全面大 | 插件无法满足渲染/主题/移动端时 |
| HTML 报告文件交付 / ResultPack 产物卡 | 属于文件交付层，依赖 v27 对工作台/结果包的改动 | v29，v27 合并后 |
| Office 编辑 | 独立能力，依赖 `dsh-onlyoffice` 与 SDK 缓存/镜像 | v30，选型已记录 |
| Mermaid / 位图生成 | 本版聚焦代码可视化；Mermaid 可另行装插件 | 用户明确需要时 |
| 多人协同 / 发布链接 | 需要文档服务器或发布链路 | 后续版本 |
| TUI / headless 渲染 | 插件只在 Web UI 渲染；其他端显示普通工具结果 | 有终端用户需求时 |
| 改 `client.js`、`moss-task-tools.mjs` | 工作台本体改动，与可视化无直接关系 | 后续版本按需 |
| 用 Word/DOCX 承载正式交付 | 交付层定为飞书文档；Word 只保留导出能力 | 用户明确需要本地 Office 时 |
| 飞书渠道卡片 | 渠道 adapter 另定 | C2b 或后续 |
| 图像生成模型（文生图） | WorkBuddy 的图是代码渲染，不是位图；本版不需要 | 需要插画/照片时 |
| 页面级 HTML 报告文件交付 | `mode: "page"` 只在对话里打开独立页面，不导出文件、不进 ResultPack | v29 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/install-profile.mjs` | 否（共享 profile 依赖装配） | 所有 Principal 的 Host |
| `web/src/cordis.patch.yml` | 否（共享 profile 配置） | 所有 Principal 的 Host |
| `web/src/moss-visualize-guidance.mjs` | 否（提示词段落） | 非 SUBAGENT 会话 |
| `web/src/moss-visualize-skill/` | 否（skill provider） | 所有会话的工具说明 |
| `web/src/moss-session-prompt.mjs` | 否（v27 已合并，现由本版收敛角色/公共层） | MAIN/WORKER/SUBAGENT |
| `web/src/moss-role-tools.mjs` | 否（工具可见性） | 所有会话；本版只加 `visualize` 的 SUBAGENT deny |
| `web/src/moss-tool-guard.mjs` | **是**（Tool Guard 转发） | 所有启用 Tool Guard 的会话；本版只让 `visualize` 的卡片 path 不按工作区校验 |
| `core/harness/src/main/resources/tool-catalog.json`、`ToolCatalogBaselineTest.java` | **是**（Tool Guard 目录） | 所有启用 Tool Guard 的部署；本版只加 `visualize` |
| `core/portal/src/main/resources/application.yml`、`.github/workflows/{online,staging}-deploy.yml` | **是**（默认允许列表） | 部署；本版只把 `visualize` 加进默认允许集 |
| `docs/versions/v28-result-presentation/*` | 否 | 交付文档 |
| `docs/decisions/0030-*.md` | 否 | 决策记录 |
| `docs/architecture/overview.md`、`code-map.md` | 否（只在需要时加指针） | 架构事实 |
| `core/domain`、`core/application/port` | **是** | 本版不动 |
| `web/src/moss-workbench-client/client.js`、`moss-task-tools.mjs` | 否，但 v27 占用 | 本版不动 |

## 多面对应

| 操作 | 界面 | DSH 工具 | 配置 / 运维 |
|---|---|---|---|
| 让 Agent 出图 | 聊天内联卡片 | `visualize` | 插件 profile 行 |
| 切换明暗主题 | 卡片跟随 | — | 插件读主题 token |
| 打开 / 放大卡片 | 新窗口 / page launcher | — | 插件内置 |
| 安装 / 升级 | — | — | `install-profile.mjs` + `cordis.patch.yml` |
| 渲染失败 | 卡片错误态或普通工具结果 | 工具返回错误 | Host 日志 |
| 移动端 | 自适应卡片 | 同一工具 | 同一配置 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | `moss-web` profile 能加载插件；配置 dump 里能看到插件行；移除插件后 profile 仍能启动 | 配置检查 + 本地 Host 启动 | T1、T7 |
| A2 | 用 MiMo 跑 4 个代表性提示（流程图、对比图、柱状图、交互卡片），至少 3 个在一轮内产生 `visualize` 并渲染出可见卡片；失败场景不把 fragment 源码倒进正文 | 本地走查 + 会话记录 | T2 |
| A3 | 卡片在浅色/深色主题下都可读；不出现黑底黑字、白底白字；形状有显式 `fill` | 明暗主题截图走查 | T3 |
| A4 | 视觉内容不进入模型上下文：`visualize` 工具结果不回显 fragment，只给确认与元数据；后续轮次不重复 fragment；会话可回放卡片 | 检查工具结果与会话 JSONL | T4 |
| A5 | 恶意 fragment 不能逃逸卡片 sandbox：不能读父页面 DOM/cookie/localStorage，不能发起未授权网络请求；图片不能访问 loopback/内网。内联脚本只允许在卡片的不透明源 iframe 内运行 | 安全用例：`<script>`、`on*`、`fetch`、外链、`data-viz-src` 指向内网 | T5 |
| A6 | 390px 宽下卡片不横向滚动；高度自适应；新窗口/page launcher 可用或记录为限制 | 移动端/TWA 走查 | T6 |
| A7 | 重复 bootstrap 幂等；依赖集变化被检测；回滚到不含插件的 profile 可启动 | 安装/回滚演练 | T7 |
| A8 | 不触发可视化的普通对话、Markdown、Office 预览、项目树、待处理均不受影响 | 回归走查 + 现有测试 | T8 |
| A9 | 插件许可证（BSD-3-Clause）、版本 pin `0.1.11`、第三方通知、ADR 0030 入库；安全边界有记录 | 文档检查 | T9 |
| A10 | 成功出图的回复满足“结论先行 + 图承载 + 文字串联”：第一句为结论；至少一张卡片；卡片之间有文字；正文不重复图内信息；复杂任务正文不超过 8 行 | 本地/预发走查 + 会话记录 | T10 |
| A11 | 显式、主动、规格三类请求至少各有一个用例能触发卡片；简单事实问答不强制出图 | 提示词用例 + 走查 | T11 |
| A12 | 回合完成、工具过程折叠时，卡片仍显示在最终回答下方，不需要展开工具调用 | 预发 UI 走查 | T12 |
| A13 | `mode: "page"` 显示 launcher 卡片，能打开独立页面；TWA/移动端失败时记录为限制 | 预发走查 | T13 |

观测指标（不设数字门槛）：出图率、渲染失败率、折叠后卡片可见率、移动端失败数、卡片打开/页面打开次数。先记录，不在 v28 定 KPI。

## 依赖与前置

- DSH `0.2.3-alpha.2` 满足 `@nagi-ovo/dsh-visualize@0.1.11` 的 peer 依赖范围（0.2.x）。
- Moss 共享 profile 由 `web/src/install-profile.mjs` 安装；插件进依赖集后必须重跑 bootstrap，部署会拒绝旧 `node_modules`。
- 本机 `XIAOMI_API_KEY` 未直接导出，但 `moss-backup/.env` 有 `MIMO_API_KEY`；本地测试通过映射使用，真实部署仍走 `XIAOMI_API_KEY`。
- 本机没有 Docker，PG 用例记为未执行，由 CI 补。
- v27「主会话调度台」已合并，占用 `client.js`、`moss-task-tools.mjs`；本版不碰这两个文件，但会收敛 `moss-session-prompt.mjs` 的角色/公共层。
- ADR 编号：v27 的 PRD 占 0029，本版用 0030。
- 版本号：v27 已被占用，本版用 v28。

## 确认

- 开工单已由所有者确认（2026-12-13）：范围为本版内联可视化，检查点中档；先试 `dsh-inline-visualizer`，因折叠可见性问题改用 `@nagi-ovo/dsh-visualize@0.1.11`（所有者已同意切换）。
- 本需求文档需在 C1 由所有者确认范围与验收后再进入界面/技术设计。
