/**
 * Moss runtime plugin: the Host half of one Principal's Agent Runtime.
 *
 * P1 only binds the Host to its Control: report ready/stopped and observe
 * session/agent lifecycle. Turn authorization, Session ledger adoption and
 * tool guard calls land in P2/P3. Nothing here replaces a DSH controller.
 */

import { join } from 'node:path'
import {
  fetchAssignmentByRequestId,
  findAssignmentByRequestId,
} from './moss-assignment-client.mjs'
import {
  envelopeFromMessage,
  normalizeArtifactRef,
  promptContent,
  reportEnvelope,
  sanitizeLegacyPrefixField,
} from './moss-envelope.mjs'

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
  method('listConfirmations', 'ListConfirmationsRequest'),
  method('createLocalSession', 'CreateLocalSessionRequest'),
  method('updateTask', 'UpdateTaskRequest'),
  method('linkTaskSession', 'LinkTaskSessionRequest'),
  method('discardTaskSession', 'DiscardTaskSessionRequest'),
  method('getSessionProject', 'GetSessionProjectRequest'),
  method('linkSessionBranch', 'LinkSessionBranchRequest'),
  method('resolveAttention', 'ResolveAttentionRequest'),
  method('getResultPack', 'GetResultPackRequest'),
  method('markSessionRead', 'MarkSessionReadRequest'),
  method('renameLocalSession', 'RenameLocalSessionRequest'),
  method('getPreferences'),
  method('savePreferences', 'SavePreferencesRequest'),
  method('getPromptDefaults'),
])

async function controlRequest(methodName, path, body, timeoutMs = 5000) {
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
    signal: AbortSignal.timeout(timeoutMs),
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
      const isLocalNode = task?.nodeId !== undefined && task.nodeId !== 'server'
      if (!isLocalNode && workspace !== undefined && workspace !== ''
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
        ...request.nodeId === undefined || request.nodeId === null
          ? {} : { nodeId: request.nodeId },
      })
      promptData(ctx)?.setTask?.(task)
      return task
    },
    async listConfirmations(request) {
      const query = new URLSearchParams()
      if (request?.mainSessionId) query.set('mainSessionId', String(request.mainSessionId))
      if (request?.limit !== undefined) query.set('limit', String(request.limit))
      const suffix = query.toString() === '' ? '' : `?${query.toString()}`
      return controlRequest('GET', `/moss/web/confirmations${suffix}`)
    },
    async createLocalSession(request) {
      return controlRequest(
        'POST',
        `/moss/web/tasks/${encodeURIComponent(String(request.taskId))}/local-sessions`,
        request?.sessionId === undefined ? {} : { sessionId: request.sessionId })
    },
    async markSessionRead(request) {
      return controlRequest(
        'POST',
        `/moss/web/session/${encodeURIComponent(String(request.sessionId))}/read`, {})
    },
    async renameLocalSession(request) {
      return controlRequest(
        'POST',
        `/moss/web/session/${encodeURIComponent(String(request.sessionId))}/title`,
        { title: request.title })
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

// ---------------------------------------------------------------------------
// v33: worker 完成/失败回传主会话
//
// 来源登记只活在 Host 进程内：session_continue / session_spawn 在 stock
// sessionController.prompt 前按 requestId 登记，runtime plugin 在
// agent/inbox/claimed 用 message.source.rpcId 匹配（worker 首步
// agent/pre-step 兜底），按轮判定来源。
// ---------------------------------------------------------------------------

const REPORT_SUMMARY_MAX_CHARS = 2000
const REPORT_ITEM_MAX_CHARS = 200
const REPORT_OPEN_QUESTIONS_MAX = 3
const REPORT_NEXT_STEPS_MAX = 2
const REPORT_ARTIFACTS_MAX = 10
const REPORT_ARTIFACTS_LEDGER_MAX = 100

function createMainDispatchRegistry() {
  const bySession = new Map()

  function removeEntry(sessionId, requestId) {
    if (typeof sessionId !== 'string' || typeof requestId !== 'string') return false
    const entries = bySession.get(sessionId)
    if (entries === undefined) return false
    const removed = entries.delete(requestId)
    if (entries.size === 0) bySession.delete(sessionId)
    return removed
  }

  return {
    register(entry) {
      if (entry === null || typeof entry !== 'object') return false
      const { sessionId, requestId } = entry
      if (typeof sessionId !== 'string' || sessionId === ''
          || typeof requestId !== 'string' || requestId === '') return false
      let entries = bySession.get(sessionId)
      if (entries === undefined) {
        entries = new Map()
        bySession.set(sessionId, entries)
      }
      entries.set(requestId, { ...entry })
      return true
    },
    cancel(sessionId, requestId) {
      return removeEntry(sessionId, requestId)
    },
    remove(sessionId, requestId) {
      return removeEntry(sessionId, requestId)
    },
    match(sessionId, requestIds) {
      const entries = bySession.get(sessionId)
      if (entries === undefined || !Array.isArray(requestIds)) return undefined
      for (const requestId of requestIds) {
        if (typeof requestId !== 'string' || requestId === '') continue
        const entry = entries.get(requestId)
        if (entry !== undefined) return entry
      }
      return undefined
    },
    clearSession(sessionId) {
      bySession.delete(sessionId)
    },
  }
}

function turnKey(sessionId, turn) {
  return `${sessionId}:${turn}`
}

function turnEndStatus(reason) {
  const kind = typeof reason?.kind === 'string' && reason.kind.trim() !== ''
    ? reason.kind.trim()
    : 'completed'
  if (kind === 'completed') return 'completed'
  if (kind === 'aborted' || kind === 'forked') return undefined
  return 'failed'
}

function enqueueReport(queues, mainSessionId, run) {
  const previous = queues.get(mainSessionId) ?? Promise.resolve()
  const next = previous.catch(() => {}).then(run)
  queues.set(mainSessionId, next)
  const cleanup = () => {
    if (queues.get(mainSessionId) === next) queues.delete(mainSessionId)
  }
  // then(cleanup, cleanup) handles rejection on both branches without creating
  // a derived rejected promise; the caller still receives `next` for logging.
  void next.then(cleanup, cleanup)
  return next
}

function failureDetail(reason) {
  const reasonKind = typeof reason?.kind === 'string' && reason.kind.trim() !== ''
    ? reason.kind.trim()
    : 'failed'
  const error = reason?.error
  const errorCode = typeof error?.code === 'string' && error.code.trim() !== ''
    ? error.code.trim()
    : null
  let errorMessage = typeof error?.message === 'string' && error.message.trim() !== ''
    ? error.message.trim()
    : null
  if (errorMessage === null && typeof reason?.message === 'string'
      && reason.message.trim() !== '') {
    errorMessage = reason.message.trim()
  }
  return { reasonKind, errorCode, errorMessage }
}

function clipText(value, max) {
  const text = typeof value === 'string' ? value : String(value ?? '')
  if (text.length <= max) return text
  return Array.from(text).slice(0, max).join('')
}

function reportListLines(title, values, limit) {
  if (!Array.isArray(values)) return []
  const items = values
    .filter(item => typeof item === 'string' && item.trim() !== '')
    .map(item => clipText(item.trim(), REPORT_ITEM_MAX_CHARS))
    .slice(0, limit)
  if (items.length === 0) return []
  return [`${title}：`, ...items.map(item => `- ${item}`), '']
}

function buildReportText({
  status, reasonKind, errorCode, errorMessage, taskId, taskTitle, sessionId, label,
  summary, openQuestions, nextSteps, artifacts, lastAssistantMessage, associationReason,
}) {
  const safeTaskTitle = sanitizeLegacyPrefixField(taskTitle) || '未知项目'
  const safeLabel = sanitizeLegacyPrefixField(label) || '项目会话'
  const safeReasonKind = sanitizeLegacyPrefixField(reasonKind) || 'unknown'
  const statusLabel = status === 'completed' ? '已完成' : `失败｜原因：${safeReasonKind}`
  const lines = [
    `【来自子会话｜项目：${safeTaskTitle}｜会话：${safeLabel}｜状态：${statusLabel}】`,
    `项目 id：${taskId ?? '（未知）'}；会话 id：${sessionId}`,
  ]
  if (typeof associationReason === 'string' && associationReason.trim() !== '') {
    const safeReason = sanitizeLegacyPrefixField(associationReason)
    if (safeReason !== '') lines.push(`关联：${clipText(safeReason, REPORT_ITEM_MAX_CHARS)}`)
  }
  lines.push('')
  if (status === 'completed') {
    const conclusion = clipText(summary, REPORT_SUMMARY_MAX_CHARS).trim() || '（无最终回复）'
    lines.push('结论：', conclusion, '')
    lines.push(...reportListLines('待决问题', openQuestions, REPORT_OPEN_QUESTIONS_MAX))
    lines.push(...reportListLines('建议下一步', nextSteps, REPORT_NEXT_STEPS_MAX))
    lines.push(...reportListLines('产物', artifacts, REPORT_ARTIFACTS_MAX))
  } else {
    const detail = [
      errorCode === null || errorCode === '' ? '' : `[${errorCode}]`,
      errorMessage ?? '',
    ].filter(part => part !== '').join(' ').trim()
    lines.push(`失败原因：${detail === '' ? safeReasonKind : detail}`, '')
    const output = clipText(lastAssistantMessage, REPORT_SUMMARY_MAX_CHARS).trim() || '（无）'
    lines.push('最后输出：', output, '')
  }
  lines.push(`完整结果可用 task_get 查看项目 ${taskId ?? '（未知）'}。`)
  return lines.join('\n').trimEnd()
}

function normalizedEventId(raw) {
  const safe = String(raw ?? '').replace(/[^A-Za-z0-9_.@-]/g, '_')
  return safe === '' ? `evt_${Date.now()}` : safe
}

async function deliverTurnReport(ctx, {
  session, event, origin, lastAssistantMessage, postedEvent, registry, stepStarted,
  reportMessages,
}) {
  const status = turnEndStatus(event.data?.reason)
  if (status === undefined) return
  if (origin === undefined || typeof origin !== 'object'
      || typeof origin.mainSessionId !== 'string' || origin.mainSessionId === '') {
    ctx.logger?.warn?.(
      `moss-runtime-plugin: report skipped for ${session.id}#${event.data?.turn}: missing main session`)
    return
  }
  const turn = event.data?.turn

  const failure = status === 'failed'
    ? failureDetail(event.data?.reason)
    : { reasonKind: 'completed', errorCode: null, errorMessage: null }

  let postedOk = false
  try {
    await postedEvent
    postedOk = true
  } catch {
    // TURN_ENDED 的失败已由 session/event 的监听日志记录；回传仍用本地信息兜底。
  }
  let context
  if (postedOk) {
    try {
      const value = await controlRequest('GET',
        `/moss/web/session/${encodeURIComponent(session.id)}/report-context`
        + `?actorSessionId=${encodeURIComponent(origin.mainSessionId)}`)
      if (value !== null && value !== undefined && typeof value === 'object'
          && !Array.isArray(value)) {
        context = value
      } else {
        ctx.logger?.warn?.(
          `moss-runtime-plugin: report context ${session.id} returned non-object`)
      }
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-runtime-plugin: report context ${session.id} failed: ${
          error instanceof Error ? error.message : error}`)
    }
  }

  // report-context 是会话级「最新」；只采信与本轮 turn 对得上的上下文，
  // 以及确实带本轮助手文本的结果包，避免拿到下一轮或上一轮的残留。
  const contextTurn = context?.lastTurn
  const freshContext = context !== undefined && contextTurn !== null
    && typeof contextTurn === 'object' && contextTurn.turn === turn
    ? context : undefined
  const cleanReportField = (value, id) => {
    const cleaned = sanitizeLegacyPrefixField(value)
    if (cleaned === '') return undefined
    return cleaned === String(id ?? '').trim() ? undefined : cleaned
  }
  const resolvedTaskId = freshContext?.taskId ?? origin.taskId ?? null
  const contextTitle = cleanReportField(freshContext?.taskTitle, resolvedTaskId)
  const originTitle = cleanReportField(origin.taskTitle, resolvedTaskId)
  const contextLabel = cleanReportField(freshContext?.label, session.id)
  const originLabel = cleanReportField(origin.label, session.id)
  const taskTitle = contextTitle ?? originTitle ?? '未知项目'
  const label = contextLabel ?? originLabel ?? '项目会话'
  const taskId = resolvedTaskId
  const hasCurrentAssistant = typeof freshContext?.lastAssistantMessage === 'string'
    && freshContext.lastAssistantMessage !== ''
  const latestResult = status === 'completed' && freshContext !== undefined
    && hasCurrentAssistant && freshContext.latestResult !== null
    && typeof freshContext.latestResult === 'object'
    ? freshContext.latestResult
    : undefined
  const summary = status === 'completed'
    ? (typeof latestResult?.summary === 'string' && latestResult.summary !== ''
      ? latestResult.summary : (lastAssistantMessage ?? ''))
    : ''
  const contextAssistant = hasCurrentAssistant
    ? freshContext.lastAssistantMessage : lastAssistantMessage
  const allArtifacts = Array.isArray(latestResult?.artifacts)
    ? [...new Set(latestResult.artifacts.map(normalizeArtifactRef).filter(item => item !== ''))]
    : []
  const artifactTotal = allArtifacts.length
  const artifactList = allArtifacts.slice(0, REPORT_ARTIFACTS_LEDGER_MAX)
  const text = buildReportText({
    status,
    reasonKind: failure.reasonKind,
    errorCode: failure.errorCode,
    errorMessage: failure.errorMessage,
    taskId,
    taskTitle,
    sessionId: session.id,
    label,
    summary,
    openQuestions: latestResult?.openQuestions,
    nextSteps: latestResult?.nextSteps,
    artifacts: artifactList,
    lastAssistantMessage: contextAssistant,
    associationReason: origin.reason,
  })

  const reportRequestId = `main-report-${session.id}-${turn}`
  const reportMessageId = normalizedEventId(`msg_report_${session.id}_${turn}`)

  // 先写 Report 事实，再唤醒 MAIN；写账本失败只记日志，不阻断原有回传。
  let assignmentId = typeof origin.assignmentId === 'string' && origin.assignmentId !== ''
    ? origin.assignmentId : undefined
  if (assignmentId === undefined && typeof origin.requestId === 'string' && origin.requestId !== '') {
    try {
      assignmentId = await findAssignmentByRequestId({
        request: (methodName, path, body) => controlRequest(methodName, path, body),
        requestId: origin.requestId,
      })
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-runtime-plugin: find assignment by request ${origin.requestId} failed: ${
          error instanceof Error ? error.message : error}`)
    }
  }
  const reportKind = status === 'completed' ? 'ready' : 'failed'
  const reportDetail = status === 'completed'
    ? (clipText(summary, REPORT_SUMMARY_MAX_CHARS).trim() || '（无最终回复）')
    : clipText([
      failure.errorCode === null || failure.errorCode === '' ? '' : `[${failure.errorCode}]`,
      failure.errorMessage ?? failure.reasonKind,
    ].filter(part => part !== '').join(' ').trim() || failure.reasonKind,
    REPORT_SUMMARY_MAX_CHARS)
  let reportWritten = false
  if (assignmentId !== undefined) {
    try {
      await controlRequest('POST',
        `/moss/web/assignments/${encodeURIComponent(assignmentId)}/reports`, {
          messageId: reportMessageId,
          kind: reportKind,
          summary: reportDetail,
          artifactRefs: JSON.stringify(artifactList),
          sourceSessionId: session.id,
          sourceTurnId: String(turn),
        })
      reportWritten = true
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-runtime-plugin: write report ${assignmentId}#${turn} failed: ${
          error instanceof Error ? error.message : error}`)
    }
  }
  const envelope = assignmentId === undefined ? undefined : reportEnvelope({
    assignmentId,
    requestId: origin.requestId,
    messageId: reportMessageId,
    text,
    artifacts: artifactList,
    artifactTotal,
    fromSessionId: session.id,
    toSessionId: origin.mainSessionId,
  })

  let delivered = false
  const controller = typeof ctx.get === 'function' ? ctx.get('sessionController') : undefined
  if (controller === undefined || typeof controller.prompt !== 'function') {
    ctx.logger?.warn?.(
      `moss-runtime-plugin: sessionController unavailable; cannot wake main ${origin.mainSessionId} for ${session.id}#${turn}`)
  } else {
    if (envelope !== undefined && reportMessages !== undefined) {
      // 只信任本 Host 实际投出的 report requestId + 信封；claimed/pre-step 必须核对。
      reportMessages.set(reportRequestId, {
        assignmentId,
        messageId: reportMessageId,
      })
    }
    try {
      await controller.prompt({
        sessionId: origin.mainSessionId,
        requestId: reportRequestId,
        mode: 'queue',
        content: promptContent(text, envelope),
      }, AbortSignal.timeout(5000))
      delivered = true
    } catch (error) {
      reportMessages?.delete(reportRequestId)
      ctx.logger?.warn?.(
        `moss-runtime-plugin: wake main ${origin.mainSessionId} for ${session.id}#${turn} failed: ${
          error instanceof Error ? error.message : error}`)
    }
  }

  // DSH 在 preStep 里先 claim 再装配/走 waterfall；若在 step/start 之前抛错，
  // inbox.returnClaims() 会把消息退回 next-turn，之后会重放同一 requestId。
  // 这种未启动的 error 终态保留登记，供重放轮再次命中；其余终态消息已消费，移除登记。
  if (stepStarted || failure.reasonKind !== 'error') {
    try {
      registry.remove(session.id, origin.requestId)
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-runtime-plugin: clear dispatch ${session.id} failed: ${
          error instanceof Error ? error.message : error}`)
    }
  }

  try {
    await post('/moss/web/events', {
      sessionId: session.id,
      type: 'SESSION_REPORTED',
      eventId: normalizedEventId(`evt_report_${session.id}_${turn}`),
      ...(assignmentId === undefined ? {} : {
        assignmentId,
        messageId: reportMessageId,
        source: 'CHILD_REPORT',
      }),
      payload: {
        source: 'CHILD',
        mainSessionId: origin.mainSessionId,
        workerSessionId: session.id,
        taskId,
        turn,
        status,
        reason: status === 'completed' ? 'completed' : failure.reasonKind,
        triggerTool: origin.tool ?? null,
        dispatchRequestId: origin.requestId ?? null,
        ...(assignmentId === undefined ? {} : { assignmentId }),
        ...(typeof origin.reason === 'string' && origin.reason !== ''
          ? { dispatchReason: origin.reason } : {}),
        ...(typeof origin.basis === 'string' && origin.basis !== ''
          ? { dispatchBasis: origin.basis } : {}),
        reportRequestId,
        reportMessageId,
        reportWritten,
        delivered,
      },
    })
  } catch (error) {
    ctx.logger?.warn?.(
      `moss-runtime-plugin: SESSION_REPORTED ${session.id}#${turn} failed: ${
        error instanceof Error ? error.message : error}`)
  }
}

/**
 * 本地节点回执唤醒主会话时，复用服务器子会话回报的可读文本格式
 * （【来自子会话…】前缀 + 正文），让客户端把它渲染成 Report block 而不是普通文本。
 */
export function localWakeupReportText(wakeup, mainSessionId) {
  const reportKind = typeof wakeup.reportKind === 'string' && wakeup.reportKind !== ''
    ? wakeup.reportKind : 'ready'
  const completed = reportKind === 'ready'
  const summary = typeof wakeup.summary === 'string' && wakeup.summary !== ''
    ? wakeup.summary
    : `本地任务已回执（${wakeup.reportKind ?? 'done'}）`
  const sessionId = wakeup.sourceSessionId ?? wakeup.targetSessionId ?? mainSessionId
  return buildReportText({
    status: completed ? 'completed' : 'failed',
    reasonKind: reportKind,
    errorCode: null,
    errorMessage: completed ? null : summary,
    taskId: wakeup.taskId ?? null,
    taskTitle: typeof wakeup.taskTitle === 'string' && wakeup.taskTitle !== ''
      ? wakeup.taskTitle : '未知项目',
    sessionId,
    label: typeof wakeup.label === 'string' && wakeup.label !== ''
      ? wakeup.label : '项目会话',
    summary,
    openQuestions: [],
    nextSteps: [],
    artifacts: [],
    lastAssistantMessage: '',
    associationReason: undefined,
  })
}

function startMainWakeupLoop(ctx, options) {
  const reportMessages = options?.reportMessages
  const baseUrl = controlUrl()
  const token = controlToken()
  const runtime = runtimeId()
  if (!baseUrl || !token) return () => {}
  let stopped = false
  let timer = null
  const initialDelay = Number(process.env.MOSS_WAKEUP_INITIAL_DELAY_MS ?? 3000)
  const sleep = (ms) => new Promise(resolve => {
    if (stopped) return resolve()
    timer = setTimeout(() => { timer = null; resolve() }, ms)
    if (typeof timer.unref === 'function') timer.unref()
  })
  const longRequest = async (method, path, body, timeoutMs = 30000) => {
    const response = await fetch(`${baseUrl}${path}`, {
      method,
      headers: {
        Authorization: `Bearer ${token}`,
        'Content-Type': 'application/json',
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    })
    if (response.status === 204) return null
    let parsed = null
    try { parsed = await response.json() } catch { parsed = null }
    if (!response.ok) {
      const failure = new Error(parsed?.error ?? `E_CONTROL_${response.status}`)
      failure.statusCode = response.status
      throw failure
    }
    return parsed
  }
  let cachedMain = null
  async function ensureMain() {
    if (cachedMain) return cachedMain
    try {
      const main = await longRequest('GET', '/moss/web/session/main', undefined, 5000)
      if (typeof main?.sessionId === 'string' && main.sessionId !== '') cachedMain = main.sessionId
    } catch { /* retry next loop */ }
    return cachedMain
  }
  async function run() {
    if (initialDelay > 0) await sleep(initialDelay)
    let failures = 0
    while (!stopped) {
      try {
        const mainSessionId = await ensureMain()
        if (!mainSessionId) {
          await sleep(2000)
          continue
        }
        const query = new URLSearchParams({
          mainSessionId, runtimeId: runtime, waitMs: '25000',
        })
        const wakeup = await longRequest(
          'GET', `/moss/web/main-wakeups/next?${query.toString()}`, undefined, 32000)
        failures = 0
        if (!wakeup || typeof wakeup.wakeupId !== 'string') continue
        let delivered = false
        let errorMessage
        try {
          const controller = typeof ctx.get === 'function'
            ? ctx.get('sessionController') : ctx.sessionController
          if (controller === undefined || typeof controller.prompt !== 'function') {
            throw new Error('sessionController unavailable')
          }
          const assignmentId = wakeup.assignmentId
          const fromSessionId = wakeup.sourceSessionId
            ?? wakeup.targetSessionId ?? mainSessionId
          const text = localWakeupReportText(wakeup, mainSessionId)
          const messageId = typeof wakeup.messageId === 'string' && wakeup.messageId !== ''
            ? wakeup.messageId : `msgrep_${wakeup.reportId ?? wakeup.wakeupId}`
          const envelope = reportEnvelope({
            assignmentId,
            requestId: `wake_${wakeup.wakeupId}`,
            messageId,
            text,
            artifacts: [],
            fromSessionId,
            toSessionId: mainSessionId,
            nodeId: wakeup.nodeId ?? 'server',
          })
          const requestId = `wake_${wakeup.wakeupId}`
          if (reportMessages !== undefined && typeof assignmentId === 'string'
              && assignmentId !== '') {
            reportMessages.set(requestId, { assignmentId, messageId })
          }
          try {
            await controller.prompt({
              sessionId: mainSessionId,
              requestId,
              mode: 'queue',
              content: promptContent(text, envelope),
            }, AbortSignal.timeout(10_000))
            delivered = true
          } catch (promptError) {
            reportMessages?.delete(requestId)
            throw promptError
          }
        } catch (error) {
          errorMessage = error instanceof Error ? error.message : String(error)
        }
        try {
          await longRequest(
            'POST',
            `/moss/web/main-wakeups/${encodeURIComponent(wakeup.wakeupId)}/ack`,
            {
              claimToken: wakeup.claimToken ?? wakeup.claimId,
              delivered,
              ...errorMessage === undefined ? {} : { error: errorMessage },
            },
            5000)
        } catch { /* next poll retries */ }
        if (!delivered) {
          const attempt = Number.isFinite(wakeup.attempts) ? wakeup.attempts : 1
          await sleep(Math.min(30_000, 1000 * Math.max(1, attempt)))
        }
      } catch (error) {
        failures += 1
        await sleep(Math.min(10_000, 1000 * 2 ** Math.min(3, failures)))
      }
    }
  }
  void run()
  return () => {
    stopped = true
    if (timer) clearTimeout(timer)
    timer = null
  }
}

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
  const dispatchRegistry = createMainDispatchRegistry()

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
    ctx.provide('mossMainDispatch', dispatchRegistry)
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
  const lastAssistant = new Map()
  const turnOrigins = new Map()
  const reportOrigins = new Map()
  const reportMessages = new Map()
  const originRecoveries = new Map()
  const assignmentTurns = new Set()
  const pendingTurnStarts = new Map()

  async function recoverOrigin(sessionId, requestId, fallbackMessageId) {
    try {
      const assignment = await fetchAssignmentByRequestId({
        request: (methodName, path, body) => controlRequest(methodName, path, body),
        requestId,
      })
      if (assignment === undefined || assignment.targetSessionId !== sessionId
          || typeof assignment.dispatcherSessionId !== 'string'
          || assignment.dispatcherSessionId === '') {
        return undefined
      }
      const messageId = typeof assignment.briefMessageId === 'string'
        && assignment.briefMessageId !== ''
        ? assignment.briefMessageId
        : (typeof fallbackMessageId === 'string' && fallbackMessageId !== ''
          ? fallbackMessageId : undefined)
      return {
        sessionId,
        requestId,
        assignmentId: assignment.assignmentId,
        ...(messageId === undefined ? {} : { messageId }),
        mainSessionId: assignment.dispatcherSessionId,
        // 重启后进程内 tool 名丢失；payload triggerTool 允许为 null。
        tool: null,
      }
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-runtime-plugin: recover assignment for ${sessionId}/${requestId} failed: ${
          error instanceof Error ? error.message : error}`)
      return undefined
    }
  }

  function ensureRecoveredOrigin(sessionId, turn, requestId, fallbackMessageId) {
    const key = turnKey(sessionId, turn)
    if (turnOrigins.has(key)) return Promise.resolve(turnOrigins.get(key))
    let recovery = originRecoveries.get(key)
    if (recovery === undefined) {
      recovery = recoverOrigin(sessionId, requestId, fallbackMessageId)
        .then(origin => {
          if (origin !== undefined && !disposedRoots.has(sessionId)) {
            turnOrigins.set(key, origin)
          }
          return origin
        })
        .finally(() => {
          if (originRecoveries.get(key) === recovery) originRecoveries.delete(key)
        })
      originRecoveries.set(key, recovery)
    }
    return recovery
  }

  function assignmentEnvelopeMessage(message, rpcId) {
    const envelope = envelopeFromMessage(message)
    if (envelope?.kind !== 'ASSIGNMENT'
        || typeof envelope.metadata?.requestId !== 'string'
        || envelope.metadata.requestId !== rpcId) {
      return undefined
    }
    return envelope
  }

  function turnAttribution(key) {
    const origin = turnOrigins.get(key)
    const reportOrigin = reportOrigins.get(key)
    const reportTurn = reportTurns.has(key)
    if (origin?.assignmentId) {
      return {
        assignmentId: origin.assignmentId,
        ...(typeof origin.messageId === 'string' && origin.messageId !== ''
          ? { messageId: origin.messageId } : {}),
        source: 'MAIN_ASSIGNMENT',
      }
    }
    if (reportOrigin?.assignmentId) {
      return {
        assignmentId: reportOrigin.assignmentId,
        ...(typeof reportOrigin.messageId === 'string' && reportOrigin.messageId !== ''
          ? { messageId: reportOrigin.messageId } : {}),
        source: 'CHILD_REPORT',
      }
    }
    if (!origin && !reportTurn && !assignmentTurns.has(key)) {
      return { source: 'HUMAN' }
    }
    return {}
  }

  function postTurnEvent(session, body) {
    const postedEvent = post('/moss/web/events', body)
    void postedEvent.catch(error => {
      if (error.statusCode === 403) {
        ctx.logger.debug(
          `moss-runtime-plugin: event ${session.id}/${body.type} not tracked`)
        return
      }
      ctx.logger.warn(
        `moss-runtime-plugin: event ${session.id}/${body.type} failed: ${error.message ?? error}`)
    })
    return postedEvent
  }

  function queueTurnStart(session, event, key) {
    pendingTurnStarts.set(key, {
      session,
      sessionId: session.id,
      eventId: eventIdFor(session, event),
      payload: { ...(event.data ?? {}) },
      ...(typeof event.time === 'number'
        ? { occurredAt: new Date(event.time).toISOString() } : {}),
      posted: false,
      flushed: undefined,
    })
  }

  function flushPendingTurnStart(key) {
    const pending = pendingTurnStarts.get(key)
    if (pending === undefined) return Promise.resolve()
    if (pending.flushed !== undefined) return pending.flushed
    pending.flushed = (async () => {
      try {
        // stock DSH 先 append turn/start、后 inbox.claim；期间可能刚启动 origin 恢复，
        // 等恢复落定后再决定归因，避免把受委托轮次误标成 HUMAN。
        while (true) {
          const recovery = originRecoveries.get(key)
          if (recovery === undefined) break
          await recovery.catch(() => {})
        }
        if (pending.posted) return
        pending.posted = true
        const body = {
          sessionId: pending.sessionId,
          type: 'TURN_STARTED',
          eventId: pending.eventId,
          payload: pending.payload,
          ...turnAttribution(key),
        }
        if (pending.occurredAt !== undefined) body.occurredAt = pending.occurredAt
        try {
          await postTurnEvent(pending.session, body)
        } catch {
          // postTurnEvent 已记录日志；TURN_STARTED 失败不能变成 unhandled rejection。
        }
      } finally {
        // POST 完成前保留条目，turn/end 才能 await 在途 flush 保证 TURN_STARTED 先落库。
        pendingTurnStarts.delete(key)
      }
    })()
    return pending.flushed
  }

  const handledTurns = new Set()
  const startedTurns = new Set()
  const reportTurns = new Set()
  const reportQueues = new Map()
  ctx.on('session/created', (session) => {
    if (isSubagentSession(session)) return
    // Host 回收/重启后冷会话 resume 会再次触发 session/created；必须清掉旧 dispose 标记，
    // 否则恢复后的 pre-step 会被 disposedRoots 拒绝。
    disposedRoots.delete(session.id)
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
    lastAssistant.delete(session.id)
    dispatchRegistry.clearSession(session.id)
    for (const key of [...turnOrigins.keys()]) {
      if (key.startsWith(`${session.id}:`)) turnOrigins.delete(key)
    }
    for (const key of [...handledTurns]) {
      if (key.startsWith(`${session.id}:`)) handledTurns.delete(key)
    }
    for (const key of [...startedTurns]) {
      if (key.startsWith(`${session.id}:`)) startedTurns.delete(key)
    }
    for (const key of [...reportTurns]) {
      if (key.startsWith(`${session.id}:`)) reportTurns.delete(key)
    }
    for (const key of [...reportOrigins.keys()]) {
      if (key.startsWith(`${session.id}:`)) reportOrigins.delete(key)
    }
    for (const key of [...assignmentTurns]) {
      if (key.startsWith(`${session.id}:`)) assignmentTurns.delete(key)
    }
    for (const key of [...originRecoveries.keys()]) {
      if (key.startsWith(`${session.id}:`)) originRecoveries.delete(key)
    }
    for (const key of [...pendingTurnStarts.keys()]) {
      if (key.startsWith(`${session.id}:`)) pendingTurnStarts.delete(key)
    }
    void post('/moss/web/session/disposed', { sessionId: session.id })
      .catch(error => ctx.logger.warn(
        `moss-runtime-plugin: dispose ${session.id} failed: ${error.message ?? error}`))
  })
  ctx.on('agent/status', ({ agent, status }) => {
    ctx.logger.debug(`moss-runtime-plugin: agent ${agent.id} ${status}`)
  })

  // 来源匹配的主入口：DSH 在 propose step 之前就已把消息从 inbox claim 掉，
  // 并在这里同步发 agent/inbox/claimed；早于本插件的 pre-step 门（如
  // archived-session-gate）直接 reject、或 waterfall 之前装配抛错时，pre-step
  // 不会再跑，但 claim 事件已经发生，主会话触发的失败轮次才能如实回传。
  ctx.on('agent/inbox/claimed', ({ agent, message, turn }) => {
    const session = agent?.session
    if (session === undefined || isSubagentSession(session)) return
    const key = turnKey(session.id, turn)
    const rpcId = message?.source?.rpcId
    if (typeof rpcId === 'string' && rpcId !== '') {
      if (rpcId.startsWith('main-report-')) {
        reportTurns.add(key)
      }
      try {
        const trustedReport = reportMessages.get(rpcId)
        if (trustedReport !== undefined) {
          const envelope = envelopeFromMessage(message)
          if (envelope?.kind === 'REPORT'
              && envelope.messageId === trustedReport.messageId
              && envelope.metadata?.assignmentId === trustedReport.assignmentId) {
            reportTurns.add(key)
            reportOrigins.set(key, {
              assignmentId: trustedReport.assignmentId,
              messageId: trustedReport.messageId,
            })
            reportMessages.delete(rpcId)
          }
        }
        const matched = dispatchRegistry.match(session.id, [rpcId])
        const assignmentEnvelope = matched === undefined && !rpcId.startsWith('main-report-')
          ? assignmentEnvelopeMessage(message, rpcId) : undefined
        if (matched !== undefined) {
          turnOrigins.set(key, matched)
        } else if (assignmentEnvelope !== undefined) {
          assignmentTurns.add(key)
          void ensureRecoveredOrigin(session.id, turn, rpcId, assignmentEnvelope.messageId)
        }
      } catch (error) {
        ctx.logger.warn(
          `moss-runtime-plugin: match claimed dispatch ${session.id}#${turn} failed: ${
            error instanceof Error ? error.message : error}`)
      }
    }
    const hasKnown = turnOrigins.has(key) || reportOrigins.has(key)
      || reportTurns.has(key) || assignmentTurns.has(key)
      || originRecoveries.has(key)
    if (hasKnown) {
      void flushPendingTurnStart(key).catch(() => {})
    } else {
      // 同一批 claim 可能紧跟另一条带来源的消息；等同步 claim 循环结束后再判 HUMAN。
      queueMicrotask(() => { void flushPendingTurnStart(key).catch(() => {}) })
    }
  })

  // 授权失败必须 fail closed：Control 不可达或拒绝时，不进入模型 step。
  // 子 agent 的 step 直接继承 root turn 的授权，不单独申请。
  // pre-step 的来源匹配保留为兜底（覆盖未发 claimed 的旧路径/测试）。
  ctx.on('agent/pre-step', async ({ agent, turn, step, messages }, next) => {
    const session = agent.session
    if (!isSubagentSession(session) && (step === undefined || step === 1)
        && typeof session?.id === 'string' && Array.isArray(messages)) {
      try {
        const rpcIds = messages.map(message => message?.source?.rpcId)
        if (rpcIds.some(rpcId => typeof rpcId === 'string'
          && rpcId.startsWith('main-report-'))) {
          reportTurns.add(turnKey(session.id, turn))
        }
        for (const message of messages) {
          const rpcId = message?.source?.rpcId
          const trustedReport = typeof rpcId === 'string'
            ? reportMessages.get(rpcId) : undefined
          if (trustedReport === undefined) continue
          const envelope = envelopeFromMessage(message)
          if (envelope?.kind === 'REPORT'
              && envelope.messageId === trustedReport.messageId
              && envelope.metadata?.assignmentId === trustedReport.assignmentId) {
            reportTurns.add(turnKey(session.id, turn))
            reportOrigins.set(turnKey(session.id, turn), {
              assignmentId: trustedReport.assignmentId,
              messageId: trustedReport.messageId,
            })
            reportMessages.delete(rpcId)
          }
        }
        const matched = dispatchRegistry.match(session.id, rpcIds)
        if (matched !== undefined) {
          turnOrigins.set(turnKey(session.id, turn), matched)
        } else {
          for (const message of messages) {
            const rpcId = message?.source?.rpcId
            if (typeof rpcId !== 'string' || rpcId === ''
                || rpcId.startsWith('main-report-')) continue
            const envelope = assignmentEnvelopeMessage(message, rpcId)
            if (envelope === undefined) continue
            assignmentTurns.add(turnKey(session.id, turn))
            await ensureRecoveredOrigin(session.id, turn, rpcId, envelope.messageId)
            break
          }
        }
      } catch (error) {
        ctx.logger.warn(
          `moss-runtime-plugin: match dispatch ${session.id}#${turn} failed: ${
            error instanceof Error ? error.message : error}`)
      }
      void flushPendingTurnStart(turnKey(session.id, turn)).catch(() => {})
    }
    const decision = await next()
    if (decision.kind !== 'enter') return decision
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
  ctx.on('session/event', async (session, event) => {
    if (event.type === 'step/start' && !isSubagentSession(session)) {
      startedTurns.add(turnKey(session.id, event.data?.turn))
      return
    }
    if (event.type === 'assistant/message') {
      const text = assistantText(event.data?.message)
      if (text !== undefined) lastAssistant.set(session.id, text)
      return
    }
    if (event.type !== 'turn/start' && event.type !== 'turn/end') return

    const isEnd = event.type === 'turn/end'
    const key = turnKey(session.id, event.data?.turn)
    if (!isEnd && !isSubagentSession(session)) {
      // stock DSH 先 append turn/start，之后才 inbox.claim 并触发 claimed/pre-step；
      // 此刻还没有归因来源，先挂起，等 claim/pre-step 确定后补发。
      queueTurnStart(session, event, key)
      const hasState = turnOrigins.has(key) || reportOrigins.has(key)
        || reportTurns.has(key) || assignmentTurns.has(key)
        || originRecoveries.has(key)
      if (hasState) await flushPendingTurnStart(key).catch(() => {})
      return
    }
    if (!isSubagentSession(session)) {
      const pending = pendingTurnStarts.get(key)
      if (pending !== undefined) {
        // 保证 TURN_STARTED 先于 TURN_ENDED 落库，并带与 end 相同的归因。
        await flushPendingTurnStart(key).catch(() => {})
      } else {
        const recovering = originRecoveries.get(key)
        if (recovering !== undefined) await recovering.catch(() => {})
      }
    }
    const origin = turnOrigins.get(key)
    const reportOrigin = reportOrigins.get(key)
    const reportTurn = reportTurns.has(key)
    const payload = { ...(event.data ?? {}) }
    let lastAssistantMessage
    if (isEnd) {
      if (reportTurn) payload.trigger = 'CHILD_REPORT'
      const text = lastAssistant.get(session.id)
      lastAssistant.delete(session.id)
      lastAssistantMessage = text
      if (text !== undefined) payload.lastAssistantMessage = text
    }
    const attribution = isSubagentSession(session) ? {} : turnAttribution(key)
    const body = {
      sessionId: session.id,
      type: isEnd ? 'TURN_ENDED' : 'TURN_STARTED',
      eventId: eventIdFor(session, event),
      payload,
      ...attribution,
    }
    if (typeof event.time === 'number') body.occurredAt = new Date(event.time).toISOString()
    const postedEvent = postTurnEvent(session, body)

    if (!isEnd || isSubagentSession(session)) return
    // 子 agent 的 turn/end 不是 root 轮次，不能用来结束 root 的审计行。
    void post('/moss/web/turn/ended', {
      sessionId: session.id,
      turn: event.data.turn,
      status: event.data.reason?.kind ?? 'unknown',
    }).catch(error => ctx.logger.warn(
      `moss-runtime-plugin: turn end ${session.id}#${event.data.turn} failed: ${error.message ?? error}`))
    scheduleUserSteeringResume(ctx, session, event)

    turnOrigins.delete(key)
    reportOrigins.delete(key)
    reportTurns.delete(key)
    assignmentTurns.delete(key)
    pendingTurnStarts.delete(key)
    const stepStarted = startedTurns.delete(key)
    if (origin !== undefined && !handledTurns.has(key)) {
      // 在入队前同步登记，避免排队期间 session/disposed 清理后又由延迟执行补回 key。
      handledTurns.add(key)
      // 同一主会话的回传按完成/触发顺序串行投递，避免不同 worker 的
      // report-context 往返时延把唤醒顺序打乱。
      void enqueueReport(reportQueues, origin.mainSessionId, () => deliverTurnReport(ctx, {
        session,
        event,
        origin,
        lastAssistantMessage,
        postedEvent,
        registry: dispatchRegistry,
        stepStarted,
        reportMessages,
      })).catch(error => ctx.logger.warn(
        `moss-runtime-plugin: report ${session.id}#${event.data?.turn} failed: ${
          error instanceof Error ? error.message : error}`))
    }
  })

  const stopWakeups = startMainWakeupLoop(ctx, { runtime, reportMessages })
  ctx.effect(() => () => {
    stopWakeups()
    void post('/moss/web/runtime/stopped', runtime)
      .catch(() => {})
  })
}
