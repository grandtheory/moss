// moss-attention-hooks：DSH 原生工具的待处理适配器。
//
// 映射表留在本插件内部，不改原生工具，也不要求用户改全局配置。
// 目前只映射 ask_user_question：工具开始等待用户回答时投递一条
// ASK_QUESTION，工具返回后置 RESOLVED；异常置 CANCELLED。

export const name = 'moss-attention-hooks'
export const inject = ['tools', 'mossAttention']

const PRODUCER = 'moss.tools'
const KIND = 'ASK_QUESTION'
const TITLE_MAX = 200
const BODY_MAX = 4000

function truncate(value, max) {
  if (typeof value !== 'string') return undefined
  if (value.length <= max) return value
  return value.slice(0, max)
}

function questionText(args) {
  if (typeof args?.question === 'string' && args.question.trim() !== '') {
    return args.question.trim()
  }
  if (Array.isArray(args?.questions)) {
    const first = args.questions.find(item =>
      typeof item?.question === 'string' && item.question.trim() !== '')
    if (first !== undefined) return first.question.trim()
  }
  return '需要你的回答'
}

export function apply(ctx) {
  const service = ctx.get('mossAttention')
  const attention = service.forProducer(PRODUCER)

  void service.register({
    producer: PRODUCER,
    kinds: [{ kind: KIND, defaultEnabled: true, ttlSeconds: null }],
  }).catch(error => {
    ctx.logger?.warn?.(`moss-attention-hooks: register failed: ${error?.message ?? error}`)
  })

  ctx.on('tools/execute', async (exec, next) => {
    if (exec?.name !== 'ask_user_question') {
      return next()
    }
    const sessionId = exec.agent?.session?.id
    const question = questionText(exec.arguments)
    const envelope = {
      kind: KIND,
      title: truncate(question, TITLE_MAX),
      body: truncate(exec.arguments?.context, BODY_MAX),
      refs: sessionId === undefined ? {} : { sessionId },
      actions: [{ id: 'open', label: '去回答', target: 'session' }],
      dismissible: true,
      dedupeKey: truncate(
        `ask:${sessionId ?? 'unknown'}:${exec.callId ?? question}`, 200),
    }
    return attention.withAttention(envelope, () => next(), { signal: exec.signal })
  })
}
