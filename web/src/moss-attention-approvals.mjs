// moss-attention-approvals：DSH 原生审批的待处理适配器。
//
// 工具 / 沙箱审批走 ctx.approval 的 approval/request waterfall。本插件在
// 原生审批 answerer 之前投递一条 TOOL_APPROVAL，再 next() 让原生卡继续
// 工作；原生允许 / 拒绝 / 取消 / 不可用后，按同一结果收口。
//
// v34：把挂起审批登记到 mossPendingInteractions 桥，主会话可在用户通过原生
// 确认后（attention_decide）转达决定；原生卡与外部决定先到先得。
//
// session_spawn 自己已经投递 moss.approval/APPROVAL，这里必须跳过，避免一个
// 审批出现两条待处理；attention_decide 自身的确认也不投递待处理，避免递归。

import { randomUUID } from 'node:crypto'

export const name = 'moss-attention-approvals'
export const inject = ['mossAttention']

const PRODUCER = 'moss.tools'
const KIND = 'TOOL_APPROVAL'
const TITLE_MAX = 200
const BODY_MAX = 4000
const SKIPPED_TOOLS = new Set(['session_spawn', 'attention_decide'])

function truncate(value, max) {
  if (typeof value !== 'string') return undefined
  if (value.length <= max) return value
  return value.slice(0, max)
}

function titleOf(request) {
  const tool = typeof request?.toolName === 'string' && request.toolName !== ''
    ? request.toolName : '工具'
  return truncate(`审批：${tool}`, TITLE_MAX)
}

function dedupeKeyOf(request) {
  const sessionId = request?.agent?.session?.id ?? 'unknown'
  const id = request?.callId ?? request?.toolName ?? 'unknown'
  return truncate(`approval:${sessionId}:${String(id)}`, 200)
}

export function apply(ctx) {
  const service = ctx.get('mossAttention')
  if (service === undefined) return
  const attention = service.forProducer(PRODUCER)
  const bridge = () => (typeof ctx.get === 'function'
    ? ctx.get('mossPendingInteractions') : undefined)

  // 首次审批可能在注册完成前到达；监听器先等这个 promise，避免 403。
  const ready = Promise.resolve(service.register({
    producer: PRODUCER,
    kinds: [{ kind: KIND, defaultEnabled: true, ttlSeconds: null }],
  })).catch(error => {
    ctx.logger?.warn?.(`moss-attention-approvals: register failed: ${
      error?.message ?? error}`)
  })

  function transitionQuietly(item, state, reason) {
    if (typeof item?.attentionId !== 'string') return
    try {
      void attention.transition(item.attentionId, state, reason).catch(failure => {
        ctx.logger?.warn?.(`moss-attention-approvals: transition ${
          item.attentionId} failed: ${failure?.message ?? failure}`)
      })
    } catch (failure) {
      ctx.logger?.warn?.(`moss-attention-approvals: transition ${
        item.attentionId} failed: ${failure?.message ?? failure}`)
    }
  }

  // 必须 prepend：原生 answerer 也是 waterfall 监听器，先注册者先执行；
  // 不抢在它前面，浏览器已打开会话时本插件可能永远收不到请求。
  ctx.on('approval/request', async (request, next) => {
    // session_spawn 的审批由 moss-task-tools 自己投递，不能重复。
    if (SKIPPED_TOOLS.has(request?.toolName)) return next()
    // 已经取消的请求不再创建事项，也不再进入瀑布。
    if (request?.signal?.aborted) return next()

    await ready

    const sessionId = request?.agent?.session?.id
    const interactionId = `int_a_${randomUUID()}`
    const payloadBridge = bridge()
    const handle = sessionId === undefined
      ? undefined
      : payloadBridge?.openApproval?.({
        interactionId,
        sessionId,
        toolName: request?.toolName,
        callId: request?.callId ?? null,
        reason: truncate(request?.reason, 1000),
      })
    // 不转发 request.signal：即使原生审批随后取消，也要先拿到 attentionId
    // 才能把待处理项一起收口。emit 与 next() 并行，不让 Control 延迟原生卡。
    const itemPromise = attention.emit({
      kind: KIND,
      title: titleOf(request),
      body: truncate(request?.reason, BODY_MAX),
      refs: sessionId === undefined ? {} : { sessionId },
      actions: [{ id: 'open', label: '去审批', target: 'session' }],
      dismissible: false,
      dedupeKey: dedupeKeyOf(request),
      payload: {
        interactionId,
        tool: 'approval',
        toolName: request?.toolName ?? null,
        callId: request?.callId ?? null,
        reason: truncate(request?.reason, 1000) ?? null,
      },
    }).catch(error => {
      ctx.logger?.warn?.(`moss-attention-approvals: emit failed: ${
        error?.message ?? error}`)
      return undefined
    })

    let outcome
    let external = false
    try {
      const native = Promise.resolve().then(() => next())
      if (handle !== undefined) {
        const winner = await Promise.race([
          native.then(value => ({ source: 'native', value })),
          handle.decide.then(value => ({ source: 'external', value })),
        ])
        if (winner.source === 'external') {
          if (winner.value?.kind !== 'decision') {
            throw new Error('pending interactions returned a non-decision result')
          }
          outcome = winner.value.outcome
          external = true
        } else {
          outcome = winner.value
        }
      } else {
        outcome = await native
      }
    } catch (error) {
      handle?.complete({ completed: true, outcome: 'error' })
      void itemPromise.then(item => transitionQuietly(item, 'CANCELLED', 'approval-error'))
      throw error
    }

    // 原生审批的取消可能先于 next() 返回；以取消为准，避免误标 RESOLVED。
    if (request?.signal?.aborted) {
      outcome = 'cancelled'
      external = false
    }
    handle?.complete({ completed: true, outcome: external ? 'external' : 'native' })
    // 不让 Control 的 emit 延迟挂到审批返回路径；Attention 收口异步完成（与 v33 一致）。
    void itemPromise.then(item => transitionQuietly(
      item,
      outcome === 'allowed-once' ? 'RESOLVED' : 'CANCELLED',
      outcome,
    ))
    return outcome
  }, { prepend: true })
}
