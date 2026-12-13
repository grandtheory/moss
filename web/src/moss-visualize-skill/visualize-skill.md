# Visualize（Moss）

角色提示词决定你的角色是否可以用卡片；这份契约只讲**怎么画**。

## 默认静态

先做一张能看懂的静态卡片，不要做交互。

- 时序图、流程图、架构图、对比图：静态内联 SVG，不写 `<script>`。
- 只有用户明确要求“可调参数 / 拖动 / 滑块 / 动画 / 分步高亮”时，才加控件。
- fragment 目标 40 行、2.5KB 以内；硬上限 1MB。
- 一张卡只讲一件事；单图节点不超过 7–8 个；不要把长段落塞进图里。
- 先在 reasoning 里列 3 个要点，直接写 markup；不要逐像素推演坐标。

## 调用

`visualize({ title, fragment, mode?, summary? })`：

- `title`：卡片标题，必填。
- `fragment`：只写卡片内部 markup，不要 `<!doctype>`、`<html>`、`<head>`、`<body>`。
- `mode`：`inline`（默认，跟随聊天列宽）、`wide`（并排比较）、`page`（看板/多视图/全屏演示/长流程，必须给 `summary`）。
- 修正已渲染的卡片：`action: "update"` + `path` + `title` + 精确的 `old_str`/`new_str`；小于 20 行、少于 5 处的修正才用 update，更大改动重新 create；不要重发整段 fragment。`path` 在项目外，不要用文件工具读写它。

## Fragment 规则

- 根元素给一个唯一 ID，用 `document.getElementById(...)` 定位；不要依赖 `document.currentScript`。
- 内联 `<script>` 和 `<style>` 可以写，但默认静态时不要写脚本。
- 禁止 `fetch`、XHR、WebSocket、表单提交；网络会被阻断且不报错。
- 外部静态资源只允许固定 CDN（cdnjs、esm.sh、jsdelivr、unpkg、Google Fonts、Bunny Fonts），必须锁版本；能用内联就内联。
- 颜色一律用主题变量或 `light-dark()`，例如 `var(--foreground)`、`var(--border)`、`var(--viz-series-1)`；不要硬编码颜色。
- 不要自己声明 `color-scheme`；宿主已经处理了明暗主题。
- 图片用 `<img data-viz-src="figs/plot.png" alt="…">`：工作区路径或公网图片；支持 PNG/JPEG/GIF/WebP/SVG，单张 ≤5MB、合计 ≤12MB、最多 16 张；必须给 `alt`。
- 卡片高度约 1.5 屏以内；`page` 模式才做长页面和 sticky 页头。

## lint 错误

工具结果里的 `VZ` 错误表示卡片没有渲染。读错误、改 fragment，再 create 或 update；不要在回复里说图已生成。

## 交互（仅在明确要求时）

- 用 `dshViz.bind(root, render)` 绑定控件；控件用 `name` 或 `data-viz-param`，`[data-viz-out="key"]` 显示返回值。
- 含滑块、选项等控件的卡片，容器必须加 `data-viz-keep`，更新后保留用户选择；状态用 `dshViz.state`。
- 每个控件都必须可见地改变输出；不要为了“看起来高级”加控件。

## Mermaid

在 Moss 里，静态流程图、时序图、架构图、对比图都用卡片（fragment 内写内联 SVG）。只有用户明确要 Mermaid 源码或可复制代码时，才给 fenced Mermaid 代码块。

## 文档

这份契约只针对聊天卡片。文档/报告按公共提示词和角色提示词写成项目文件，不要用卡片代替文件。

## 回复

卡片周围只写 1–2 句：一句结论或“这张图说明什么”。不要提工具、fragment、文件或这套机制，也不要把 markup 贴进回复。
