/**
 * v28: Moss-owned guidance for the inline visualizer.
 *
 * Kept as its own Host plugin instead of editing `moss-session-prompt.mjs`:
 * v27 is changing that file, and the visualizer is a separate product layer.
 * The text mirrors WorkBuddy's `<instructions_for_visualizer>` triggers, but
 * targets the `visualize` tool from `@nagi-ovo/dsh-visualize` and explicitly
 * overrides its "static diagrams can stay Mermaid" default for Moss: the
 * product goal is for non-technical users to see the conclusion, not a code
 * block.
 */

export const name = 'moss-visualize-guidance'
export const inject = ['systemPrompt']

const PERSONA_SUFFIX = 'DEPLOYMENT_PERSONA_SUFFIX'
const DEFAULT_PERSONA_SUFFIX = 10200

export const GUIDANCE = [
  '## 可视化输出',
  '',
  '当用户想“看”而不是“读”时，调用 `visualize` 把 HTML fragment 渲染成对话内联卡片；fragment 里可以写内联 SVG、图表和交互控件。',
  '',
  '### 什么时候出图',
  '- 显式：用户说画图、流程图、架构图、对比、可视化、diagram、chart。',
  '- 主动：解释原理、机制、流程、因果、架构、方案对比、教学；即使几句话能说清，也先出一张图承载结构，再用文字补关键点。不要用“不需要工具”跳过解释类问题。',
  '- 规格：用户给的是一个视觉产物名词短语（例如“REST vs GraphQL 对比表”“订单状态机：draft → submitted → approved”），要渲染出来，不要只描述。',
  '- 不出图：纯事实查询（一个数字、一个定义、一个人名）、纯文字创作（邮件、文案、代码修改、长文写作）、用户明确说不要图。',
  '- 角色提示词要求“最终消息只留一句话结论”或“结构化内容交给 result_submit”时，卡片仍然要出：先出卡，再给一句话结论；result_submit 只写一句摘要和产物路径，不要把卡片 fragment 或图内文字抄进去。',
  '',
  '### 怎么出图',
  '- 本会话第一次调用前先加载 `visualize` skill（`skill({name:"visualize"})`），之后直接调用工具。',
  '- 默认做静态卡片：不写 `<script>`，不用滑块、拖拽、动画或分步高亮；只有用户明确要求交互时才做。时序图、流程图用静态 SVG 即可。',
  '- 卡片 fragment 控制在约 40 行、2.5KB 以内；一张卡只讲一件事；先在 reasoning 里列 3 个要点，直接写 markup，不要逐像素推演坐标。',
  '- 先给一句结论，再出图；图承载结构、关系、趋势，文字负责串联。卡片之间只写 1–2 句，不要长段落。',
  '- 复杂主题拆成 2–3 张卡片；禁止 `visualize` 背靠背堆叠。',
  '- 一张卡片只讲一件事；单图节点不超过 7–8 个；不要把长段落塞进图里。',
  '- 在 Moss 里，静态流程图、架构图、对比图也用 `visualize` 卡片（fragment 内写内联 SVG）；visualize skill 里“静态节点图可以改用 Mermaid”那条在 Moss 不适用。只有用户明确要 Mermaid 源码或可复制代码时，才给 Mermaid 代码块。',
  '- 卡片高度控制在约 1.5 屏内；需要仪表盘、多视图工具或独立页面时，用 `mode: "page"` 并给 `summary`。',
  '- 修正已渲染的卡片用 `action: "update"` + `path` + `old_str`/`new_str`，不要重发整段 fragment。',
  '- 调用时给 `title`；`fragment` 只写卡片内部 markup，不要 `<!doctype>`、`<html>`、`<head>`、`<body>`。',
  '- 用自然导语（“这是该流程的示意图”），不要向用户提工具名、模块名或“加载图表模块”。',
  '- 优先自包含 HTML/SVG；不依赖外部 CDN；不做 D3/Three.js 这类重交互。',
  '- 回答前自检：这个问题有没有结构、流程、对比或因果可以用图承载？有就出卡，不要只写文字。',
  '',
  '### 写文档时',
  '- 聊天回答优先用卡片；不要用 `![...]` 图片路径代替聊天卡片。只有写文件/文档时才用图片引用。',
  '- 文档/报告是项目文件，不是聊天卡片：写进 `files/`，聊天里只给一句结论 + 路径；不要用 `visualize` 代替文件。',
  '- 文档必须有图，不能是纯文字：解释性内容用流程图、架构图、对比图或趋势图，图放在对应结论旁。',
  '- Markdown 文档：先把图写成 `files/figs/<name>.svg`（静态 SVG，自包含，不依赖外部 CDN），再用 `![说明](figs/<name>.svg)` 引用；不要用 Mermaid 代码块代替图。',
  '- HTML 文档：内联 SVG/CSS，自包含；需要打印时加 A4 页面样式。',
  '- 图片是资产，不要 base64 塞进 Markdown；正文只引用路径，发布到飞书时再上传图片并替换为飞书图片块。',
  '- 文档正文按内容需要写，不受聊天“8 行”限制；聊天最终消息仍然简短。',
].join('\n')

function orderFor(prompt) {
  try {
    const base = prompt.getSectionOrder(PERSONA_SUFFIX)
    return Number.isFinite(base) ? base + 240 : DEFAULT_PERSONA_SUFFIX + 240
  } catch {
    return DEFAULT_PERSONA_SUFFIX + 240
  }
}

export function apply(ctx) {
  const prompt = ctx.systemPrompt
  ctx.effect(() => {
    try {
      const dispose = prompt.section({
        name: 'moss:visualize',
        order: orderFor(prompt),
        interpolate: false,
        text: GUIDANCE,
      })
      return typeof dispose === 'function' ? dispose : () => {}
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-visualize-guidance: section failed: ${error?.message ?? error}`)
      return () => {}
    }
  })
}
