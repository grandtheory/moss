// 主会话的接续工具面：session_overview / session_continue / session_stop。
//
// 只注册工具，不做角色分类；角色可见性由 moss-role-tools 收口。
// 归属、归档、状态与是否在跑都由 Control 判定；真正唤醒项目会话仍走
// stock sessionController.prompt。
//
// 工具定义不 import @deepseek-ai/dsh-tools：profile 不安装该包。

import { randomUUID } from 'node:crypto'
import {
  ackAssignment,
  beginAssignment,
  failAssignment,
} from './moss-assignment-client.mjs'
import {
  assignmentEnvelope,
  legacyAssignmentText,
  messageIdFor,
  promptContent,
} from './moss-envelope.mjs'

export const name = 'moss-session-tools'
export const inject = ['tools', 'sessionController']

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const DEFAULT_TIMEOUT_MS = 5000
const REASON_MAX = 200
const MESSAGE_MAX = 4000

class MossSessionToolError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossSessionToolError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossSessionToolError(code, message)
}

/** 长度按 Unicode code point 计，与服务端 8000 上限的口径一致。 */
function charCount(value) {
  return Array.from(String(value ?? '')).length
}

function codePointSlice(value, limit) {
  return Array.from(String(value ?? '')).slice(0, limit).join('')
}

function localDispatchFailure(context, nodeError) {
  const name = typeof context.nodeName === 'string' && context.nodeName !== ''
    ? context.nodeName : '本地节点'
  if (nodeError === 'E_NODE_TIMEOUT' || nodeError === 'E_NODE_DISPATCH_TIMEOUT') {
    return `节点「${name}」响应超时，任务可能已派发，请稍后在会话中确认。`
  }
  if (nodeError === 'E_NODE_HOST_NOT_READY') {
    return `节点「${name}」的本地 DSH 尚未就绪，任务未派发，请稍后重试。`
  }
  switch (nodeError === 'E_NODE_OFFLINE' || nodeError === 'E_NODE_UNAVAILABLE'
    ? 'offline' : context.nodeStatus) {
    case 'offline':
      return `节点「${name}」当前离线，任务未派发。请确认 moss node 正在运行后重试。`
    case 'incompatible':
      return `节点「${name}」版本不兼容，任务未派发。请先升级 moss node 后重试。`
    case 'revoked':
      return `节点「${name}」已撤销，任务未派发。`
    case 'unknown':
      return '暂时无法确认节点状态，请稍后重试。'
    default:
      return context.nodeError || `节点「${name}」当前不可用，任务未派发。`
  }
}

function endpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token) {
    fail('E_CONFIG', 'Moss 接续工具缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss 接续工具 Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss 接续工具只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('Moss 接续工具超时')), millis)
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
      const detail = parsed && typeof parsed.message === 'string' && parsed.message !== ''
        ? parsed.message
        : `Moss Control ${method} ${path} 失败: ${response.status}`
      const failure = new MossSessionToolError(code, detail)
      failure.statusCode = response.status
      throw failure
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      fail('E_BAD_RESPONSE', `Moss Control ${method} ${path} 返回非法 JSON`)
    }
    return parsed
  } catch (error) {
    if (error instanceof MossSessionToolError) {
      throw error
    }
    if (signal?.aborted) {
      fail('E_CANCELLED', 'Moss 接续工具调用已取消')
    }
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

function optionalText(value, field) {
  if (value === undefined || value === null || value === '') return undefined
  if (typeof value !== 'string') {
    fail('E_BAD_ARGS', `${field} 必须是字符串`)
  }
  return value
}

function actorOf(exec) {
  const actor = exec.agent?.session?.id
  if (typeof actor !== 'string' || actor === '') {
    fail('E_NO_SESSION', '接续工具必须由 Agent 会话调用')
  }
  return actor
}

function mainDispatchRegistry(ctx) {
  return typeof ctx.get === 'function' ? ctx.get('mossMainDispatch') : undefined
}

function withQuery(path, params) {
  const query = params.toString()
  return query === '' ? path : `${path}?${query}`
}

function render(_args, value) {
  return [{ type: 'text', text: JSON.stringify(value) }]
}

function isDisposedDuringPromptAdmission(error) {
  const message = error instanceof Error ? error.message : String(error ?? '')
  return /was disposed during prompt admission/i.test(message)
}

function isMissingSessionError(error) {
  // DSH prompt admission 在 Agent 被回收竞态时也抛 session/not-found；历史仍在，不能判终态。
  if (isDisposedDuringPromptAdmission(error)) return false
  const code = typeof error?.code === 'string' ? error.code : ''
  const message = error instanceof Error ? error.message : String(error ?? '')
  return code === 'session/not-found'
    || code === 'SESSION_QUERY_SESSION_NOT_FOUND'
    || code === 'E_SESSION_NOT_FOUND'
    || /session\/[^ ]*not[- ]?found|session .*not found|会话不存在/i.test(message)
}

function sessionOverviewTool(_ctx) {
  return {
    name: 'session_overview',
    description: '读取项目和项目会话的摘要：标题、状态、是否在跑、最后活跃、最新结果包的结论/待决问题/下一步；可用 state 与 taskId 筛选，并返回全量状态计数。仅主会话可用，用来选择接续目标。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        archived: {
          type: 'string',
          enum: ['hide', 'only', 'all'],
          description: '默认 hide；only 只看已归档，all 全部',
        },
        sessions: {
          type: 'integer',
          minimum: 1,
          maximum: 10,
          description: '每个项目返回的会话条数，1–10，默认 3',
        },
        state: {
          type: 'string',
          enum: ['RUNNING', 'NEEDS', 'WAITING_INPUT', 'COMPLETED_UNREAD', 'IDLE', 'DORMANT', 'ENDED'],
          description: '只返回处于该状态的会话',
        },
        taskId: { type: 'string', description: '只返回该项目' },
      },
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const params = new URLSearchParams()
      params.set('actorSessionId', actorOf(exec))
      const archived = optionalText(args?.archived, 'archived')
      if (archived !== undefined) {
        params.set('archived', archived)
      }
      if (args?.sessions !== undefined) {
        if (!Number.isInteger(args.sessions) || args.sessions < 1 || args.sessions > 10) {
          fail('E_BAD_ARGS', 'sessions 必须是 1–10 的整数')
        }
        params.set('sessions', String(args.sessions))
      }
      const states = ['RUNNING', 'NEEDS', 'WAITING_INPUT', 'COMPLETED_UNREAD', 'IDLE', 'DORMANT', 'ENDED']
      if (args?.state !== undefined) {
        if (typeof args.state !== 'string' || !states.includes(args.state)) {
          fail('E_BAD_ARGS', `state 必须是 ${states.join(' / ')} 之一`)
        }
        params.set('state', args.state)
      }
      const taskId = optionalText(args?.taskId, 'taskId')
      if (taskId !== undefined) {
        params.set('taskId', taskId)
      }
      return request('GET', withQuery('/moss/web/overview', params), undefined, exec.signal)
    },
  }
}


function sessionDetailTool(ctx) {
  return {
    name: 'session_detail',
    description: '读取单个会话的详情：状态/可续性、是否在跑、最近一轮、完整结果包、最近助手结论、最后活跃、待处理事项，以及下属子代理的只读列表（含活动状态）。仅主会话可用；全树只读，控制只作用于直接子级。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        sessionId: { type: 'string', description: '要查看的会话 id（项目会话或主会话自己）' },
      },
      required: ['sessionId'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const sessionId = requireText(args?.sessionId, 'sessionId')
      const actor = actorOf(exec)
      const params = new URLSearchParams({ actorSessionId: actor })
      const detail = await request(
        'GET',
        withQuery(`/moss/web/session/${encodeURIComponent(sessionId)}/detail`, params),
        undefined, exec.signal)
      let subagents = []
      let subagentsWarnings = []
      let subagentsUnavailable = false
      const service = typeof ctx.get === 'function' ? ctx.get('subagents') : undefined
      if (service === undefined || typeof service.listDescendants !== 'function') {
        subagentsUnavailable = true
      } else {
        try {
          const rows = await service.listDescendants(sessionId, exec.signal)
          const children = []
          const warnings = []
          for (const row of Array.isArray(rows) ? rows : []) {
            if (row?.kind === 'child') {
              const entry = {
                id: row.id,
                label: row.label ?? row.name ?? row.id,
                parentId: row.parentId,
                depth: row.depth,
                activity: row.activity,
                hasChildren: row.hasChildren === true,
                control: 'READ_ONLY',
              }
              if (typeof row.name === 'string' && row.name !== '') entry.name = row.name
              if (typeof row.path === 'string' && row.path !== '') entry.path = row.path
              children.push(entry)
            } else if (row?.kind === 'diagnostic') {
              warnings.push({
                id: row.id,
                reason: row.reason,
                ...(typeof row.parentId === 'string' ? { parentId: row.parentId } : {}),
                ...(typeof row.depth === 'number' ? { depth: row.depth } : {}),
              })
            }
          }
          subagents = children
          subagentsWarnings = warnings
        } catch (error) {
          if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 接续工具调用已取消')
          ctx.logger?.warn?.(
            `moss-session-tools: listDescendants ${sessionId} failed: ${error?.message ?? error}`)
          subagents = []
          subagentsWarnings = []
          subagentsUnavailable = true
        }
      }
      return {
        ...detail,
        subagents,
        ...(subagentsWarnings.length > 0 ? { subagentsWarnings } : {}),
        ...(subagentsUnavailable ? { subagentsUnavailable: true } : {}),
      }
    },
  }
}

function sessionContinueTool(ctx) {
  return {
    name: 'session_continue',
    description: '把一条延续性下一步发到已有项目会话并唤醒它。仅主会话可用。只有能说出具体关联且候选唯一时才调用；多候选或弱关联先问用户。reason 写关联，message 写这一轮要做什么。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        taskId: { type: 'string', description: '目标会话所属项目 id' },
        sessionId: { type: 'string', description: '要接续的项目会话 id' },
        reason: {
          type: 'string',
          description: '具体关联，例如“这条会话的待决问题是官方价格页待补”；最多 200 字',
        },
        basis: {
          type: 'string',
          enum: ['EXPLICIT', 'STRONG'],
          description: 'EXPLICIT=用户点名或明确继续；STRONG=唯一强关联',
        },
        message: {
          type: 'string',
          description: '这一轮的增量下一步，自包含，不覆盖原目标；最多 4000 字',
        },
        queued: {
          type: 'boolean',
          description: '目标在跑时是否允许排队；默认 false，返回 E_SESSION_BUSY 让用户选',
        },
      },
      required: ['taskId', 'sessionId', 'reason', 'basis', 'message'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const taskId = requireText(args?.taskId, 'taskId')
      const sessionId = requireText(args?.sessionId, 'sessionId')
      const reason = requireText(args?.reason, 'reason')
      const message = requireText(args?.message, 'message')
      const basis = args?.basis
      if (basis !== 'EXPLICIT' && basis !== 'STRONG') {
        fail('E_BAD_ARGS', 'basis 必须是 EXPLICIT 或 STRONG')
      }
      if (charCount(reason) > REASON_MAX) {
        fail('E_BAD_ARGS', `reason 最多 ${REASON_MAX} 字`)
      }
      if (charCount(message) > MESSAGE_MAX) {
        fail('E_BAD_ARGS', `message 最多 ${MESSAGE_MAX} 字`)
      }
      if (args?.queued !== undefined && typeof args.queued !== 'boolean') {
        fail('E_BAD_ARGS', 'queued 必须是布尔值')
      }
      const actor = actorOf(exec)
      const params = new URLSearchParams({ actorSessionId: actor, taskId })
      const context = await request(
        'GET',
        withQuery(`/moss/web/session/${encodeURIComponent(sessionId)}/dispatch-context`, params),
        undefined, exec.signal)
      if (context.archived === true) {
        fail('E_TASK_ARCHIVED', '目标项目已归档，先恢复再发')
      }
      if (context.status === 'ENDED') {
        fail('E_SESSION_ENDED', '目标会话已结束，不能接续')
      }
      if (context.running === true && args?.queued !== true) {
        fail('E_SESSION_BUSY', '目标会话正在运行；先问用户排队还是等它跑完')
      }
      const requestId = randomUUID()
      const messageId = messageIdFor('msg')
      const text = legacyAssignmentText(reason, message)
      const assignmentTitle = codePointSlice(
        typeof context.label === 'string' && context.label !== ''
          ? context.label : `接续 ${sessionId}`, 200)
      if (context.nodeId !== undefined && context.nodeId !== null
          && context.nodeId !== 'server') {
        if (context.canDispatch === false) {
          fail('E_NODE_UNAVAILABLE', localDispatchFailure(context))
        }
        const result = await request('POST', '/moss/web/assignments/local-dispatch', {
          actorSessionId: actor,
          targetSessionId: sessionId,
          requestId,
          messageId,
          mode: 'continue',
          title: assignmentTitle,
          brief: message,
          basis,
          reason,
          queued: args?.queued === true,
          messagePreview: codePointSlice(message, 200),
          envelope: {
            schema: 'moss.agent.v1',
            kind: 'ASSIGNMENT',
            parts: [{ type: 'text', text }],
          },
        }, exec.signal)
        return {
          requestId,
          duplicated: result?.assignment?.requestId === requestId ? false : undefined,
          target: {
            taskId: context.taskId,
            taskTitle: context.taskTitle,
            sessionId: context.sessionId,
            label: context.label,
            nodeId: context.nodeId,
          },
          accepted: result?.accepted === true,
          ...(result?.accepted === true ? {} : { nodeError: localDispatchFailure(context, result?.nodeError) }),
          queued: args?.queued === true,
        }
      }
      const controller = ctx.get('sessionController')
      if (controller === undefined || typeof controller.prompt !== 'function') {
        fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能接续项目会话')
      }
      const { assignmentId, created } = await beginAssignment({
        request: (method, path, body, signal) => request(method, path, body, signal),
        actorSessionId: actor,
        targetSessionId: sessionId,
        requestId,
        mode: 'continue',
        title: assignmentTitle,
        messageId,
        basis,
        reason,
        queued: args?.queued === true,
        messagePreview: codePointSlice(message, 200),
        signal: exec.signal,
      })
      if (!created) {
        return {
          requestId,
          duplicate: true,
          target: {
            taskId: context.taskId,
            taskTitle: context.taskTitle,
            sessionId: context.sessionId,
            label: context.label,
          },
          queued: args?.queued === true,
        }
      }
      const envelope = assignmentEnvelope({
        assignmentId,
        requestId,
        messageId,
        brief: text,
        fromSessionId: actor,
        toSessionId: sessionId,
      })
      const registry = mainDispatchRegistry(ctx)
      if (registry === undefined || typeof registry.register !== 'function') {
        ctx.logger?.warn?.(
          'moss-session-tools: mossMainDispatch missing; continuation will not report back')
      } else {
        registry.register({
          sessionId,
          requestId,
          assignmentId,
          messageId,
          mainSessionId: actor,
          tool: 'session_continue',
          taskId: context.taskId,
          taskTitle: context.taskTitle,
          label: context.label,
          reason,
          basis,
        })
      }
      try {
        await controller.prompt({
          sessionId,
          requestId,
          mode: 'queue',
          content: promptContent(text, envelope),
        }, exec.signal)
      } catch (error) {
        await failAssignment({
          request: (method, path, body, signal) => request(method, path, body, signal),
          assignmentId,
          failureCode: 'delivery-failed',
        })
        registry?.cancel?.(sessionId, requestId)
        if (exec.signal?.aborted) {
          fail('E_CANCELLED', 'Moss 接续工具调用已取消')
        }
        if (isMissingSessionError(error)) {
          await request(
            'POST',
            `/moss/web/session/${encodeURIComponent(sessionId)}/unresumable`,
            { actorSessionId: actor, taskId: context.taskId, reason: 'history-unavailable' },
            undefined).catch(markError => {
              ctx.logger?.warn?.(
                `moss-session-tools: mark unresumable ${sessionId} failed: ${markError?.message ?? markError}`)
            })
          fail('E_SESSION_ENDED', '目标会话历史已不可恢复，不能接续；建议在这个项目新开一条会话')
        }
        fail('E_MESSAGE_FAILED',
          `消息投递失败: ${error instanceof Error ? error.message : String(error)}`)
      }
      await ackAssignment({
        request: (method, path, body, signal) => request(method, path, body, signal),
        assignmentId,
        signal: exec.signal,
      }).catch(error => {
        ctx.logger?.warn?.(
          `moss-session-tools: ack assignment ${assignmentId} failed: ${error?.message ?? error}`)
      })
      void request('POST', '/moss/web/events', {
        sessionId,
        type: 'SESSION_CONTINUED',
        eventId: `evt_dispatch_${requestId}`,
        assignmentId,
        messageId,
        source: 'MAIN_ASSIGNMENT',
        payload: {
          source: 'MAIN',
          actorSessionId: actor,
          targetTaskId: taskId,
          targetSessionId: sessionId,
          requestId,
          assignmentId,
          basis,
          queued: args?.queued === true,
          reason,
          messagePreview: codePointSlice(message, 200),
        },
      }).catch(error => {
        ctx.logger.warn(
          `moss-session-tools: SESSION_CONTINUED ${sessionId} failed: ${error?.message ?? error}`)
      })
      return {
        requestId,
        target: {
          taskId: context.taskId,
          taskTitle: context.taskTitle,
          sessionId: context.sessionId,
          label: context.label,
        },
        queued: args?.queued === true,
      }
    },
  }
}

function queueFromState(state) {
  if (!state || !Array.isArray(state.queue)) return null
  return state.queue
    .filter(item => item && (item.placement === 'queued' || item.placement === 'steering'))
    .map(item => ({
      id: item.id,
      ...(typeof item.rpcId === 'string' && item.rpcId !== '' ? { rpcId: item.rpcId } : {}),
    }))
}

function queueFromInbox(inbox) {
  if (!inbox || typeof inbox !== 'object') return []
  const result = []
  const seen = new Set()
  for (const target of ['next-turn', 'next-step']) {
    for (const message of Array.isArray(inbox[target]) ? inbox[target] : []) {
      if (!message || typeof message.id !== 'string' || seen.has(message.id)) continue
      const kind = message.source?.kind
      if (kind !== 'user') continue
      seen.add(message.id)
      result.push({
        id: message.id,
        ...(typeof message.source?.rpcId === 'string' && message.source.rpcId !== ''
          ? { rpcId: message.source.rpcId } : {}),
      })
    }
  }
  return result
}

async function pendingQueueItems(ctx, controller, sessionId, signal, observedState) {
  let state = observedState
  if (state === undefined && typeof controller.state === 'function') {
    try {
      state = await controller.state({ sessionId }, signal)
    } catch {
      state = undefined
    }
  }
  const fromState = queueFromState(state)
  if (fromState !== null) return fromState
  const sessionQuery = typeof ctx.get === 'function' ? ctx.get('sessionQuery') : undefined
  if (sessionQuery === undefined || typeof sessionQuery.observeSession !== 'function') {
    fail('E_QUEUE_UNAVAILABLE', '无法读取目标会话的排队消息，未清空队列')
  }
  let observation
  try {
    observation = await sessionQuery.observeSession(sessionId, { projectionMode: 'all', signal })
    return queueFromInbox(observation?.projections?.values?.inbox)
  } catch (error) {
    if (signal?.aborted) fail('E_CANCELLED', 'Moss 接续工具调用已取消')
    fail('E_QUEUE_UNAVAILABLE',
      `无法读取目标会话的排队消息: ${error instanceof Error ? error.message : String(error)}`)
  } finally {
    try {
      if (typeof observation?.[Symbol.dispose] === 'function') observation[Symbol.dispose]()
      else if (typeof observation?.dispose === 'function') observation.dispose()
    } catch {
      // 释放失败不影响清理结果
    }
  }
}

function sessionStopTool(ctx) {
  return {
    name: 'session_stop',
    description: '停止一个项目会话的当前轮次，不结束它；clearQueue=true 时先清空已排队的接续消息（queued/steering），再停当前轮；不传 clearQueue 行为与旧版一致。仅主会话可用。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        taskId: { type: 'string', description: '目标会话所属项目 id' },
        sessionId: { type: 'string', description: '要停止的项目会话 id' },
        clearQueue: { type: 'boolean', description: '是否同时清空已排队的接续消息，默认 false' },
      },
      required: ['taskId', 'sessionId'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const taskId = requireText(args?.taskId, 'taskId')
      const sessionId = requireText(args?.sessionId, 'sessionId')
      if (args?.clearQueue !== undefined && typeof args.clearQueue !== 'boolean') {
        fail('E_BAD_ARGS', 'clearQueue 必须是布尔值')
      }
      const clearQueue = args?.clearQueue === true
      const actor = actorOf(exec)
      // 先由 Control 判定归属与项目一致；再在 Host 进程里真正取消在途轮次。
      const params = new URLSearchParams({ actorSessionId: actor, taskId })
      const context = await request(
        'GET',
        withQuery(`/moss/web/session/${encodeURIComponent(sessionId)}/dispatch-context`, params),
        undefined, exec.signal)
      if (context.archived === true) {
        fail('E_TASK_ARCHIVED', '目标项目已归档，没有需要停止的轮次')
      }
      if (context.nodeId !== undefined && context.nodeId !== null
          && context.nodeId !== 'server') {
        fail('E_CROSS_NODE_UNSUPPORTED',
          '本地会话请在本地会话界面停止当前轮；v38 不支持跨节点停止或清空队列')
      }
      let stopped = false
      let clearedQueue = 0
      const clearedRequestIds = []
      if (context.status !== 'ENDED') {
        const controller = ctx.get('sessionController')
        if (clearQueue) {
          if (controller === undefined || typeof controller.cancel !== 'function') {
            fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能停止项目会话')
          }
          let observedState
          if (typeof controller.state === 'function') {
            try {
              observedState = await controller.state({ sessionId }, exec.signal)
            } catch {
              observedState = undefined
            }
          }
          // DSH 的清冷队列会先恢复 Agent；恢复后的空闲 Agent 对 cancel 也会返回
          // accepted=true。是否真的停了当前轮，要看清队列前是否在跑。
          const wasRunning = observedState === undefined
            ? context.running === true
            : observedState.running === true
          const items = await pendingQueueItems(
            ctx, controller, sessionId, exec.signal, observedState)
          if (items.length > 0 && typeof controller.updateQueue !== 'function') {
            fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能清空排队消息')
          }
          const registry = mainDispatchRegistry(ctx)
          for (const item of items) {
            try {
              await controller.updateQueue({
                sessionId,
                itemId: item.id,
                action: { kind: 'remove' },
              })
              clearedQueue += 1
              if (item.rpcId !== undefined) {
                clearedRequestIds.push(item.rpcId)
                registry?.cancel?.(sessionId, item.rpcId)
              }
            } catch (error) {
              if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 接续工具调用已取消')
              const code = typeof error?.code === 'string' ? error.code : ''
              const message = error instanceof Error ? error.message : String(error)
              if (code === 'session/queue-item-not-found'
                  || message.includes('queue-item-not-found')
                  || message.includes('no longer pending')) {
                continue
              }
              ctx.logger?.warn?.(
                `moss-session-tools: clear queue ${sessionId}/${item.id} failed: ${message}`)
            }
          }
          if (!wasRunning) {
            stopped = false
          } else {
            try {
              const value = await controller.cancel({ sessionId })
              stopped = value?.accepted === true
            } catch (error) {
              if (exec.signal?.aborted) {
                fail('E_CANCELLED', 'Moss 接续工具调用已取消')
              }
              stopped = false
            }
          }
        } else {
          if (controller === undefined || typeof controller.cancel !== 'function') {
            fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能停止项目会话')
          }
          try {
            const value = await controller.cancel({ sessionId })
            stopped = value?.accepted === true
          } catch (error) {
            if (exec.signal?.aborted) {
              fail('E_CANCELLED', 'Moss 接续工具调用已取消')
            }
            // 会话已脱离 Host（例如休眠）时没有可取消的在途轮次；如实记录 stopped=false。
            stopped = false
          }
        }
      }
      const body = clearQueue
        ? {
          actorSessionId: actor,
          taskId,
          stopped,
          clearQueue: true,
          clearedQueue,
          ...(clearedRequestIds.length === 0 ? {} : { clearedRequestIds }),
        }
        : { actorSessionId: actor, taskId, stopped }
      return request(
        'POST',
        `/moss/web/session/${encodeURIComponent(sessionId)}/stop`,
        body,
        exec.signal)
    },
  }
}

export function apply(ctx) {
  for (const build of [sessionOverviewTool, sessionDetailTool, sessionContinueTool, sessionStopTool]) {
    ctx.effect(() => ctx.tools.register(build(ctx)))
  }
}
