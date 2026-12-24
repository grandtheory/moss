// Moss 待处理转达桥与主会话闭环工具（独立 Host 插件）。
//
// 不修改 DSH 核心：只通过 Cordis 插件面提供 mossPendingInteractions 服务、
// 注册 attention_answer / attention_decide，使用 stock approval.request 做主会话
// 原生确认，并通过 Control HTTP 读取待处理与写审计事件。
//
// 原生客户端答案与主会话转达先到先得；hooks / approvals 负责把原生挂起请求
// 与 Attention 生命周期接到本服务的 interactionId 上。

import { randomUUID } from 'node:crypto'

export const name = 'moss-pending-interactions'
export const inject = ['tools', 'approval']

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const DEFAULT_TIMEOUT_MS = 5000
const RESOLVE_COMPLETION_TIMEOUT_MS = 5000

class MossPendingError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossPendingError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossPendingError(code, message)
}

function codePointSlice(value, limit) {
  return Array.from(String(value ?? '')).slice(0, limit).join('')
}

function endpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token) {
    fail('E_CONFIG', 'Moss 待处理工具缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss 待处理工具 Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss 待处理工具只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('Moss 待处理工具超时')), millis)
  const forward = () => controller.abort(signal?.reason)
  if (signal?.aborted) {
    forward()
  } else {
    signal?.addEventListener('abort', forward, { once: true })
  }
  return {
    signal: controller.signal,
    close() {
      clearTimeout(timer)
      signal?.removeEventListener('abort', forward)
    },
  }
}

async function request(method, path, body, signal) {
  const { base, token } = endpoint()
  const timed = timeoutSignal(signal, DEFAULT_TIMEOUT_MS)
  try {
    const response = await fetch(base + path, {
      method,
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: timed.signal,
    })
    let parsed = null
    try {
      parsed = await response.json()
    } catch {
      parsed = null
    }
    if (!response.ok) {
      const code = parsed && typeof parsed.error === 'string' ? parsed.error : 'E_CONTROL'
      const failure = new MossPendingError(
        code, `Moss Control ${method} ${path} 失败: ${response.status}`)
      failure.statusCode = response.status
      throw failure
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      fail('E_BAD_RESPONSE', `Moss Control ${method} ${path} 返回非法 JSON`)
    }
    return parsed
  } catch (error) {
    if (error instanceof MossPendingError) throw error
    if (signal?.aborted) fail('E_CANCELLED', 'Moss 待处理工具调用已取消')
    fail('E_UNAVAILABLE', 'Moss Control 不可达或超时')
  } finally {
    timed.close()
  }
}

function requireText(value, field) {
  if (typeof value !== 'string' || value.trim() === '') {
    fail('E_BAD_ARGS', `缺少参数 ${field}`)
  }
  return value.trim()
}

function actorOf(exec) {
  const actor = exec.agent?.session?.id
  if (typeof actor !== 'string' || actor === '') {
    fail('E_NO_SESSION', '待处理工具必须由 Agent 会话调用')
  }
  return actor
}

function render(_args, value) {
  return [{ type: 'text', text: JSON.stringify(value) }]
}

function createBridge() {
  const entries = new Map()
  const seen = new Set()
  const seenOrder = []
  const SEEN_MAX = 2048

  function remember(interactionId) {
    if (seen.has(interactionId)) return
    seen.add(interactionId)
    seenOrder.push(interactionId)
    while (seenOrder.length > SEEN_MAX) {
      const oldest = seenOrder.shift()
      seen.delete(oldest)
    }
  }

  function createEntry({
    interactionId, sessionId, kind, callId, toolName, reason, questions, allowDecision,
  }) {
    if (typeof interactionId !== 'string' || interactionId === '') return undefined
    if (typeof sessionId !== 'string' || sessionId === '') return undefined
    if (entries.has(interactionId)) return undefined
    const decisionDeferred = Promise.withResolvers()
    const completionDeferred = Promise.withResolvers()
    const entry = {
      interactionId,
      sessionId,
      kind,
      callId: callId ?? null,
      toolName: toolName ?? null,
      reason: reason ?? null,
      questions: Array.isArray(questions) ? questions : [],
      allowDecision: allowDecision === true,
      claimed: kind === 'approval',
      decided: false,
      completed: false,
      decisionDeferred,
      completionDeferred,
    }
    entries.set(interactionId, entry)
    const handle = {
      interactionId,
      sessionId,
      decide: decisionDeferred.promise,
      complete(result) {
        complete(interactionId, result)
      },
    }
    return { entry, handle }
  }

  function complete(interactionId, result) {
    const entry = entries.get(interactionId)
    if (entry === undefined) return false
    if (entry.completed) return false
    entry.completed = true
    entries.delete(interactionId)
    remember(interactionId)
    entry.completionDeferred.resolve(result ?? { completed: true })
    return true
  }

  function close(interactionId, result) {
    return complete(interactionId, result)
  }

  function openQuestion({ interactionId, sessionId, callId, questions }) {
    const approvalIntent = Array.isArray(questions)
      && questions.some(question => question?.intent?.kind === 'approval')
    const created = createEntry({
      interactionId, sessionId, kind: 'question', callId, questions,
      allowDecision: approvalIntent,
    })
    if (created === undefined) return undefined
    created.entry.claimed = false
    const { handle } = created
    handle.questions = created.entry.questions
    handle.claim = () => {
      created.entry.claimed = true
      return handle
    }
    return handle
  }

  function claimQuestion(sessionId) {
    for (const entry of entries.values()) {
      if (entry.kind === 'question' && entry.sessionId === sessionId && !entry.claimed) {
        entry.claimed = true
        return {
          interactionId: entry.interactionId,
          sessionId: entry.sessionId,
          questions: entry.questions,
          decide: entry.decisionDeferred.promise,
          complete: result => complete(entry.interactionId, result),
        }
      }
    }
    return undefined
  }

  function openApproval({ interactionId, sessionId, toolName, callId, reason }) {
    const created = createEntry({
      interactionId, sessionId, kind: 'approval', callId, toolName, reason,
    })
    return created?.handle
  }

  async function resolve(interactionId, payload) {
    if (typeof interactionId !== 'string' || interactionId === '') {
      return { accepted: false, code: 'E_INTERACTION_NOT_FOUND' }
    }
    const entry = entries.get(interactionId)
    if (entry === undefined) {
      return {
        accepted: false,
        code: seen.has(interactionId) ? 'E_INTERACTION_CLOSED' : 'E_INTERACTION_NOT_FOUND',
      }
    }
    if (entry.decided) {
      return { accepted: false, code: 'E_INTERACTION_CLOSED' }
    }
    if (entry.kind === 'question') {
      if (payload?.kind === 'decision') {
        if (!entry.allowDecision) {
          return { accepted: false, code: 'E_BAD_ARGS' }
        }
        if (payload.outcome !== 'allowed-once' && payload.outcome !== 'rejected') {
          return { accepted: false, code: 'E_BAD_ARGS' }
        }
        entry.decided = true
        entry.decisionDeferred.resolve({ kind: 'decision', outcome: payload.outcome })
      } else {
        if (entry.allowDecision) {
          return { accepted: false, code: 'E_APPROVAL_REQUIRES_CONFIRMATION' }
        }
        if (!payload || payload.kind !== 'answer' || payload.answer === null
            || typeof payload.answer !== 'object' || !Array.isArray(payload.answer.answers)) {
          return { accepted: false, code: 'E_BAD_ARGS' }
        }
        entry.decided = true
        entry.decisionDeferred.resolve({ kind: 'answer', answer: payload.answer })
      }
    } else {
      if (!payload || payload.kind !== 'decision'
          || (payload.outcome !== 'allowed-once' && payload.outcome !== 'rejected')) {
        return { accepted: false, code: 'E_BAD_ARGS' }
      }
      entry.decided = true
      entry.decisionDeferred.resolve({ kind: 'decision', outcome: payload.outcome })
    }
    let timer
    const timeout = new Promise(resolveTimeout => {
      timer = setTimeout(() => resolveTimeout({ completed: false }), RESOLVE_COMPLETION_TIMEOUT_MS)
      timer.unref?.()
    })
    try {
      const result = await Promise.race([entry.completionDeferred.promise, timeout])
      if (result?.outcome !== undefined && result.outcome !== 'external') {
        // 原生交互先完成（或工具已结束）：外部决定没有被消费，不能报 routed。
        return { accepted: false, code: 'E_INTERACTION_CLOSED' }
      }
      return { accepted: true, completed: result?.completed !== false }
    } finally {
      clearTimeout(timer)
    }
  }

  function closeAll(reason) {
    for (const entry of [...entries.values()]) {
      entry.completed = true
      entries.delete(entry.interactionId)
      remember(entry.interactionId)
      entry.completionDeferred.resolve({ completed: false, reason })
    }
  }

  return {
    openQuestion,
    claimQuestion,
    openApproval,
    resolve,
    complete,
    close,
    closeAll,
  }
}

function normalizeAnswers(value) {
  if (!Array.isArray(value) || value.length === 0) {
    fail('E_BAD_ARGS', 'answers 必须是非空数组')
  }
  return value.map((item, index) => {
    if (item === null || typeof item !== 'object' || Array.isArray(item)) {
      fail('E_BAD_ARGS', `answers[${index}] 必须是对象`)
    }
    if (typeof item.id !== 'string' || item.id.trim() === '') {
      fail('E_BAD_ARGS', `answers[${index}].id 必须是非空字符串`)
    }
    const answer = { id: item.id }
    if (item.selected !== undefined) {
      if (!Array.isArray(item.selected)
          || item.selected.some(label => typeof label !== 'string')) {
        fail('E_BAD_ARGS', `answers[${index}].selected 必须是字符串数组`)
      }
      answer.selected = item.selected
    } else {
      answer.selected = []
    }
    if (item.custom !== undefined) {
      if (typeof item.custom !== 'string') {
        fail('E_BAD_ARGS', `answers[${index}].custom 必须是字符串`)
      }
      answer.custom = item.custom
    }
    return answer
  })
}

function attentionPayload(item) {
  const payload = item?.payload
  if (payload === null || payload === undefined) return {}
  if (typeof payload === 'object' && !Array.isArray(payload)) return payload
  if (typeof payload === 'string') {
    try {
      const parsed = JSON.parse(payload)
      return parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)
        ? parsed : {}
    } catch {
      return {}
    }
  }
  return {}
}

function hasApprovalIntent(payload) {
  const questions = Array.isArray(payload?.questions) ? payload.questions : []
  return questions.some(question => question?.intent?.kind === 'approval')
}

async function readAttention(attentionId, actor, signal) {
  const params = new URLSearchParams({ actorSessionId: actor })
  return request('GET',
    `/moss/web/attention/${encodeURIComponent(attentionId)}?${params.toString()}`,
    undefined, signal)
}

function attentionAnswerTool(ctx, bridge) {
  return {
    name: 'attention_answer',
    description: '把用户对目标会话提问的回答转达到正在挂起的 ask_user_question，并让对应待处理收口。仅主会话可用；必须先向用户拿到回答；审批意图的提问不能用本工具，改用 attention_decide。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        attentionId: { type: 'string', description: '待处理事项 id' },
        answers: {
          type: 'array',
          description: '按问题 id 给出的结构化回答',
          items: {
            type: 'object',
            properties: {
              id: { type: 'string' },
              selected: { type: 'array', items: { type: 'string' } },
              custom: { type: 'string' },
            },
            required: ['id'],
          },
        },
      },
      required: ['attentionId', 'answers'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const attentionId = requireText(args?.attentionId, 'attentionId')
      const answers = normalizeAnswers(args?.answers)
      const actor = actorOf(exec)
      const item = await readAttention(attentionId, actor, exec.signal)
      if (item.state !== 'OPEN') fail('E_ATTENTION_NOT_OPEN', '待处理事项已不是 OPEN 状态')
      if (item.kind === 'APPROVAL' || item.kind === 'TOOL_APPROVAL') {
        fail('E_APPROVAL_REQUIRES_CONFIRMATION', '审批类待处理必须用 attention_decide 并经用户明确确认')
      }
      if (item.kind !== 'ASK_QUESTION') {
        fail('E_ATTENTION_NOT_QUESTION', '该待处理事项不是提问，不能回答')
      }
      const payload = attentionPayload(item)
      if (hasApprovalIntent(payload)) {
        fail('E_APPROVAL_REQUIRES_CONFIRMATION', '审批类提问必须用 attention_decide 并经用户明确确认')
      }
      const interactionId = typeof payload.interactionId === 'string' ? payload.interactionId : ''
      if (interactionId === '') {
        fail('E_INTERACTION_CLOSED', '该提问当前没有可转达的挂起交互，请在目标会话处理')
      }
      const resolved = await bridge.resolve(interactionId, {
        kind: 'answer',
        answer: { answers },
      })
      if (!resolved.accepted) {
        fail(resolved.code ?? 'E_INTERACTION_CLOSED', '目标提问已结束或已被回答')
      }
      if (resolved.completed === false) {
        fail('E_ROUTE_FAILED', '目标会话未在时限内确认收到回答，请重试')
      }
      const targetSessionId = item.refs?.sessionId ?? payload.sessionId ?? null
      await request('POST', '/moss/web/events', {
        sessionId: actor,
        type: 'ATTENTION_ROUTED',
        eventId: `evt_attention_route_${attentionId}_${randomUUID()}`,
        payload: {
          source: 'MAIN',
          actorSessionId: actor,
          attentionId,
          interactionId,
          targetSessionId,
          route: 'answer',
          questionCount: answers.length,
        },
      }, exec.signal).catch(error => {
        // 回答已经送达，审计写入失败只记日志，避免调用方重试造成“已关闭”的误报。
        ctx.logger?.warn?.(
          `moss-pending-interactions: ATTENTION_ROUTED ${attentionId} failed: ${error?.message ?? error}`)
      })
      return { attentionId, routed: true, interactionId }
    },
  }
}

function attentionDecideTool(ctx, bridge) {
  return {
    name: 'attention_decide',
    description: '对目标会话的审批类待处理路由批准或拒绝。仅主会话可用；调用会弹出主会话原生确认，只有用户明确确认（allowed-once）后才生效。用户没有明确表态时不要调用；不得自行批准。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        attentionId: { type: 'string', description: '待处理事项 id' },
        decision: { type: 'string', enum: ['approve', 'reject'] },
      },
      required: ['attentionId', 'decision'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const attentionId = requireText(args?.attentionId, 'attentionId')
      const decision = args?.decision
      if (decision !== 'approve' && decision !== 'reject') {
        fail('E_BAD_ARGS', 'decision 必须是 approve 或 reject')
      }
      const actor = actorOf(exec)
      if (exec.agent === undefined) {
        fail('E_NO_SESSION', 'attention_decide 必须由 Agent 会话调用')
      }
      const item = await readAttention(attentionId, actor, exec.signal)
      if (item.state !== 'OPEN') fail('E_ATTENTION_NOT_OPEN', '待处理事项已不是 OPEN 状态')
      const payload = attentionPayload(item)
      const approvalLike = item.kind === 'APPROVAL'
        || item.kind === 'TOOL_APPROVAL'
        || (item.kind === 'ASK_QUESTION' && hasApprovalIntent(payload))
      if (!approvalLike) {
        fail('E_ATTENTION_NOT_APPROVAL', '该待处理事项不是审批类')
      }
      const interactionId = typeof payload.interactionId === 'string' ? payload.interactionId : ''
      if (interactionId === '') {
        fail('E_INTERACTION_CLOSED', '该审批当前没有可路由的挂起交互，请在目标会话处理')
      }
      const approval = ctx.approval ?? (typeof ctx.get === 'function' ? ctx.get('approval') : undefined)
      if (approval === undefined || typeof approval.request !== 'function') {
        fail('E_APPROVAL_UNAVAILABLE', 'Host 没有 DSH 原生审批服务，不能路由审批决定')
      }
      const label = decision === 'approve' ? '批准' : '拒绝'
      const title = typeof item.title === 'string' ? codePointSlice(item.title, 120) : ''
      const toolName = typeof payload.toolName === 'string' ? payload.toolName : ''
      const itemReason = typeof payload.reason === 'string' ? payload.reason : ''
      const targetSessionId = item.refs?.sessionId ?? payload.sessionId ?? null
      const reasonParts = [
        `确认${label}待处理：${title}`,
        ...(toolName === '' ? [] : [`工具：${toolName}`]),
        ...(itemReason === '' ? [] : [`原因：${codePointSlice(itemReason, 200)}`]),
        ...(targetSessionId === null ? [] : [`会话：${targetSessionId}`]),
      ]
      let outcome
      try {
        outcome = await approval.request({
          agent: exec.agent,
          toolName: 'attention_decide',
          ...(exec.callId === undefined ? {} : { callId: exec.callId }),
          reason: reasonParts.join('；'),
          signal: exec.signal,
        })
      } catch (error) {
        if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 待处理工具调用已取消')
        fail('E_APPROVAL_UNAVAILABLE',
          `原生确认不可用: ${error instanceof Error ? error.message : String(error)}`)
      }
      if (exec.signal?.aborted) {
        fail('E_CANCELLED', 'Moss 待处理工具调用已取消')
      }
      if (outcome !== 'allowed-once') {
        await request('POST', '/moss/web/events', {
          sessionId: actor,
          type: 'ATTENTION_ROUTE_DENIED',
          eventId: `evt_attention_deny_${attentionId}_${randomUUID()}`,
          payload: {
            source: 'MAIN',
            actorSessionId: actor,
            attentionId,
            interactionId,
            targetSessionId,
            route: 'approval',
            requestedDecision: decision,
            outcome: String(outcome ?? 'unknown'),
            reason: 'not-confirmed',
          },
        }, undefined).catch(error => {
          ctx.logger?.warn?.(
            `moss-pending-interactions: ATTENTION_ROUTE_DENIED ${attentionId} failed: ${error?.message ?? error}`)
        })
        fail('E_NOT_CONFIRMED', '没有收到用户明确确认，未路由决定')
      }
      const resolved = await bridge.resolve(interactionId, {
        kind: 'decision',
        outcome: decision === 'approve' ? 'allowed-once' : 'rejected',
      })
      if (!resolved.accepted) {
        fail(resolved.code ?? 'E_INTERACTION_CLOSED', '目标审批已结束或已被处理')
      }
      if (resolved.completed === false) {
        fail('E_ROUTE_FAILED', '目标会话未在时限内确认收到审批决定，请重试')
      }
      await request('POST', '/moss/web/events', {
        sessionId: actor,
        type: 'ATTENTION_ROUTED',
        eventId: `evt_attention_route_${attentionId}_${randomUUID()}`,
        payload: {
          source: 'MAIN',
          actorSessionId: actor,
          attentionId,
          interactionId,
          targetSessionId,
          route: 'approval',
          decision,
          confirmedBy: 'user-native-approval',
        },
      }, exec.signal).catch(error => {
        ctx.logger?.warn?.(
          `moss-pending-interactions: ATTENTION_ROUTED ${attentionId} failed: ${error?.message ?? error}`)
      })
      return { attentionId, decision, routed: true }
    },
  }
}

export function apply(ctx) {
  const bridge = createBridge()
  if (typeof ctx.provide === 'function') {
    ctx.provide('mossPendingInteractions', bridge)
  }
  for (const build of [
    () => attentionAnswerTool(ctx, bridge),
    () => attentionDecideTool(ctx, bridge),
  ]) {
    ctx.effect(() => ctx.tools.register(build()))
  }
  ctx.effect(() => () => bridge.closeAll('plugin-disposed'))
}
