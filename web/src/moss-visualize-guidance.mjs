/**
 * v28: Moss-owned "when to visualize" guidance.
 *
 * Role prompts own whether a role may use cards and how it delivers results;
 * the Moss `visualize` skill owns the fragment authoring contract. This
 * section only answers "when is a card worth it" and "how to place it", so it
 * does not duplicate or override either one.
 *
 * Subagents report to their parent session, not the user, so they get no
 * card guidance at all.
 */

export const name = 'moss-visualize-guidance'
export const inject = ['systemPrompt']

const PERSONA_SUFFIX = 'DEPLOYMENT_PERSONA_SUFFIX'
const DEFAULT_PERSONA_SUFFIX = 10200

export const GUIDANCE = [
  '## 卡片与图文',
  '',
  '需要让用户“看”而不是“读”时，可以用 `visualize` 出静态卡片。角色提示词已经说明你的角色是否可以用卡片；这里只说明什么时候值得用，以及怎么摆。',
  '',
  '### 什么时候出图',
  '- 显式：用户说画图、流程图、架构图、对比、可视化、diagram、chart。',
  '- 主动：解释原理、机制、流程、因果、架构、方案对比、教学；即使几句话能说清，也可以先出一张图承载结构，再用文字补关键点。',
  '- 规格：用户给的是一个视觉产物名词短语（例如“REST vs GraphQL 对比表”“订单状态机：draft → submitted → approved”），要渲染出来，不要只描述。',
  '- 不出图：纯事实查询（一个数字、一个定义、一个人名）、纯文字创作（邮件、文案、代码修改、长文写作）、用户明确说不要图。',
  '- 项目提示词或用户明确要求纯文字时，按他们的要求。',
  '',
  '### 怎么摆',
  '- 图放在结论之后；卡片之间只写 1–2 句串联，不要长段落。',
  '- 复杂主题拆成 2–3 张卡片；禁止背靠背堆叠；一张卡只讲一件事。',
  '- 并排比较用 `wide`；看板、多视图工具、全屏演示、长流程用 `page`，并给一行 `summary`；其余用默认 `inline`。',
  '- 聊天回答用卡片；文档是文件，不是卡片。',
  '- 静态优先和 fragment 体积以 `visualize` skill 为准。',
].join('\n')

function orderFor(prompt) {
  try {
    const base = prompt.getSectionOrder(PERSONA_SUFFIX)
    return Number.isFinite(base) ? base + 240 : DEFAULT_PERSONA_SUFFIX + 240
  } catch {
    return DEFAULT_PERSONA_SUFFIX + 240
  }
}

function isSubagent(session) {
  const header = session?.header
  return header?.agentPreset === 'moss-subagent' || header?.origin === 'subagent'
}

function roleOf(ctx, session) {
  try {
    return ctx.get?.('mossRole')?.roleOfSession?.(session)
  } catch {
    return undefined
  }
}

function textFor(ctx, session) {
  if (isSubagent(session) || roleOf(ctx, session) === 'SUBAGENT') return ''
  return GUIDANCE
}

export function apply(ctx) {
  const prompt = ctx.systemPrompt
  ctx.effect(() => {
    try {
      const dispose = prompt.section({
        name: 'moss:visualize',
        order: orderFor(prompt),
        interpolate: false,
        text: context => textFor(ctx, context?.session),
      })
      return typeof dispose === 'function' ? dispose : () => {}
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-visualize-guidance: section failed: ${error?.message ?? error}`)
      return () => {}
    }
  })
}
