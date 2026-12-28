// moss-attention-hooks：DSH 原生工具的待处理适配器。
//
// 映射表留在本插件内部，不改原生工具，也不要求用户改全局配置。
// 目前只映射 ask_user_question：工具开始等待用户回答时投递一条
// ASK_QUESTION，工具返回后置 RESOLVED；异常置 CANCELLED。
// v34：把挂起提问登记到 mossPendingInteractions 桥，允许主会话通过
// attention_answer 转达结构化回答；原生答案与外部答案先到先得。
//
// 不修改 DSH 核心：只使用 stock user-questions/request waterfall。

import { randomUUID } from 'node:crypto'

export const name = 'moss-attention-hooks'
export const inject = ['tools', 'mossAttention']

const PRODUCER = 'moss.tools'
const KIND = 'ASK_QUESTION'
const TITLE_MAX = 200
const BODY_MAX = 4000
const PAYLOAD_MAX = 16 * 1024
const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const CONFIRMATION_CHECK_TIMEOUT_MS = 1500

async function hasPendingConfirmation(sessionId) {
  if (typeof sessionId !== 'string' || sessionId === '') return false
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token || typeof fetch !== 'function') return false
  const query = new URLSearchParams({ mainSessionId: sessionId, status: 'pending' })
  try {
    const response = await fetch(
      `${base.replace(/\/+$/u, '')}/moss/web/confirmations?${query}`,
      {
        headers: { Authorization: `Bearer ${token}` },
        signal: AbortSignal.timeout(CONFIRMATION_CHECK_TIMEOUT_MS),
      })
    if (!response.ok) return false
    const data = await response.json().catch(() => null)
    if (!Array.isArray(data?.proposals)) return false
    const now = Date.now()
    return data.proposals.some(proposal => {
      if (proposal?.status !== 'pending') return false
      const expiresAt = typeof proposal?.expiresAt === 'string'
        ? Date.parse(proposal.expiresAt) : NaN
      return !Number.isFinite(expiresAt) || expiresAt > now
    })
  } catch {
    // Control 暂不可用时放行原生提问，不因守卫故障阻塞正常会话。
    return false
  }
}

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

function questionsForPayload(args) {
  const raw = Array.isArray(args?.questions)
    ? args.questions
    : (typeof args?.question === 'string'
      ? [{ id: 'question', question: args.question }]
      : [])
  const mapQuestion = item => {
    if (item === null || typeof item !== 'object') return undefined
    const question = {
      id: typeof item.id === 'string' && item.id !== '' ? item.id : 'question',
      question: typeof item.question === 'string' ? item.question : '',
    }
    if (typeof item.header === 'string') question.header = item.header
    if (typeof item.detail === 'string') question.detail = item.detail
    if (item.multiSelect === true || item.multi_select === true) question.multiSelect = true
    if (Array.isArray(item.options)) {
      question.options = item.options
        .filter(option => option !== null && typeof option === 'object')
        .map(option => ({
          label: typeof option.label === 'string' ? option.label : String(option.label ?? ''),
          ...(typeof option.description === 'string' ? { description: option.description } : {}),
        }))
    }
    if (item.intent !== null && typeof item.intent === 'object'
        && typeof item.intent.kind === 'string') {
      question.intent = { kind: item.intent.kind }
      for (const key of ['approve', 'reject', 'always']) {
        if (typeof item.intent[key] === 'string') question.intent[key] = item.intent[key]
      }
    }
    return question
  }
  const questions = raw.map(mapQuestion).filter(Boolean)
  const size = value => new TextEncoder().encode(JSON.stringify(value)).length
  if (size(questions) <= PAYLOAD_MAX - 512) return questions
  // payload 有 16 KiB 上限：超长时先去掉详细描述，再截短问题文本与选项数。
  const compact = questions.map(question => ({
    ...question,
    question: truncate(question.question ?? '', 300),
    options: Array.isArray(question.options)
      ? question.options.slice(0, 20).map(option => ({ label: truncate(option.label, 120) }))
      : undefined,
  }))
  if (size(compact) <= PAYLOAD_MAX - 512) return compact
  return compact.slice(0, 10).map(question => ({
    id: question.id,
    question: truncate(question.question, 120),
    ...(question.intent === undefined ? {} : { intent: question.intent }),
    ...(question.options === undefined ? {} : { options: question.options.slice(0, 5) }),
  }))
}

export function apply(ctx) {
  const service = ctx.get('mossAttention')
  const attention = service.forProducer(PRODUCER)

  const bridge = () => (typeof ctx.get === 'function'
    ? ctx.get('mossPendingInteractions') : undefined)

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
    if (await hasPendingConfirmation(sessionId)) {
      throw Object.assign(
        new Error('当前会话有等待用户在确认卡片中确认的方案；不要调用 ask_user_question，请直接结束本轮回复，由用户在卡片中确认。'),
        { code: 'E_CONFIRMATION_PENDING' })
    }
    const question = questionText(exec.arguments)
    const interactionId = `int_q_${randomUUID()}`
    const payloadBridge = bridge()
    const questions = questionsForPayload(exec.arguments)
    const handle = sessionId === undefined
      ? undefined
      : payloadBridge?.openQuestion?.({
        interactionId,
        sessionId,
        callId: exec.callId ?? null,
        questions,
      })
    const payload = {
      interactionId,
      tool: 'ask_user_question',
      callId: exec.callId ?? null,
      questions,
    }
    const envelope = {
      kind: KIND,
      title: truncate(question, TITLE_MAX),
      body: truncate(exec.arguments?.context, BODY_MAX),
      refs: sessionId === undefined ? {} : { sessionId },
      actions: [{ id: 'open', label: '去回答', target: 'session' }],
      dismissible: true,
      dedupeKey: truncate(
        `ask:${sessionId ?? 'unknown'}:${exec.callId ?? question}`, 200),
      payload,
    }
    try {
      return await attention.withAttention(envelope, () => next(), { signal: exec.signal })
    } finally {
      if (handle !== undefined) {
        payloadBridge?.close?.(interactionId, { completed: true, outcome: 'tool-finished' })
      }
    }
  })

  // 主会话转达答案 / 原生答案先到先得；没有桥或没有挂起登记时退回原生 next()。
  ctx.on('user-questions/request', async (request, next) => {
    const payloadBridge = bridge()
    const sessionId = request?.agent?.session?.id
    if (payloadBridge === undefined || typeof sessionId !== 'string') return next()
    const handle = payloadBridge.claimQuestion?.(sessionId)
    if (handle === undefined) return next()
    const native = Promise.resolve().then(() => next())
    try {
      const winner = await Promise.race([
        native.then(value => ({ source: 'native', value })),
        handle.decide.then(value => ({ source: 'external', value })),
      ])
      if (winner.source === 'external') {
        const decision = winner.value
        if (decision?.kind === 'answer') {
          handle.complete({ completed: true, outcome: 'external' })
          return decision.answer
        }
        if (decision?.kind === 'decision') {
          const questions = Array.isArray(handle.questions) && handle.questions.length > 0
            ? handle.questions
            : (Array.isArray(request?.questions) ? request.questions : [])
          const approved = decision.outcome === 'allowed-once'
          const answers = questions.map((question, index) => {
            const intent = question?.intent
            const chosen = approved
              ? (typeof intent?.approve === 'string' && intent.approve !== ''
                ? intent.approve : '批准')
              : (typeof intent?.reject === 'string' && intent.reject !== ''
                ? intent.reject : '拒绝')
            return {
              id: typeof question?.id === 'string' && question.id !== ''
                ? question.id : `question-${index}`,
              selected: [chosen],
            }
          })
          handle.complete({ completed: true, outcome: 'external' })
          return { answers }
        }
        throw new Error('pending interactions returned an unknown decision')
      }
      handle.complete({ completed: true, outcome: 'native' })
      return winner.value
    } catch (error) {
      handle.complete({ completed: true, outcome: 'error' })
      throw error
    }
  }, { prepend: true })
}
