// 主会话方案级派发（独立 Host 插件）：session_dispatch。
//
// 不修改 DSH 核心，也不与 session_continue / session_spawn 混写：
// - action:'plan' 只做形状校验与只读 preflight，生成进程内草稿（TTL 30 分钟）
//   并写 DISPATCH_PROPOSED；不创建项目/会话，不发送消息。
// - action:'execute' 在用户确认后整批执行 create_project / new_session /
//   continue_session，按并发上限执行，逐目标返回结果，部分失败不中断；
//   写 DISPATCH_EXECUTED 与带 planId 的逐目标事件。
//
// 批次内 new_session 复用 session_spawn 的创建链路，但不再逐条弹 DSH 原生审批
// （方案级确认已在对话中完成）；仍通过 Control 校验归属、归档与预留。

import { randomUUID } from 'node:crypto'
import { resolve, sep } from 'node:path'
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

export const name = 'moss-main-dispatch'
export const inject = ['tools', 'sessionController', 'workspaceRegistry']

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const WORKSPACE_ENV = 'MOSS_WORKSPACE_PATH'
const DEFAULT_TIMEOUT_MS = 5000

const MAX_TARGETS = 8
const MAX_CONCURRENCY = 3
const DEFAULT_CONCURRENCY = 3
const PLAN_TTL_MS = 30 * 60 * 1000
const EVENT_PAYLOAD_MAX_BYTES = 200 * 1024
const TITLE_MAX = 8000
const DESCRIPTION_MAX = 8000
const INSTRUCTIONS_MAX = 8000
const LABEL_MAX = 200
const BRIEF_MAX = 4000
const MESSAGE_MAX = 4000
const REASON_MAX = 200
const REF_MAX = 20

const KINDS = new Set(['create_project', 'new_session', 'continue_session'])
const BUSY_POLICIES = new Set(['skip', 'queue'])

class MossDispatchError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossDispatchError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossDispatchError(code, message)
}

function codePointLength(value) {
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
    fail('E_CONFIG', 'Moss 派发工具缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss 派发工具 Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss 派发工具只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('Moss 派发工具超时')), millis)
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
      const failure = new MossDispatchError(code, detail)
      failure.statusCode = response.status
      throw failure
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      fail('E_BAD_RESPONSE', `Moss Control ${method} ${path} 返回非法 JSON`)
    }
    return parsed
  } catch (error) {
    if (error instanceof MossDispatchError) throw error
    if (signal?.aborted) fail('E_CANCELLED', 'Moss 派发工具调用已取消')
    fail('E_UNAVAILABLE', 'Moss Control 不可达或超时')
  } finally {
    timed.close()
  }
}

async function bestEffort(ctx, label, run) {
  try {
    return await run()
  } catch (error) {
    ctx.logger?.warn?.(`moss-main-dispatch: ${label} failed: ${error?.message ?? error}`)
    return undefined
  }
}

function requireText(value, field, max) {
  if (typeof value !== 'string' || value.trim() === '') {
    fail('E_BAD_ARGS', `缺少参数 ${field}`)
  }
  const trimmed = value.trim()
  if (max !== undefined && codePointLength(trimmed) > max) {
    fail('E_BAD_ARGS', `${field} 最多 ${max} 字`)
  }
  return trimmed
}

function optionalText(value, field, max) {
  if (value === undefined || value === null || value === '') return undefined
  if (typeof value !== 'string') {
    fail('E_BAD_ARGS', `${field} 必须是字符串`)
  }
  if (max !== undefined && codePointLength(value) > max) {
    fail('E_BAD_ARGS', `${field} 最多 ${max} 字`)
  }
  return value
}

function actorOf(exec) {
  const actor = exec?.agent?.session?.id
  if (typeof actor !== 'string' || actor === '') {
    fail('E_NO_SESSION', '派发工具必须由 Agent 会话调用')
  }
  return actor
}

function withQuery(path, params) {
  const query = params.toString()
  return query === '' ? path : `${path}?${query}`
}

function render(_args, value) {
  return [{ type: 'text', text: JSON.stringify(value) }]
}

function parseBusyPolicy(value, field) {
  if (value === undefined) return undefined
  if (typeof value !== 'string' || !BUSY_POLICIES.has(value)) {
    fail('E_BAD_ARGS', `${field} 必须是 skip 或 queue`)
  }
  return value
}

function parseConcurrency(value) {
  if (value === undefined) return DEFAULT_CONCURRENCY
  if (!Number.isInteger(value) || value < 1 || value > MAX_CONCURRENCY) {
    fail('E_BAD_ARGS', `concurrency 必须是 1–${MAX_CONCURRENCY} 的整数`)
  }
  return value
}

function normalizeTargets(rawTargets, busyPolicy) {
  if (!Array.isArray(rawTargets) || rawTargets.length === 0) {
    fail('E_BAD_ARGS', `targets 必须是 1–${MAX_TARGETS} 个目标的数组`)
  }
  if (rawTargets.length > MAX_TARGETS) {
    fail('E_BAD_ARGS', `targets 最多 ${MAX_TARGETS} 个`)
  }
  const refs = new Set()
  const normalized = rawTargets.map((raw, index) => {
    if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
      fail('E_BAD_ARGS', `targets[${index}] 必须是对象`)
    }
    const kind = raw.kind
    if (!KINDS.has(kind)) {
      fail('E_BAD_ARGS', `targets[${index}].kind 必须是 create_project、new_session 或 continue_session`)
    }
    if (kind === 'create_project') {
      if (raw.instructions !== undefined || raw.brief !== undefined) {
        fail('E_BAD_ARGS',
          `targets[${index}]：create_project 不接受 instructions/brief；项目提示词在创建后到项目详情编辑`)
      }
      const title = requireText(raw.title, `targets[${index}].title`, TITLE_MAX)
      const description = optionalText(
        raw.description, `targets[${index}].description`, DESCRIPTION_MAX)
      const node = optionalText(
        raw.node ?? raw.nodeId, `targets[${index}].node`, 100)
      return {
        index,
        kind,
        title,
        ...description === undefined ? {} : { description },
        ...node === undefined ? {} : { node },
      }
    }
    if (kind === 'new_session') {
      if (raw.taskRef !== undefined) {
        fail('E_BAD_ARGS',
          `targets[${index}]：new_session 必须填写现有 taskId；taskRef 已不再支持`)
      }
      const label = requireText(raw.label, `targets[${index}].label`, LABEL_MAX)
      const brief = requireText(raw.brief, `targets[${index}].brief`, BRIEF_MAX)
      return {
        index,
        kind,
        taskId: requireText(raw.taskId, `targets[${index}].taskId`),
        label,
        brief,
      }
    }
    const taskId = requireText(raw.taskId, `targets[${index}].taskId`)
    const sessionId = requireText(raw.sessionId, `targets[${index}].sessionId`)
    const reason = requireText(raw.reason, `targets[${index}].reason`, REASON_MAX)
    const basis = raw.basis
    if (basis !== 'EXPLICIT' && basis !== 'STRONG') {
      fail('E_BAD_ARGS', `targets[${index}].basis 必须是 EXPLICIT 或 STRONG`)
    }
    const message = requireText(raw.message, `targets[${index}].message`, MESSAGE_MAX)
    const ownPolicy = parseBusyPolicy(raw.busyPolicy, `targets[${index}].busyPolicy`)
    return {
      index,
      kind,
      taskId,
      sessionId,
      reason,
      basis,
      message,
      busyPolicy: ownPolicy ?? busyPolicy,
    }
  })
  return normalized
}

function prunePlans(plans, now) {
  for (const [planId, plan] of plans) {
    if (plan.status !== 'EXECUTING' && now > plan.expiresAt) {
      plans.delete(planId)
    }
  }
}

function targetForEvent(target) {
  return { ...target }
}

async function writeEvent(ctx, sessionId, type, eventId, payload, options = {}) {
  const body = {
    sessionId,
    type,
    eventId,
    payload,
    ...(options.taskId === undefined ? {} : { taskId: options.taskId }),
    ...(options.assignmentId === undefined ? {} : { assignmentId: options.assignmentId }),
    ...(options.messageId === undefined ? {} : { messageId: options.messageId }),
    ...(options.source === undefined ? {} : { source: options.source }),
  }
  return request('POST', '/moss/web/events', body, options.signal)
}

function resolveTaskCwd(task) {
  const workspace = process.env[WORKSPACE_ENV]
  if (!workspace) {
    fail('E_NO_WORKSPACE', 'Host 没有 MOSS_WORKSPACE_PATH，不能为项目会话分配目录')
  }
  const workspaceRoot = resolve(workspace)
  const taskRoot = resolve(workspaceRoot, String(task.relativePath))
  if (taskRoot === workspaceRoot || !taskRoot.startsWith(workspaceRoot + sep)) {
    fail('E_BAD_TASK_PATH', '项目目录越出 Principal workspace')
  }
  return taskRoot
}

function errorCode(error, fallback) {
  return typeof error?.code === 'string' && error.code !== '' ? error.code : fallback
}

function errorMessage(error) {
  return error instanceof Error ? error.message : String(error)
}

async function runPool(items, concurrency, fn) {
  if (items.length === 0) return []
  const results = new Array(items.length)
  let cursor = 0
  const workers = Array.from(
    { length: Math.min(concurrency, items.length) },
    async () => {
      while (cursor < items.length) {
        const position = cursor
        cursor += 1
        results[position] = await fn(items[position], position)
      }
    },
  )
  await Promise.all(workers)
  return results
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
    || code === 'session/not-found-in-store'
    || code === 'SESSION_QUERY_SESSION_NOT_FOUND'
    || code === 'E_SESSION_NOT_FOUND'
    || code === 'SESSION_NOT_FOUND'
    || /session\/[^ ]*not[- ]?found|no such session|session not found|unknown session|会话不存在/i
      .test(message)
}

function dispatchTool(ctx, plans) {
  function prune(now = Date.now()) {
    prunePlans(plans, now)
  }

  async function plan(actor, args, signal) {
    const busyPolicy = parseBusyPolicy(args?.busyPolicy, 'busyPolicy') ?? 'skip'
    const concurrency = parseConcurrency(args?.concurrency)
    const targets = normalizeTargets(args?.targets, busyPolicy)

    const warnings = []
    for (const target of targets) {
      if (target.kind === 'new_session' && target.taskId !== undefined) {
        const params = new URLSearchParams({ actorSessionId: actor })
        let task
        try {
          task = await request(
            'GET',
            withQuery(`/moss/web/tasks/${encodeURIComponent(target.taskId)}`, params),
            undefined, signal)
        } catch (error) {
          if (error instanceof MossDispatchError) {
            if (error.statusCode === 404 || error.code === 'E_TASK_NOT_FOUND') {
              fail('E_TASK_NOT_FOUND',
                `目标[${target.index}]（new_session）：项目不存在。new_session 的 taskId 只能引用已存在的项目；若项目尚未创建，请先只提交 create_project 方案，确认创建后再发 new_session 方案`)
            }
            const failure = new MossDispatchError(
              error.code,
              `目标[${target.index}]（new_session）：${error.message}`)
            failure.statusCode = error.statusCode
            throw failure
          }
          throw error
        }
        if (task.archived === true) {
          fail('E_TASK_ARCHIVED',
            `目标[${target.index}]（new_session）：项目已归档: ${target.taskId}`)
        }
      } else if (target.kind === 'continue_session') {
        const params = new URLSearchParams({
          actorSessionId: actor,
          taskId: target.taskId,
        })
        let context
        try {
          context = await request(
            'GET',
            withQuery(
              `/moss/web/session/${encodeURIComponent(target.sessionId)}/dispatch-context`,
              params),
            undefined, signal)
        } catch (error) {
          if (error instanceof MossDispatchError) {
            const failure = new MossDispatchError(
              error.code,
              `目标[${target.index}]（continue_session）：${error.message}`)
            failure.statusCode = error.statusCode
            throw failure
          }
          throw error
        }
        if (context.archived === true) {
          fail('E_TASK_ARCHIVED',
            `目标[${target.index}]（continue_session）：目标项目已归档`)
        }
        if (context.status === 'ENDED' || context.resumable === false) {
          fail('E_SESSION_ENDED',
            `目标[${target.index}]（continue_session）：目标会话已结束`)
        }
        if (context.nodeId !== undefined && context.nodeId !== null
            && context.nodeId !== 'server' && context.canDispatch === false) {
          fail('E_NODE_UNAVAILABLE',
            `目标[${target.index}]（continue_session）：${localDispatchFailure(context)}`)
        }
        if (context.running === true) {
          warnings.push({
            index: target.index,
            code: 'E_SESSION_BUSY',
            will: target.busyPolicy,
            message: target.busyPolicy === 'skip' ? '正在运行，已跳过' : '正在运行，已排队',
          })
        }
      }
    }

    const now = Date.now()
    prune(now)
    const planId = `dp_${randomUUID()}`
    const expiresAt = new Date(now + PLAN_TTL_MS).toISOString()
    const expiresAtMillis = now + PLAN_TTL_MS
    const batchId = `db_${randomUUID()}`
    const confirmationTargets = targets.filter(target =>
      target.kind === 'create_project' || target.kind === 'new_session')
    const proposals = []
    for (const target of confirmationTargets) {
      const targetPayload = target.kind === 'create_project'
        ? {
            title: target.title,
            ...target.description === undefined ? {} : { description: target.description },
            ...target.node === undefined ? {} : { nodeId: target.node },
          }
        : { taskId: target.taskId, label: target.label, brief: target.brief }
      try {
        const proposal = await request('POST', '/moss/web/confirmations', {
          mainSessionId: actor,
          kind: target.kind,
          target: targetPayload,
          planId,
          batchId,
          targetIndex: target.index,
        }, signal)
        proposals.push(proposal)
      } catch (error) {
        if (error instanceof MossDispatchError) {
          const failure = new MossDispatchError(
            error.code,
            `目标[${target.index}]（${target.kind}）：${error.message}`)
          failure.statusCode = error.statusCode
          throw failure
        }
        throw error
      }
    }
    const requiresConfirmation = confirmationTargets.length > 0
    const proposalBytes = Buffer.byteLength(JSON.stringify({
      planId,
      batchId,
      targets: targets.map(targetForEvent),
      busyPolicy,
      concurrency,
      warnings,
      expiresAt,
      ...requiresConfirmation ? { proposals } : {},
    }), 'utf8')
    if (proposalBytes > EVENT_PAYLOAD_MAX_BYTES) {
      fail('E_BAD_ARGS',
        `方案内容过大（${proposalBytes} 字节），请缩短各目标的描述/说明或拆成多个方案（上限 ${EVENT_PAYLOAD_MAX_BYTES} 字节）`)
    }
    plans.set(planId, {
      planId,
      batchId,
      mainSessionId: actor,
      targets,
      busyPolicy,
      concurrency,
      createdAt: now,
      expiresAt: expiresAtMillis,
      status: 'OPEN',
      requiresConfirmation,
      proposals,
    })
    try {
      await writeEvent(ctx, actor, 'DISPATCH_PROPOSED',
        `evt_dispatch_prop_${planId}`, {
          planId,
          batchId,
          targets: targets.map(targetForEvent),
          busyPolicy,
          concurrency,
          warnings,
          expiresAt,
          ...requiresConfirmation ? { proposals } : {},
        }, { signal })
    } catch (error) {
      plans.delete(planId)
      throw error
    }
    return {
      planId,
      expiresAt,
      ...requiresConfirmation
        ? { requiresConfirmation: true, proposals }
        : {},
      targets,
      warnings,
      limits: {
        maxTargets: MAX_TARGETS,
        maxConcurrency: MAX_CONCURRENCY,
        planTtlSeconds: PLAN_TTL_MS / 1000,
      },
      busyPolicy,
      concurrency,
    }
  }

  async function executeTarget(actor, plan, target, refMap, results, signal) {
    const fill = result => {
      results[target.index] = result
      return result
    }
    const failed = (error, fallback) => fill({
      index: target.index,
      kind: target.kind,
      status: 'FAILED',
      errorCode: errorCode(error, fallback),
      errorMessage: errorMessage(error),
    })

    if (target.kind === 'create_project') {
      let task
      try {
        task = await request('POST', '/moss/web/tasks', {
          title: target.title,
          ...(target.description === undefined ? {} : { description: target.description }),
          ...(target.instructions === undefined ? {} : { instructions: target.instructions }),
          actorSessionId: actor,
          planId: plan.planId,
          batchId: plan.batchId,
          index: target.index,
        }, signal)
        if (typeof task.taskId !== 'string' || task.taskId === '') {
          fail('E_BAD_RESPONSE', '创建项目没有返回 taskId')
        }
      } catch (error) {
        return failed(error, 'E_DISPATCH_FAILED')
      }
      refMap.set(target.ref, task.taskId)
      return fill({
        index: target.index,
        kind: target.kind,
        status: 'CREATED',
        taskId: task.taskId,
        title: task.title ?? target.title,
      })
    }

    if (target.kind === 'new_session') {
      const childId = randomUUID()
      let touched = false
      const spawnFailed = () => bestEffort(
        ctx, `spawn-failed ${childId}`,
        () => request('POST', '/moss/web/task/spawn-failed', { sessionId: childId }, undefined))
      try {
        let taskId = target.taskId
        if (target.taskRef !== undefined) {
          taskId = refMap.get(target.taskRef)
          if (taskId === undefined) {
            fail('E_DEPENDENCY_FAILED', `依赖的项目创建失败: ${target.taskRef}`)
          }
        }
        const params = new URLSearchParams({ actorSessionId: actor })
        const task = await request(
          'GET',
          withQuery(`/moss/web/tasks/${encodeURIComponent(taskId)}`, params),
          undefined, signal)
        if (task.archived === true) {
          fail('E_TASK_ARCHIVED', '项目已归档，不能启动项目会话')
        }
        const cwd = resolveTaskCwd(task)
        let workspaceId
        try {
          const registry = typeof ctx.get === 'function'
            ? ctx.get('workspaceRegistry') : ctx.workspaceRegistry
          if (registry === undefined || typeof registry.create !== 'function') {
            fail('E_WORKSPACE_UNAVAILABLE', 'Host 没有 workspaceRegistry，不能登记项目工作区')
          }
          const workspace = await registry.create(cwd, String(task.title ?? ''))
          workspaceId = workspace?.id ?? workspace?.workspaceId
          if (typeof workspaceId !== 'string' || workspaceId === '') {
            fail('E_WORKSPACE_UNAVAILABLE', '项目工作区没有返回 id')
          }
        } catch (error) {
          if (error instanceof MossDispatchError) throw error
          fail('E_WORKSPACE_UNAVAILABLE',
            `项目工作区不可用: ${errorMessage(error)}`)
        }
        touched = true
        await request('POST', '/moss/web/task/reserve', {
          taskId,
          sessionId: childId,
          parentSessionId: actor,
          label: target.label,
          cwd,
        }, signal)
        const controller = typeof ctx.get === 'function'
          ? ctx.get('sessionController') : ctx.sessionController
        if (controller === undefined
            || typeof controller.create !== 'function'
            || typeof controller.prompt !== 'function') {
          fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能创建根会话')
        }
        let created
        try {
          created = await controller.create({ workspaceId, sessionId: childId })
        } catch (error) {
          if (signal?.aborted) fail('E_CANCELLED', 'Moss 派发工具调用已取消')
          fail('E_SPAWN_FAILED', `项目会话创建失败: ${errorMessage(error)}`)
        }
        const rootId = created?.sessionId
        if (typeof rootId !== 'string' || rootId === '') {
          fail('E_SPAWN_FAILED', '项目会话创建后没有返回 sessionId')
        }
        if (rootId !== childId) {
          fail('E_SPAWN_ID_MISMATCH',
            `项目会话 id 与预留不一致: 预留 ${childId}，实际 ${rootId}`)
        }
        const requestId = randomUUID()
        const messageId = messageIdFor('msg')
        const { assignmentId, created: assignmentCreated } = await beginAssignment({
          request: (method, path, body, requestSignal) =>
            request(method, path, body, requestSignal),
          actorSessionId: actor,
          targetSessionId: childId,
          requestId,
          mode: 'spawn',
          title: codePointSlice(target.label, 200),
          messageId,
          signal,
        })
        if (!assignmentCreated) {
          await bestEffort(ctx, `spawned ${childId}`,
            () => request('POST', '/moss/web/task/spawned', {
              taskId, sessionId: childId,
            }, undefined))
          return fill({
            index: target.index,
            kind: target.kind,
            status: 'CREATED',
            taskId,
            sessionId: childId,
            label: target.label,
            requestId,
            duplicate: true,
          })
        }
        const envelope = assignmentEnvelope({
          assignmentId,
          requestId,
          messageId,
          brief: target.brief,
          fromSessionId: actor,
          toSessionId: childId,
        })
        const registry = typeof ctx.get === 'function'
          ? ctx.get('mossMainDispatch') : ctx.mossMainDispatch
        if (registry === undefined || typeof registry.register !== 'function') {
          ctx.logger?.warn?.(
            'moss-main-dispatch: mossMainDispatch missing; dispatched session will not report back')
        } else {
          registry.register({
            sessionId: childId,
            requestId,
            assignmentId,
            messageId,
            mainSessionId: actor,
            tool: 'session_dispatch',
            taskId,
            taskTitle: task.title,
            label: target.label,
            planId: plan.planId,
            batchId: plan.batchId,
          })
        }
        try {
          await controller.prompt({
            sessionId: childId,
            requestId,
            mode: 'queue',
            content: promptContent(
              legacyAssignmentText(`新建项目会话 ${target.label}`, target.brief), envelope),
          }, signal)
        } catch (error) {
          await failAssignment({
            request: (method, path, body, requestSignal) =>
              request(method, path, body, requestSignal),
            assignmentId,
            failureCode: 'delivery-failed',
          })
          registry?.cancel?.(childId, requestId)
          if (signal?.aborted) fail('E_CANCELLED', 'Moss 派发工具调用已取消')
          fail('E_SPAWN_PROMPT_FAILED',
            `项目会话已创建但首条说明投递失败: ${errorMessage(error)}`)
        }
        await ackAssignment({
          request: (method, path, body, requestSignal) =>
            request(method, path, body, requestSignal),
          assignmentId,
          signal,
        }).catch(error => {
          ctx.logger?.warn?.(
            `moss-main-dispatch: ack assignment ${assignmentId} failed: ${error?.message ?? error}`)
        })
        await bestEffort(ctx, `spawned ${childId}`,
          () => request('POST', '/moss/web/task/spawned', {
            taskId, sessionId: childId,
          }, undefined))
        await bestEffort(ctx, `SPAWN_APPROVED ${childId}`, () => writeEvent(
          ctx, actor, 'SPAWN_APPROVED',
          `evt_dispatch_spawn_${plan.planId}_${target.index}`, {
            label: target.label,
            childId,
            outcome: 'plan',
            planId: plan.planId,
            batchId: plan.batchId,
            taskId,
            index: target.index,
          }, { taskId }))
        return fill({
          index: target.index,
          kind: target.kind,
          status: 'CREATED',
          taskId,
          sessionId: childId,
          label: target.label,
          requestId,
        })
      } catch (error) {
        if (touched) await spawnFailed()
        return failed(error, 'E_DISPATCH_FAILED')
      }
    }

    // continue_session
    const busyPolicy = target.busyPolicy
    try {
      const params = new URLSearchParams({ actorSessionId: actor, taskId: target.taskId })
      const context = await request(
        'GET',
        withQuery(
          `/moss/web/session/${encodeURIComponent(target.sessionId)}/dispatch-context`,
          params),
        undefined, signal)
      if (context.archived === true) {
        fail('E_TASK_ARCHIVED', '目标项目已归档，先恢复再发')
      }
      if (context.status === 'ENDED' || context.resumable === false) {
        fail('E_SESSION_ENDED', '目标会话已结束，不能接续')
      }
      if (context.running === true && busyPolicy === 'skip') {
        return fill({
          index: target.index,
          kind: target.kind,
          status: 'SKIPPED_BUSY',
          taskId: context.taskId ?? target.taskId,
          sessionId: target.sessionId,
          label: context.label,
        })
      }
      const requestId = randomUUID()
      const messageId = messageIdFor('msg')
      const text = legacyAssignmentText(target.reason, target.message)
      const assignmentTitle = codePointSlice(
        typeof context.label === 'string' && context.label !== ''
          ? context.label : `接续 ${target.sessionId}`, 200)
      if (context.nodeId !== undefined && context.nodeId !== null
          && context.nodeId !== 'server') {
        if (context.canDispatch === false) {
          fail('E_NODE_UNAVAILABLE', localDispatchFailure(context))
        }
        const result = await request('POST', '/moss/web/assignments/local-dispatch', {
          actorSessionId: actor,
          targetSessionId: target.sessionId,
          requestId,
          messageId,
          mode: 'continue',
          title: assignmentTitle,
          brief: target.message,
          basis: target.basis,
          reason: target.reason,
          queued: context.running === true && busyPolicy === 'queue',
          messagePreview: codePointSlice(target.message, 200),
          planId: plan.planId,
          batchId: plan.batchId,
          index: target.index,
          envelope: {
            schema: 'moss.agent.v1',
            kind: 'ASSIGNMENT',
            parts: [{ type: 'text', text }],
          },
        }, signal)
        return fill({
          index: target.index,
          kind: target.kind,
          status: result?.accepted === true ? 'SENT' : (result?.nodeError === 'E_NODE_TIMEOUT' || result?.nodeError === 'E_NODE_DISPATCH_TIMEOUT' ? 'DISPATCHING' : 'FAILED'),
          taskId: context.taskId ?? target.taskId,
          sessionId: target.sessionId,
          label: context.label,
          requestId,
          nodeId: context.nodeId,
          accepted: result?.accepted === true,
          ...(result?.accepted === true ? {} : { nodeError: localDispatchFailure(context, result?.nodeError) }),
          queued: context.running === true && busyPolicy === 'queue',
        })
      }
      const controller = typeof ctx.get === 'function'
        ? ctx.get('sessionController') : ctx.sessionController
      if (controller === undefined || typeof controller.prompt !== 'function') {
        fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能接续项目会话')
      }
      const { assignmentId, created: assignmentCreated } = await beginAssignment({
        request: (method, path, body, requestSignal) =>
          request(method, path, body, requestSignal),
        actorSessionId: actor,
        targetSessionId: target.sessionId,
        requestId,
        mode: 'continue',
        title: assignmentTitle,
        messageId,
        basis: target.basis,
        reason: target.reason,
        queued: context.running === true && busyPolicy === 'queue',
        messagePreview: codePointSlice(target.message, 200),
        planId: plan.planId,
        batchId: plan.batchId,
        index: target.index,
        signal,
      })
      if (!assignmentCreated) {
        return fill({
          index: target.index,
          kind: target.kind,
          status: 'SENT',
          taskId: context.taskId ?? target.taskId,
          sessionId: target.sessionId,
          label: context.label,
          requestId,
          duplicate: true,
          queued: context.running === true && busyPolicy === 'queue',
        })
      }
      const envelope = assignmentEnvelope({
        assignmentId,
        requestId,
        messageId,
        brief: text,
        fromSessionId: actor,
        toSessionId: target.sessionId,
      })
      const registry = typeof ctx.get === 'function'
        ? ctx.get('mossMainDispatch') : ctx.mossMainDispatch
      if (registry === undefined || typeof registry.register !== 'function') {
        ctx.logger?.warn?.(
          'moss-main-dispatch: mossMainDispatch missing; dispatched continuation will not report back')
      } else {
        registry.register({
          sessionId: target.sessionId,
          requestId,
          assignmentId,
          messageId,
          mainSessionId: actor,
          tool: 'session_dispatch',
          taskId: context.taskId ?? target.taskId,
          taskTitle: context.taskTitle,
          label: context.label,
          reason: target.reason,
          basis: target.basis,
          planId: plan.planId,
          batchId: plan.batchId,
        })
      }
      try {
        await controller.prompt({
          sessionId: target.sessionId,
          requestId,
          mode: 'queue',
          content: promptContent(text, envelope),
        }, signal)
      } catch (error) {
        await failAssignment({
          request: (method, path, body, requestSignal) =>
            request(method, path, body, requestSignal),
          assignmentId,
          failureCode: 'delivery-failed',
        })
        registry?.cancel?.(target.sessionId, requestId)
        if (signal?.aborted) fail('E_CANCELLED', 'Moss 派发工具调用已取消')
        if (isMissingSessionError(error)) {
          await bestEffort(ctx, `mark unresumable ${target.sessionId}`, () =>
            request('POST',
              `/moss/web/session/${encodeURIComponent(target.sessionId)}/unresumable`,
              {
                actorSessionId: actor,
                taskId: context.taskId ?? target.taskId,
                reason: 'history-unavailable',
              }, undefined))
          fail('E_SESSION_ENDED', '目标会话历史已不可恢复，不能接续')
        }
        fail('E_MESSAGE_FAILED', `消息投递失败: ${errorMessage(error)}`)
      }
      const queued = context.running === true && busyPolicy === 'queue'
      await ackAssignment({
        request: (method, path, body, requestSignal) =>
          request(method, path, body, requestSignal),
        assignmentId,
        signal,
      }).catch(error => {
        ctx.logger?.warn?.(
          `moss-main-dispatch: ack assignment ${assignmentId} failed: ${error?.message ?? error}`)
      })
      await bestEffort(ctx, `SESSION_CONTINUED ${target.sessionId}`, () =>
        writeEvent(ctx, target.sessionId, 'SESSION_CONTINUED',
          `evt_dispatch_${requestId}`, {
            source: 'MAIN',
            actorSessionId: actor,
            targetTaskId: context.taskId ?? target.taskId,
            targetSessionId: target.sessionId,
            requestId,
            assignmentId,
            messageId,
            basis: target.basis,
            queued,
            reason: target.reason,
            messagePreview: codePointSlice(target.message, 200),
            planId: plan.planId,
            batchId: plan.batchId,
            index: target.index,
          }, {
            taskId: context.taskId ?? target.taskId,
            assignmentId,
            messageId,
            source: 'MAIN_ASSIGNMENT',
          }))
      return fill({
        index: target.index,
        kind: target.kind,
        status: queued ? 'QUEUED' : 'SENT',
        taskId: context.taskId ?? target.taskId,
        sessionId: target.sessionId,
        label: context.label,
        requestId,
        queued,
      })
    } catch (error) {
      return failed(error, 'E_DISPATCH_FAILED')
    }
  }

  async function execute(actor, args, signal) {
    const planId = typeof args?.planId === 'string' ? args.planId.trim() : ''
    if (planId === '') {
      fail('E_BAD_ARGS', 'execute 需要 planId')
    }
    const now = Date.now()
    prune(now)
    const plan = plans.get(planId)
    if (plan === undefined) {
      if (planId.startsWith('dp_')) {
        fail('E_DISPATCH_PLAN_EXPIRED', '派发方案不存在或已过期，请重新生成方案')
      }
      fail('E_DISPATCH_PLAN_NOT_FOUND', '派发方案不存在')
    }
    if (plan.mainSessionId !== actor) {
      fail('E_DISPATCH_PLAN_NOT_FOUND', '派发方案不属于当前主会话')
    }
    if (now > plan.expiresAt) {
      plans.delete(planId)
      fail('E_DISPATCH_PLAN_EXPIRED', '派发方案已过期，请重新生成方案')
    }
    if (plan.status !== 'OPEN') {
      fail('E_DISPATCH_PLAN_USED', '派发方案已执行或正在执行')
    }
    if (plan.requiresConfirmation === true
        || plan.targets.some(target => target.kind !== 'continue_session')) {
      fail('E_CONFIRMATION_REQUIRED',
        '包含新建项目或新建会话的派发方案必须由用户在确认卡片中确认；请按卡片确认后由执行器处理。')
    }
    plan.status = 'EXECUTING'
    const results = new Array(plan.targets.length)
    const refMap = new Map()
    try {
      const projects = plan.targets.filter(target => target.kind === 'create_project')
      await runPool(projects, plan.concurrency, target =>
        executeTarget(actor, plan, target, refMap, results, signal))
      const others = plan.targets.filter(target => target.kind !== 'create_project')
      await runPool(others, plan.concurrency, target =>
        executeTarget(actor, plan, target, refMap, results, signal))
    } finally {
      plan.status = 'USED'
    }
    const ordered = plan.targets.map(target => results[target.index])
    const summary = {
      successCount: ordered.filter(result =>
        result?.status === 'CREATED' || result?.status === 'SENT' || result?.status === 'QUEUED')
        .length,
      failureCount: ordered.filter(result => result?.status === 'FAILED').length,
      skippedCount: ordered.filter(result => result?.status === 'SKIPPED_BUSY').length,
    }
    await bestEffort(ctx, `DISPATCH_EXECUTED ${planId}`, () =>
      writeEvent(ctx, actor, 'DISPATCH_EXECUTED', `evt_dispatch_exec_${planId}`, {
        planId,
        batchId: plan.batchId,
        targets: plan.targets.map(targetForEvent),
        results: ordered,
        successCount: summary.successCount,
        failureCount: summary.failureCount,
        skippedCount: summary.skippedCount,
      }))
    return { planId, results: ordered, summary }
  }

  return {
    name: 'session_dispatch',
    description: `主会话方案级派发：创建项目请直接调用 task_create，创建项目会话请直接调用 session_spawn（工具调用期间弹出确认卡片并等待用户确认，成功或失败本轮继续）。仅在需要批量/并行接续已有会话时用 action:"plan"（targets 用 continue_session，busyPolicy、concurrency），不发送；纯 continue_session 方案在用户明确确认后才 action:"execute" 按 planId 整批执行；requiresConfirmation:true 时直接以说明结束本轮。不要调用 ask_user_question 确认方案。create_project/new_session 目标已由 task_create/session_spawn 替代，不要在新方案中使用。目标最多 ${MAX_TARGETS} 个，并发 1–${MAX_CONCURRENCY}，忙碌目标按 busyPolicy skip/queue。单条强关联接续仍用 session_continue。`,
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        action: { type: 'string', enum: ['plan', 'execute'] },
        planId: { type: 'string', description: 'execute 必填：plan 返回的 planId' },
        concurrency: {
          type: 'integer',
          description: `并行上限 1–${MAX_CONCURRENCY}，默认 ${DEFAULT_CONCURRENCY}`,
        },
        busyPolicy: {
          type: 'string',
          enum: ['skip', 'queue'],
          description: '目标会话运行中时：skip 跳过（默认）或 queue 排队',
        },
        targets: {
          type: 'array',
          description: `plan 必填：1–${MAX_TARGETS} 个目标`,
          items: {
            type: 'object',
            properties: {
              kind: {
                type: 'string',
                enum: ['create_project', 'new_session', 'continue_session'],
              },
              title: { type: 'string', description: 'create_project 必填：项目名称' },
              description: { type: 'string', description: 'create_project 可选：项目描述（≤8000 字符）' },
              node: {
                type: 'string',
                description: 'create_project 可选运行节点（节点 id 或名称；缺省按默认节点偏好/服务器）',
              },
              taskId: { type: 'string', description: 'new_session / continue_session 必填：现有项目 id' },
              label: { type: 'string', description: 'new_session 可选：会话标题' },
              brief: { type: 'string', description: 'new_session / continue_session 必填：本次任务内容（≤4000 字）；create_project 不接受 brief' },
              sessionId: { type: 'string' },
              reason: { type: 'string' },
              basis: { type: 'string', enum: ['EXPLICIT', 'STRONG'] },
              message: { type: 'string' },
              busyPolicy: { type: 'string', enum: ['skip', 'queue'] },
            },
            required: ['kind'],
          },
        },
      },
      required: ['action'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const actor = actorOf(exec)
      if (args?.action === 'plan') {
        return plan(actor, args, exec.signal)
      }
      if (args?.action === 'execute') {
        return execute(actor, args, exec.signal)
      }
      fail('E_BAD_ARGS', 'action 必须是 plan 或 execute')
    },
  }
}

export function apply(ctx) {
  // plan 草稿绑定插件实例生命周期：Host 重启即失效，不引入第二套持久化。
  const plans = new Map()
  ctx.effect(() => ctx.tools.register(dispatchTool(ctx, plans)))
  ctx.effect(() => () => plans.clear())
}
