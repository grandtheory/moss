# 0030 · 对话面采用 DSH 可视化插件

- 状态：已接受（2026-12-13）
- 相关：[v28 需求](../versions/v28-result-presentation/prd.md)、[v28 界面](../versions/v28-result-presentation/interface.md)、[v28 技术设计](../versions/v28-result-presentation/technical-design.md)、[v28 测试方案](../versions/v28-result-presentation/test-plan.md)、[安全边界](0001-security-boundary.md)、[Principal profile overlay](0012-principal-profile-overlay-and-home.md)、[DSH Web 产品面](0017-dsh-web-product-surface.md)

## 背景

用户在跟 AI 共创时，结论常常埋在长文字里；流程图、对比、趋势只能靠 Markdown 或 Mermaid 代码块表达，非技术用户要读完才能得到结论。WorkBuddy 的做法是：模型把 SVG/HTML 片段内联到对话里，浏览器原地渲染；图承载结构与关系，文字只做结论和串联。

Moss 先试了 `dsh-inline-visualizer`。它确实能让 MiMo 调用 `widget_guidelines` / `show_widget`，但卡片挂在 `tool.call.toolview`；Moss 的 `ui-chat` 默认 `transcriptView: compact`，工具过程一折叠，用户就看不到卡片。实际测试里，模型画了 REST vs GraphQL 对比图，用户却回复“我没看到这张图啊”。这不是提示词问题，是卡片位置与折叠展示的问题。

`@nagi-ovo/dsh-visualize` 明确处理了这一点：回合完成、工具过程折叠时，它会把这一轮画出的卡片再显示在最终回答下方。它还支持 `mode: "page"`、图片嵌入、卡片风格与 self-repair。

## 决定

1. **采用 `@nagi-ovo/dsh-visualize@0.1.11`**（BSD-3-Clause）作为 Moss 对话面的内联可视化插件。
2. **工具是 `visualize`**：`create` 接收内联 HTML/SVG `fragment`，`mode: "inline" | "wide" | "page"`；`update` 用 `path` + `old_str`/`new_str` 修正，不重发整段。
3. **折叠展示**：工具过程折叠时，卡片再显示在最终回答下方；这是本版选它的首要原因。
4. **Moss 的提示词覆盖**：插件自带 `visualize` skill，默认允许静态节点图走 Mermaid；Moss 的 `moss-visualize-guidance` 要求静态流程图/架构图/对比图也用卡片，只有用户明确要 Mermaid 源码时才给代码块。
5. **独立提示词插件**：`web/src/moss-visualize-guidance.mjs` 注入“结论先行 / 何时出图 / 多图叙事 / 静态图也用卡片”，不修改 v27 正在改的 `moss-session-prompt.mjs`。
6. **装配在 `moss-web` profile**：`web/src/install-profile.mjs` 增加依赖，`web/src/cordis.patch.yml` 增加 `dsh-visualize` 行。
7. **对话面与文件面分开**：对话里是卡片；需要保存、分享、归档时再升级为 HTML/Office/飞书/PDF。

## 备选

| 方案 | 为什么不选 |
|---|---|
| `dsh-inline-visualizer` | 卡片只挂 `tool.call.toolview`，compact 折叠时不可见；没有 page 模式/图片加载 |
| 保留 inline-visualizer，自写 Moss 视图 | 可行，但要自己复刻折叠展示、page、图片与 lint；工作量大于换插件 |
| Markdown 里写 Mermaid / ASCII 图 | DSH 聊天不保证渲染 Mermaid；非技术用户仍看到代码块 |
| 只出 HTML 报告文件 | 有文件仪式感，不解决对话中的即时理解 |
| 直接嵌飞书文档 | 是协作面，不是对话面；外部数据边界与嵌入限制另议 |

## 后果

### 正面

- 对话里直接看到结论的结构/关系/趋势；折叠工具过程也不会丢卡片。
- `mode: "page"` 给报告/仪表盘留了路；图片嵌入让 matplotlib PNG 等能进卡片。
- fragment lint + self-repair 降低“模型说画了但渲染失败”的概率。
- 无新增 core 端口、数据库表或 Control API；卡片存储按会话隔离在 DSH_HOME。

### 负面 / 已知限制

- 第三方插件，需要 pin 版本并在合并前 review。
- 插件 skill 默认允许静态图走 Mermaid，与 Moss 的产品目标冲突，需要 guidance 覆盖；MiMo 是否听话要测。
- 卡片存储 `$DSH_HOME/visualize/sessions/` 默认不自动清理，需要保留策略。
- page 模式在 TWA/移动端的新标签行为要测。
- 出图质量受模型能力影响；MiMo 先按“简单 SVG + 标准图表”验收。

### 安全

- fragment 走 lint；iframe 不透明源 + CSP；外部静态资源只允许固定 CDN。
- 图片走 Host 路由，拒绝 loopback/内网/link-local，限制大小与格式；卡片不能读宿主页面与密钥。
- 卡片文件在 DSH_HOME 下，按会话隔离；不写 workspace。
- 文件隔离仍由 Principal UID + POSIX 权限负责。

### 运维

- `@nagi-ovo/dsh-visualize` 进 `moss-web` profile 依赖；bootstrap 检测依赖集变化并重装。
- 回滚：移除依赖、`dsh-visualize` 行与 `moss-visualize-guidance` 行，重跑 bootstrap；不涉及数据迁移。
- 卡片存储需要监控占用；v28.1 定保留/清理策略。

## 不做

- 评论、协同、发布链接
- 卡片风格切换（v28 用默认 `whale`）
- 文生图、Mermaid 内联渲染
- TUI / headless 渲染
- HTML 报告文件交付与 ResultPack 产物卡（v29）

## 验证

见 [v28 测试方案](../versions/v28-result-presentation/test-plan.md)：A1–A12，本地跑安装/配置/文档/构建，真实 MiMo 在预发跑 T2/T3/T6/T10/T11/T12，折叠展示是核心用例。
