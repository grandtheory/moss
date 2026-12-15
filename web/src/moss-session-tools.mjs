// 主会话的接续工具面：session_overview / session_continue / session_stop。
//
// 只注册工具，不做角色分类；角色可见性由 moss-role-tools 收口。
// 归属、归档、状态与是否在跑都由 Control 判定；真正唤醒项目会话仍走
// stock sessionController.prompt。
//
// 工具定义不 import @deepseek-ai/dsh-tools：profile 不安装该包。

import { randomUUID } from 'node:crypto'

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
      const failure = new MossSessionToolError(
        code, `Moss Control ${method} ${path} 失败: ${response.status}`)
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

function sessionOverviewTool(_ctx) {
  return {
    name: 'session_overview',
    description: '读取项目和项目会话的摘要：标题、状态、是否在跑、最后活跃、最新结果包的结论/待决问题/下一步。仅主会话可用，用来选择接续目标。',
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
      return request('GET', withQuery('/moss/web/overview', params), undefined, exec.signal)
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
      const controller = ctx.get('sessionController')
      if (controller === undefined || typeof controller.prompt !== 'function') {
        fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能接续项目会话')
      }
      const requestId = randomUUID()
      const text = `【来自主会话｜关联：${reason}】\n\n${message}`
      const registry = mainDispatchRegistry(ctx)
      if (registry === undefined || typeof registry.register !== 'function') {
        ctx.logger?.warn?.(
          'moss-session-tools: mossMainDispatch missing; continuation will not report back')
      } else {
        registry.register({
          sessionId,
          requestId,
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
          content: [{ type: 'text', text }],
        }, exec.signal)
      } catch (error) {
        registry?.cancel?.(sessionId, requestId)
        if (exec.signal?.aborted) {
          fail('E_CANCELLED', 'Moss 接续工具调用已取消')
        }
        fail('E_MESSAGE_FAILED',
          `消息投递失败: ${error instanceof Error ? error.message : String(error)}`)
      }
      void request('POST', '/moss/web/events', {
        sessionId,
        type: 'SESSION_CONTINUED',
        eventId: `evt_dispatch_${requestId}`,
        payload: {
          source: 'MAIN',
          actorSessionId: actor,
          targetTaskId: taskId,
          targetSessionId: sessionId,
          requestId,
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

function sessionStopTool(ctx) {
  return {
    name: 'session_stop',
    description: '停止一个项目会话的当前轮次，不结束它，也不会撤回已排队的接续消息；用于用户说“不是这个”时纠正误派。仅主会话可用。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        taskId: { type: 'string', description: '目标会话所属项目 id' },
        sessionId: { type: 'string', description: '要停止的项目会话 id' },
      },
      required: ['taskId', 'sessionId'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const taskId = requireText(args?.taskId, 'taskId')
      const sessionId = requireText(args?.sessionId, 'sessionId')
      const actor = actorOf(exec)
      // 先由 Control 判定归属与项目一致；再在 Host 进程里真正取消在途轮次。
      const params = new URLSearchParams({ actorSessionId: actor, taskId })
      const context = await request(
        'GET',
        withQuery(`/moss/web/session/${encodeURIComponent(sessionId)}/dispatch-context`, params),
        undefined, exec.signal)
      let stopped = false
      if (context.archived === true) {
        fail('E_TASK_ARCHIVED', '目标项目已归档，没有需要停止的轮次')
      }
      if (context.status !== 'ENDED') {
        const controller = ctx.get('sessionController')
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
          // 会话已脱离 Host 时没有可取消的在途轮次；如实记录 stopped=false。
          stopped = false
        }
      }
      return request(
        'POST',
        `/moss/web/session/${encodeURIComponent(sessionId)}/stop`,
        { actorSessionId: actor, taskId, stopped },
        exec.signal)
    },
  }
}

export function apply(ctx) {
  for (const build of [sessionOverviewTool, sessionContinueTool, sessionStopTool]) {
    ctx.effect(() => ctx.tools.register(build(ctx)))
  }
}
