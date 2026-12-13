/**
 * Moss runtime plugin: the Host half of one Principal's Agent Runtime.
 *
 * P1 only binds the Host to its Control: report ready/stopped and observe
 * session/agent lifecycle. Turn authorization, Session ledger adoption and
 * tool guard calls land in P2/P3. Nothing here replaces a DSH controller.
 */

import { join } from 'node:path'

const controlUrl = () => process.env.MOSS_WEB_CONTROL_URL
const controlToken = () => process.env.MOSS_WEB_CONTROL_TOKEN
const runtimeId = () => process.env.MOSS_RUNTIME_ID ?? `runtime-${process.pid}`

const configured = () => Boolean(controlUrl() && controlToken())

async function post(path, body) {
  if (!configured()) {
    throw new Error('moss web control is not configured')
  }
  const response = await fetch(`${controlUrl()}${path}`, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${controlToken()}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(3000),
  })
  if (!response.ok) {
    const failure = new Error(`${path}: ${response.status}`)
    failure.statusCode = response.status
    throw failure
  }
  return response.json().catch(() => ({}))
}

/**
 * Only `origin === 'subagent'` is a subagent Session. `parentSession` alone is
 * not enough: side conversations and historical ordinary forks also carry it,
 * but they are promptable root sessions and must be authorized themselves.
 */
function isSubagentSession(session) {
  return session?.header?.origin === 'subagent'
}

/** The Host profile loads this module by file path; the name is only for logs. */
export const name = 'moss-runtime-plugin'

// ---------------------------------------------------------------------------
// Remote `mossWorkbench`
//
// 插件目录不安装 DSH 包，因此这里不 import Typert 类，而是按协议公开形状
// 手工注册 descriptor：strict codec 的 create() 只在参数边界被调用，返回
// 原值即可；业务参数与结果都是 JSON。
// ---------------------------------------------------------------------------

const REMOTE_PACKAGE = '@moss/workbench-client'

function codec(typeSymbol) {
  return {
    mode: 'strict',
    typeSymbol,
    create: () => ({ parse: value => value }),
  }
}

function method(methodName, parameterType) {
  return {
    id: `${REMOTE_PACKAGE}#mossWorkbench/${methodName}`,
    service: 'mossWorkbench',
    namespace: 'mossWorkbench',
    method: methodName,
    invocation: { kind: 'direct' },
    parameters: parameterType === undefined
      ? []
      : [{
        name: 'request',
        wire: 'request',
        source: 'json',
        codec: codec(`${REMOTE_PACKAGE}#${parameterType}`),
      }],
    result: codec(`${REMOTE_PACKAGE}#${methodName}Result`),
  }
}

export const workbenchDescriptors = Object.freeze([
  method('getWorkbench'),
  method('getTask', 'GetTaskRequest'),
  method('createTask', 'CreateTaskRequest'),
  method('updateTask', 'UpdateTaskRequest'),
  method('linkTaskSession', 'LinkTaskSessionRequest'),
  method('discardTaskSession', 'DiscardTaskSessionRequest'),
  method('getSessionProject', 'GetSessionProjectRequest'),
  method('linkSessionBranch', 'LinkSessionBranchRequest'),
  method('resolveAttention', 'ResolveAttentionRequest'),
  method('getResultPack', 'GetResultPackRequest'),
  method('getPreferences'),
  method('savePreferences', 'SavePreferencesRequest'),
  method('getPromptDefaults'),
])

async function controlRequest(methodName, path, body) {
  if (!configured()) {
    throw new Error('moss web control is not configured')
  }
  const response = await fetch(`${controlUrl()}${path}`, {
    method: methodName,
    headers: {
      Authorization: `Bearer ${controlToken()}`,
      'Content-Type': 'application/json',
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(5000),
  })
  let parsed = null
  try {
    parsed = await response.json()
  } catch {
    parsed = null
  }
  if (!response.ok) {
    const code = parsed && typeof parsed.error === 'string' ? parsed.error : 'E_CONTROL'
    const failure = new Error(code)
    failure.statusCode = response.status
    throw failure
  }
  return parsed
}

function promptData(ctx) {
  return typeof ctx.get === 'function' ? ctx.get('mossPromptData') : undefined
}

function createWorkbenchService(ctx) {
  const service = {
    async getWorkbench() {
      // 每类数据单独标记失败：调用方据此显示对应区域的重试，而不是互相连坐。
      const errors = {}
      const [list, attention, main] = await Promise.all([
        controlRequest('GET', '/moss/web/tasks').catch(() => {
          errors.tasks = true
          return { tasks: [] }
        }),
        controlRequest('GET', '/moss/web/attention').catch(() => {
          errors.attention = true
          return { attention: [] }
        }),
        controlRequest('GET', '/moss/web/session/main').catch(() => {
          errors.main = true
          return {}
        }),
      ])
      const tasks = await Promise.all((list.tasks ?? []).map(async task => {
        try {
          const detail = await controlRequest(
            'GET', `/moss/web/tasks/${encodeURIComponent(String(task.taskId))}`)
          // 列表是摘要投影（不含 instructions）；详情覆盖摘要字段。
          return { ...task, ...detail, sessions: detail.sessions ?? [], results: detail.results ?? [] }
        } catch {
          // 详情失败不能伪装成“没有会话”：标记出来，由项目详情显示错误与重试。
          return { ...task, sessions: [], results: [], detailError: true }
        }
      }))
      return {
        mainSessionId: main.sessionId ?? null,
        tasks,
        attention: attention.attention ?? [],
        errors,
      }
    },
    async getTask(request) {
      const task = await controlRequest(
        'GET', `/moss/web/tasks/${encodeURIComponent(String(request.taskId))}`)
      const workspace = process.env.MOSS_WORKSPACE_PATH
      if (workspace !== undefined && workspace !== ''
          && typeof task?.relativePath === 'string' && task.relativePath !== '') {
        task.cwd = join(workspace, task.relativePath)
        // 任务目录同时登记成 DSH 工作区；新建会话按 workspaceId 创建，
        // 客户端才能像普通会话一样打开它（cwd-only 会话会落到工作区选择页）。
        if (ctx.workspaceRegistry !== undefined) {
          try {
            const entity = await ctx.workspaceRegistry.create(task.cwd, task.title)
            if (entity?.id !== undefined) task.workspaceId = entity.id
          } catch (error) {
            ctx.logger.debug(
              `moss-runtime-plugin: task workspace ${task.taskId} unavailable: ${
                error instanceof Error ? error.message : error}`)
          }
        }
      }
      const data = promptData(ctx)
      if (task !== null && typeof task === 'object') data?.setTask?.(task)
      return task
    },
    async createTask(request) {
      const task = await controlRequest('POST', '/moss/web/tasks', {
        title: request.title,
        description: request.description,
        instructions: request.instructions,
      })
      promptData(ctx)?.setTask?.(task)
      return task
    },
    async updateTask(request) {
      const body = {}
      for (const key of ['title', 'description', 'instructions', 'archived']) {
        if (request[key] !== undefined) body[key] = request[key]
      }
      const task = await controlRequest(
        'PATCH', `/moss/web/tasks/${encodeURIComponent(String(request.taskId))}`, body)
      promptData(ctx)?.setTask?.(task)
      return task
    },
    async linkTaskSession(request) {
      return controlRequest('POST', '/moss/web/task/session', {
        taskId: request.taskId,
        sessionId: request.sessionId,
        cwd: request.cwd,
      })
    },
    async discardTaskSession(request) {
      return controlRequest('POST', '/moss/web/task/session/discard', {
        sessionId: request.sessionId,
      })
    },
    async getSessionProject(request) {
      return controlRequest(
        'GET',
        `/moss/web/session/${encodeURIComponent(String(request.sessionId))}/project`)
    },
    async linkSessionBranch(request) {
      return controlRequest('POST', '/moss/web/session/branch', {
        sourceSessionId: request.sourceSessionId,
        childSessionId: request.childSessionId,
      })
    },
    async resolveAttention(request) {
      return controlRequest(
        'POST',
        `/moss/web/attention/${encodeURIComponent(String(request.attentionId))}/transition`,
        {
          to: request.to ?? request.state ?? 'RESOLVED',
          by: request.by ?? request.resolvedBy,
          reason: request.reason,
        })
    },
    async getResultPack(request) {
      try {
        return await controlRequest(
          'GET', `/moss/web/results/${encodeURIComponent(String(request.sessionId))}`)
      } catch (error) {
        if (error.statusCode === 404) return null
        throw error
      }
    },
    async getPreferences() {
      return controlRequest('GET', '/moss/web/preferences')
    },
    async savePreferences(request) {
      const saved = await controlRequest('PUT', '/moss/web/preferences', request)
      promptData(ctx)?.setPreferences?.(saved)
      return saved
    },
    async getPromptDefaults() {
      return promptData(ctx)?.defaults?.() ?? null
    },
  }
  service.typertRemote = {
    service,
    serviceKey: 'mossWorkbench',
    namespace: 'mossWorkbench',
  }
  return service
}

/** 取一条 assistant/message 里的纯文本；没有文本块时返回 undefined。 */
function assistantText(message) {
  const content = message?.content
  if (!Array.isArray(content)) return undefined
  const text = content
    .filter(block => block?.type === 'text' && typeof block.text === 'string')
    .map(block => block.text)
    .join('\n')
    .trim()
  return text === '' ? undefined : text
}

/**
 * Control 的 SessionEvent 只接受 [A-Za-z0-9_.@-]；DSH 的 event.id（若有）或
 * `session:seq` 都含 `:`，必须规范化后再上报，否则整轮事件被 400 拒绝。
 */
function eventIdFor(session, event) {
  const suffix = event.seq ?? `${event.type}_${Date.now()}`
  const raw = String(event.id ?? `${session.id}_${suffix}`)
  const safe = raw.replace(/[^A-Za-z0-9_.@-]/g, '_')
  return safe === '' ? `evt_${Date.now()}` : safe
}

/**
 * 用户停止后接续已经发出的插话。
 *
 * DSH 的 cancel(keepInbox) 会保留 inbox，但停在 next-step 的插话没有 driver 再去
 * claim；这里在 turn 以 aborted/user 收尾时，把用户来源的插话移回 next-turn 并
 * followup。abort 之后再 followup 会 latch 一次唤醒，driver 收敛后开新轮次。
 * 非用户来源的 context 留在原队列，不触发唤醒。
 *
 * 注意：session/event 是在 Session.append 的发布窗口内同步派发的，窗口内再
 * append 会被 DSH 的 `session append cannot reenter` 拒绝。因此这里只做只读
 * 读取，把 remove/followup 放到 queueMicrotask 里，等发布窗口关闭后再改 inbox。
 */
function scheduleUserSteeringResume(ctx, session, event) {
  try {
    if (event?.type !== 'turn/end') return
    const reason = event.data?.reason
    if (reason?.kind !== 'aborted' || reason.reason?.kind !== 'user') return
    const sessionId = session?.id
    const agent = ctx.agents?.get?.(sessionId)
    if (agent === undefined) return
    const ids = []
    const seen = new Set()
    for (const message of agent.inbox?.nextStep ?? []) {
      if (message?.source?.kind !== 'user' || seen.has(message.id)) continue
      seen.add(message.id)
      ids.push(message.id)
    }
    if (ids.length === 0) return
    queueMicrotask(() => resumeUserSteering(ctx, sessionId, ids))
  } catch (error) {
    ctx.logger?.warn?.(
      `moss-runtime-plugin: schedule steering resume ${session?.id ?? 'unknown'} failed: ${error instanceof Error ? error.message : error}`)
  }
}

/**
 * 在 append 发布窗口关闭后，把已记录的用户插话接成后续轮次。
 *
 * 先把本批消息全部从 next-step 移除，再逐条 followup：即使某个 followup 在
 * idle 状态下同步启动新轮并 claim 了 next-step，也不会把后面的插话提前吃掉，
 * 顺序恒为用户发送顺序。
 */
function resumeUserSteering(ctx, sessionId, ids) {
  let agent
  try {
    agent = ctx.agents?.get?.(sessionId)
  } catch (error) {
    ctx.logger?.warn?.(
      `moss-runtime-plugin: resume steering ${sessionId ?? 'unknown'} lookup failed: ${error instanceof Error ? error.message : error}`)
    return
  }
  if (agent === undefined || typeof agent.followup !== 'function') return

  const messages = []
  for (const id of ids) {
    try {
      const message = agent.inbox?.nextStep?.find(candidate => candidate.id === id)
      if (message === undefined) continue
      if (agent.inbox.remove(id) !== true) continue
      messages.push(message)
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-runtime-plugin: resume steering ${id} failed: ${error instanceof Error ? error.message : error}`)
    }
  }

  for (const message of messages) {
    try {
      agent.followup(message)
    } catch (error) {
      const queued = agent.inbox?.nextTurn?.some(candidate => candidate.id === message.id) === true
      const pending = agent.inbox?.nextStep?.some(candidate => candidate.id === message.id) === true
      if (queued) {
        // 已经进了 next-turn，但没有拿到唤醒；保留消息，等下一次自然唤醒。
        ctx.logger?.warn?.(
          `moss-runtime-plugin: steering ${message.id} queued without wake: ${error instanceof Error ? error.message : error}`)
        continue
      }
      if (!pending) {
        try {
          agent.inbox.append('next-step', message)
        } catch (restoreError) {
          ctx.logger?.warn?.(
            `moss-runtime-plugin: restore steering ${message.id} failed: ${restoreError instanceof Error ? restoreError.message : restoreError}`)
        }
      }
      ctx.logger?.warn?.(
        `moss-runtime-plugin: resume steering ${message.id} failed: ${error instanceof Error ? error.message : error}`)
    }
  }
}

/** P1 binds the Principal workspace; v14 adds the Remote registry. */
export const inject = ['workspaceRegistry', 'typert', 'agents']

export function apply(ctx) {
  if (!configured()) {
    // DSH 会吞掉非 required 插件的 apply 异常并继续提供 UI；因此不能只 throw。
    // 未配置时注册 fail-closed 监听，保证任何模型 step 都不会执行。
    ctx.logger.error(
      'moss-runtime-plugin: MOSS_WEB_CONTROL_URL/TOKEN missing; all turns will be rejected')
    ctx.on('agent/pre-step', async (payload, next) => {
      const decision = await next()
      return decision.kind === 'enter' ? { kind: 'reject' } : decision
    })
    return
  }

  const runtime = {
    runtimeId: runtimeId(),
    pid: process.pid,
    profile: process.env.MOSS_WEB_PROFILE ?? null,
  }

  void post('/moss/web/runtime/ready', runtime)
    .then(() => ctx.logger.info(`moss-runtime-plugin: ready ${runtime.runtimeId}`))
    .catch(error => ctx.logger.warn(
      `moss-runtime-plugin: ready failed: ${error instanceof Error ? error.message : error}`))

  if (typeof ctx.provide === 'function') {
    ctx.typert.register({
      package: REMOTE_PACKAGE,
      face: 'host',
      schemas: [],
      model: { services: [], events: [], objects: [] },
      invocations: workbenchDescriptors,
    })
    ctx.provide('mossWorkbench', createWorkbenchService(ctx))
    ctx.logger.info('moss-runtime-plugin: remote mossWorkbench registered')
  }

  // 根目录是 MainSession 的 Workspace；标题用“Moss”，避免在工作区选择器里
  // 显示成一个无意义的 “workspace”。任务目录在用户新建会话时按需登记。
  const workspacePath = process.env.MOSS_WORKSPACE_PATH
  if (workspacePath !== undefined && workspacePath !== '') {
    void ctx.workspaceRegistry.create(workspacePath, 'Moss')
      .then(async workspace => {
        const workspaceController = typeof ctx.get === 'function'
          ? ctx.get('workspaceController')
          : undefined
        if (workspace !== undefined && workspace.title !== 'Moss'
            && typeof workspaceController?.rename === 'function') {
          try {
            await workspaceController.rename({
              workspaceId: workspace.id,
              title: 'Moss',
            })
          } catch (error) {
            ctx.logger.debug(
              `moss-runtime-plugin: cannot rename root workspace: ${
                error instanceof Error ? error.message : error}`)
          }
        }
        ctx.logger.info(`moss-runtime-plugin: workspace ${workspace?.id ?? workspacePath}`)
      })
      .catch(error => ctx.logger.debug(
        `moss-runtime-plugin: workspace already registered: ${
          error instanceof Error ? error.message : error}`))
  }

  // session/created 与第一个 pre-step 可能同时发生；pre-step 等这次采纳完成，
  // 避免授权先到、ledger 还没有该会话。只采纳 root：子 agent 的会话不出现在
  // Moss ledger 里，它们的工具调用由 tool guard 归到 root。
  const adoptions = new Map()
  const adoptedRoots = new Set()
  const disposedRoots = new Set()
  ctx.on('session/created', (session) => {
    if (isSubagentSession(session)) return
    const adoption = post('/moss/web/session/adopted', {
      sessionId: session.id,
      parentSessionId: session.header.parentSession ?? null,
      origin: session.header.origin ?? null,
    })
      .then(() => { adoptedRoots.add(session.id) })
      .catch(error => ctx.logger.warn(
        `moss-runtime-plugin: adopt ${session.id} failed: ${error.message ?? error}`))
    adoptions.set(session.id, adoption)
    void adoption.finally(() => {
      if (adoptions.get(session.id) === adoption) adoptions.delete(session.id)
    })
  })
  ctx.on('session/disposed', (session) => {
    if (isSubagentSession(session)) return
    disposedRoots.add(session.id)
    adoptions.delete(session.id)
    adoptedRoots.delete(session.id)
    void post('/moss/web/session/disposed', { sessionId: session.id })
      .catch(error => ctx.logger.warn(
        `moss-runtime-plugin: dispose ${session.id} failed: ${error.message ?? error}`))
  })
  ctx.on('agent/status', ({ agent, status }) => {
    ctx.logger.debug(`moss-runtime-plugin: agent ${agent.id} ${status}`)
  })

  // 授权失败必须 fail closed：Control 不可达或拒绝时，不进入模型 step。
  // 子 agent 的 step 直接继承 root turn 的授权，不单独申请。
  ctx.on('agent/pre-step', async ({ agent, turn }, next) => {
    const decision = await next()
    if (decision.kind !== 'enter') return decision
    const session = agent.session
    if (isSubagentSession(session)) return decision
    if (disposedRoots.has(session.id)) return { kind: 'reject' }

    const adoption = adoptions.get(session.id)
    if (adoption !== undefined) await adoption
    if (!adoptedRoots.has(session.id)) {
      // session/created 上报失败（例如 Control 短暂不可用）时补一次采纳；仍失败则拒绝。
      // 补报必须与首次上报同形，否则分支归属元数据会丢。
      try {
        await post('/moss/web/session/adopted', {
          sessionId: session.id,
          parentSessionId: session.header.parentSession ?? null,
          origin: session.header.origin ?? null,
        })
        adoptedRoots.add(session.id)
      } catch (error) {
        ctx.logger.warn(
          `moss-runtime-plugin: adopt ${session.id} retry failed: ${error.message ?? error}`)
        return { kind: 'reject' }
      }
    }
    try {
      const authorization = await post('/moss/web/turn/authorize', {
        sessionId: session.id,
        turn,
      })
      return authorization.allow === true ? decision : { kind: 'reject' }
    } catch (error) {
      ctx.logger.warn(
        `moss-runtime-plugin: authorize ${session.id}#${turn} failed: ${error.message ?? error}`)
      return { kind: 'reject' }
    }
  })

  // Worker 的 ledger 行由 session_spawn 预留；这里只补充工作台事件。
  // 未被预留的子会话会被 Control 403 拒绝，属于正常情况，降到 debug。
  const lastAssistant = new Map()
  ctx.on('session/event', (session, event) => {
    if (event.type === 'assistant/message') {
      const text = assistantText(event.data?.message)
      if (text !== undefined) lastAssistant.set(session.id, text)
      return
    }
    if (event.type !== 'turn/start' && event.type !== 'turn/end') return

    const isEnd = event.type === 'turn/end'
    const payload = { ...(event.data ?? {}) }
    if (isEnd) {
      const text = lastAssistant.get(session.id)
      lastAssistant.delete(session.id)
      if (text !== undefined) payload.lastAssistantMessage = text
    }
    const body = {
      sessionId: session.id,
      type: isEnd ? 'TURN_ENDED' : 'TURN_STARTED',
      eventId: eventIdFor(session, event),
      payload,
    }
    if (typeof event.time === 'number') body.occurredAt = new Date(event.time).toISOString()
    void post('/moss/web/events', body).catch(error => {
      if (error.statusCode === 403) {
        ctx.logger.debug(
          `moss-runtime-plugin: event ${session.id}/${event.type} not tracked`)
        return
      }
      ctx.logger.warn(
        `moss-runtime-plugin: event ${session.id}/${event.type} failed: ${error.message ?? error}`)
    })

    if (!isEnd || isSubagentSession(session)) return
    // 子 agent 的 turn/end 不是 root 轮次，不能用来结束 root 的审计行。
    void post('/moss/web/turn/ended', {
      sessionId: session.id,
      turn: event.data.turn,
      status: event.data.reason?.kind ?? 'unknown',
    }).catch(error => ctx.logger.warn(
      `moss-runtime-plugin: turn end ${session.id}#${event.data.turn} failed: ${error.message ?? error}`))
    scheduleUserSteeringResume(ctx, session, event)
  })

  ctx.effect(() => () => {
    void post('/moss/web/runtime/stopped', runtime)
      .catch(() => {})
  })
}
