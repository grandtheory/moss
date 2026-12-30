// Host 插件：认领并执行服务端确认方案（create_project / new_session）。
// 凭证只由浏览器向 Portal 获取；Host 只拿执行 claimToken，不接触 confirmToken。
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'
import {
  ackAssignment,
  beginAssignment,
  failAssignment,
  fetchAssignmentByRequestId,
} from './moss-assignment-client.mjs'
import { assignmentEnvelope, legacyAssignmentText, messageIdFor, promptContent } from './moss-envelope.mjs'

export const name = 'moss-confirmations'
export const inject = ['sessionController', 'workspaceRegistry']

const controlUrl = () => (process.env.MOSS_WEB_CONTROL_URL || '').replace(/\/+$/u, '')
const controlToken = () => process.env.MOSS_WEB_CONTROL_TOKEN || ''
const runtimeId = () => process.env.MOSS_RUNTIME_ID ?? `runtime-${process.pid}`

function configured() {
  return Boolean(controlUrl() && controlToken())
}

async function withTimeout(promise, ms, message) {
  let timer = null
  try {
    return await Promise.race([
      promise,
      new Promise((_, reject) => {
        timer = setTimeout(() => reject(Object.assign(new Error(message), {
          code: 'E_CONFIRMATION_TIMEOUT',
        })), ms)
        if (typeof timer.unref === 'function') timer.unref()
      }),
    ])
  } finally {
    if (timer !== null) clearTimeout(timer)
  }
}

async function request(method, path, body, timeoutMs = 60_000) {
  let response
  try {
    response = await fetch(`${controlUrl()}${path}`, {
      method,
      headers: {
        Authorization: `Bearer ${controlToken()}`,
        'Content-Type': 'application/json',
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    })
  } catch (failure) {
    const timeout = failure?.name === 'TimeoutError' || failure?.name === 'AbortError'
      || /timeout|aborted/iu.test(String(failure?.message ?? ''))
    throw Object.assign(
      new Error(timeout ? 'Control 响应超时，结果未知' : 'Control 连接失败，结果未知'),
      { code: timeout ? 'E_CONFIRMATION_TIMEOUT' : 'E_CONFIRMATION_UNKNOWN' },
    )
  }
  if (response.status === 204) return null
  let parsed = null
  try { parsed = await response.json() } catch { parsed = null }
  if (!response.ok) {
    const error = new Error(parsed?.message || parsed?.error || `E_CONFIRMATION_${response.status}`)
    error.code = parsed?.error ?? 'E_CONTROL'
    error.statusCode = response.status
    throw error
  }
  return parsed
}

export function apply(ctx) {
  if (!configured()) {
    ctx.logger?.warn?.('moss-confirmations: Control URL/token missing; executor disabled')
    return
  }
  let stopped = false
  let mainSessionId = null
  let timer = null
  const controller = () => (typeof ctx.get === 'function'
    ? ctx.get('sessionController') : ctx.sessionController)
  const workspaceRegistry = () => (typeof ctx.get === 'function'
    ? ctx.get('workspaceRegistry') : ctx.workspaceRegistry)

  const sleep = (ms) => new Promise(resolve => {
    if (stopped) return resolve()
    timer = setTimeout(() => { timer = null; resolve() }, ms)
    if (typeof timer.unref === 'function') timer.unref()
  })

  async function ensureMain() {
    if (mainSessionId) return mainSessionId
    try {
      const main = await request('GET', '/moss/web/session/main')
      if (typeof main?.sessionId === 'string' && main.sessionId !== '') {
        mainSessionId = main.sessionId
      }
    } catch { /* retry */ }
    return mainSessionId
  }

  async function finish(proposalId, claimToken, ok, result, error) {
    try {
      await request(
        'POST',
        `/moss/web/confirmations/${encodeURIComponent(proposalId)}/execution-result`,
        ok
          ? { claimToken, status: 'CONFIRMED', result }
          : {
              claimToken,
              status: 'FAILED',
              errorCode: typeof error?.code === 'string' && error.code !== ''
                ? error.code
                : (error?.name === 'TimeoutError' || error?.name === 'AbortError'
                  ? 'E_CONFIRMATION_TIMEOUT' : 'E_CONFIRMATION_FAILED'),
              errorMessage: error?.message ?? '执行确认方案失败',
              ...(result === undefined ? {} : { result }),
            },
      )
    } catch (failure) {
      ctx.logger?.warn?.(
        `moss-confirmations: result ${proposalId} failed: ${failure?.message ?? failure}`)
    }
  }

  async function executeCreateProject(claim) {
    const { proposal, target, claimToken } = claim
    const task = await request('POST', '/moss/web/tasks', {
      confirmationClaim: { proposalId: proposal.proposalId, claimToken },
      title: target.title,
      description: target.description,
      planId: proposal.planId,
      batchId: proposal.batchId,
      index: proposal.targetIndex,
    })
    if (typeof task?.taskId !== 'string' || task.taskId === '') {
      throw Object.assign(new Error('创建项目没有返回 taskId'), { code: 'E_BAD_RESPONSE' })
    }
    return {
      taskId: task.taskId,
      projectDir: task.projectDir ?? target.projectDir ?? null,
      nodeId: task.nodeId ?? target.nodeId ?? 'server',
      message: '已创建项目',
    }
  }

  async function executeLocalNewSession(claim, mainId, task, taskId, label, brief) {
    const sessionId = claim.target.proposedSessionId
      ?? claim.proposal.proposedSessionId ?? `s_${randomUUID()}`
    const ensured = await request(
      'POST',
      `/moss/web/tasks/${encodeURIComponent(taskId)}/local-sessions`,
      { sessionId, title: label })
    const actualSessionId = ensured?.sessionId ?? sessionId
    const requestId = claim.target.requestId
      ?? claim.proposal.requestId ?? randomUUID()
    const messageId = claim.target.messageId
      ?? claim.proposal.messageId ?? messageIdFor('msg')
    const dispatched = await request('POST', '/moss/web/assignments/local-dispatch', {
      actorSessionId: mainId,
      targetSessionId: actualSessionId,
      requestId,
      messageId,
      mode: 'spawn',
      title: label,
      brief,
      createSession: false,
      envelope: {
        schema: 'moss.agent.v1',
        kind: 'ASSIGNMENT',
        parts: [{ type: 'text', text: legacyAssignmentText(`新建项目会话 ${label}`, brief) }],
      },
    })
    if (dispatched?.accepted !== true) {
      const error = new Error(dispatched?.nodeError || '本地节点未接受派发')
      error.code = dispatched?.nodeError || 'E_NODE_DISPATCH_TIMEOUT'
      throw error
    }
    return {
      taskId,
      sessionId: actualSessionId,
      assignmentId: dispatched?.assignment?.assignmentId ?? null,
      projectDir: task.projectDir ?? claim.target.projectDir ?? null,
      nodeId: task.nodeId ?? claim.target.nodeId ?? null,
      message: '已创建并派发本地会话',
    }
  }

  async function executeServerNewSession(claim, mainId, task, taskId, label, brief) {
    const workspace = process.env.MOSS_WORKSPACE_PATH
    if (!workspace) {
      throw Object.assign(new Error('Host 缺少 MOSS_WORKSPACE_PATH'), {
        code: 'E_WORKSPACE_UNAVAILABLE',
      })
    }
    const cwd = join(workspace, String(task.relativePath ?? ''))
    const registry = workspaceRegistry()
    if (!registry || typeof registry.create !== 'function') {
      throw Object.assign(new Error('workspaceRegistry 不可用'), {
        code: 'E_WORKSPACE_UNAVAILABLE',
      })
    }
    const workspaceEntity = await registry.create(cwd, String(task.title ?? ''))
    const workspaceId = workspaceEntity?.id ?? workspaceEntity?.workspaceId
    if (typeof workspaceId !== 'string' || workspaceId === '') {
      throw Object.assign(new Error('项目工作区没有返回 id'), { code: 'E_WORKSPACE_UNAVAILABLE' })
    }
    const sessionId = claim.target.proposedSessionId
      ?? claim.proposal.proposedSessionId ?? `s_${randomUUID()}`
    const ctrl = controller()
    if (!ctrl || typeof ctrl.create !== 'function' || typeof ctrl.prompt !== 'function') {
      throw Object.assign(new Error('sessionController 不可用'), { code: 'E_NO_SESSION_CONTROLLER' })
    }
    const requestId = claim.target.requestId
      ?? claim.proposal.requestId ?? randomUUID()
    const messageId = claim.target.messageId
      ?? claim.proposal.messageId ?? messageIdFor('msg')
    await request('POST', '/moss/web/task/reserve', {
      taskId,
      sessionId,
      parentSessionId: mainId,
      label,
      cwd,
    })
    let assignmentId = null
    let ownsAssignment = false
    let freshAttempt = false
    let promptPhase = false
    const ctlRequest = (method, path, body, signal) => request(method, path, body, 10000)
    try {
      const existingBefore = await fetchAssignmentByRequestId({
        request: ctlRequest,
        requestId,
      })
      if (existingBefore === undefined) {
        freshAttempt = true
        try {
          const created = await withTimeout(
            ctrl.create({ workspaceId, sessionId }), 60_000, '创建项目会话超时',
          )
          if (created?.sessionId !== sessionId) {
            throw Object.assign(new Error('项目会话 id 不一致'), { code: 'E_SPAWN_ID_MISMATCH' })
          }
        } catch (error) {
          const message = error?.message ?? String(error)
          const code = String(error?.code ?? '')
          const alreadyExists = /already exists|already created|already present|已存在|重复创建/u.test(message)
            || /exists|duplicate/iu.test(code)
          if (!alreadyExists) {
            const nextCode = code === 'E_CONFIRMATION_TIMEOUT' || code === 'E_SPAWN_ID_MISMATCH'
              ? code : 'E_SESSION_CREATE_FAILED'
            throw Object.assign(new Error(message || '创建项目会话失败'), { code: nextCode })
          }
        }
        const begun = await beginAssignment({
          request: ctlRequest,
          actorSessionId: mainId,
          targetSessionId: sessionId,
          requestId,
          mode: 'spawn',
          title: label,
          messageId,
        })
        assignmentId = begun?.assignmentId ?? null
        ownsAssignment = begun?.created !== false
      } else {
        // 已有 Assignment 说明此前 ctrl.create 已成功；跳过 create（避免 DSH mint 新会话）。
        assignmentId = existingBefore.assignmentId
      }
      if (!assignmentId) {
        throw Object.assign(new Error('缺少 Assignment id'), { code: 'E_ASSIGNMENT_INVALID' })
      }
      const existing = existingBefore ?? await fetchAssignmentByRequestId({
        request: ctlRequest,
        requestId,
      })
      if (existing?.stage === 'CANCELLED') {
        throw Object.assign(new Error('已有 Assignment 已取消，请重新确认'), {
          code: 'E_ASSIGNMENT_CANCELLED',
        })
      }
      const detail = await request(
        'GET', `/moss/web/assignments/${encodeURIComponent(assignmentId)}`, undefined, 10000,
      )
      const delivery = Array.isArray(detail?.deliveries) ? detail.deliveries[0] : null
      if (delivery?.ackedAt) {
        return {
          taskId,
          sessionId,
          assignmentId,
          projectDir: null,
          nodeId: 'server',
          message: '已创建并派发会话',
        }
      }
      if (!delivery?.dispatchedAt) {
        await request('POST', `/moss/web/assignments/${encodeURIComponent(assignmentId)}/delivery`, {
          action: 'dispatched',
          nodeId: 'server',
          leaseExpiresAt: new Date(Date.now() + 5 * 60 * 1000).toISOString(),
        }, 10000)
      }
      promptPhase = true
      const envelope = assignmentEnvelope({
        assignmentId,
        requestId,
        messageId,
        brief,
        fromSessionId: mainId,
        toSessionId: sessionId,
        nodeId: 'server',
      })
      await withTimeout(ctrl.prompt({
        sessionId,
        requestId,
        mode: 'queue',
        content: promptContent(legacyAssignmentText(`新建项目会话 ${label}`, brief), envelope),
      }, new AbortController().signal), 120_000, '发送任务超时')
      await ackAssignment({
        request: ctlRequest,
        assignmentId,
      }).catch(() => {})
    } catch (error) {
      const promptTimeout = promptPhase && error?.code === 'E_CONFIRMATION_TIMEOUT'
      // 只清理本次调用新建的 Assignment，或已确认此前不存在 Assignment 的新尝试
      // 留下的预留会话；恢复已有 Assignment 或查询自身失败时，上一轮任务可能仍在
      // 执行，绝不能取消或结束会话。
      const freshReserved = freshAttempt && assignmentId === null
      if (!promptTimeout && (ownsAssignment || freshReserved)) {
        if (ownsAssignment) {
          await failAssignment({
            request: ctlRequest,
            assignmentId,
            failureCode: 'delivery-failed',
          }).catch(() => {})
        }
        await request('POST', '/moss/web/task/spawn-failed', { sessionId }).catch(() => {})
        // 本次创建的 Assignment/Session 已被清理，重试必须换一套派发与
        // 会话标识；否则服务端会按旧 requestId 命中刚取消的 Assignment。
        if (error && typeof error === 'object') {
          if (error.code !== 'E_SPAWN_ID_MISMATCH') {
            error.code = 'E_ASSIGNMENT_CANCELLED'
          }
        } else {
          error = Object.assign(new Error(String(error)), {
            code: 'E_ASSIGNMENT_CANCELLED',
          })
        }
      }
      throw error
    }
    return {
      taskId,
      sessionId,
      assignmentId,
      projectDir: null,
      nodeId: 'server',
      message: '已创建并派发会话',
    }
  }

  async function executeNewSession(claim, mainId) {
    const taskId = claim.target.taskId
    if (typeof taskId !== 'string' || taskId === '') {
      throw Object.assign(new Error('缺少目标项目 taskId'), { code: 'E_TASK_NOT_FOUND' })
    }
    const label = claim.target.label ?? claim.proposal.label ?? '新会话'
    const brief = claim.target.brief
    if (typeof brief !== 'string' || brief.trim() === '') {
      throw Object.assign(new Error('本次任务不能为空'), { code: 'E_BRIEF_REQUIRED' })
    }
    const task = await request('GET', `/moss/web/tasks/${encodeURIComponent(taskId)}`)
    if (task?.archived === true) {
      throw Object.assign(new Error('项目已归档'), { code: 'E_TASK_ARCHIVED' })
    }
    if (task?.nodeId !== undefined && task.nodeId !== null && task.nodeId !== 'server') {
      return executeLocalNewSession(claim, mainId, task, taskId, label, brief.trim())
    }
    return executeServerNewSession(claim, mainId, task, taskId, label, brief.trim())
  }

  async function handleClaim(claim) {
    const proposal = claim?.proposal
    const proposalId = proposal?.proposalId ?? claim?.proposalId
    const claimToken = claim?.claimToken ?? claim?.claimId
    if (!proposalId || !claimToken) return
    const mainId = await ensureMain()
    if (!mainId) return
    let renewTimer = null
    try {
      renewTimer = setInterval(() => {
        void request(
          'POST',
          `/moss/web/confirmations/${encodeURIComponent(proposalId)}/execution-renew`,
          { claimToken },
          5000,
        ).catch(() => {})
      }, 20_000)
      if (typeof renewTimer.unref === 'function') renewTimer.unref()
      const result = proposal.kind === 'create_project'
        ? await executeCreateProject(claim)
        : await executeNewSession(claim, mainId)
      await finish(proposalId, claimToken, true, result)
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-confirmations: proposal ${proposalId} failed: ${error?.code ?? error?.message ?? error}`)
      await finish(proposalId, claimToken, false, undefined, error)
    } finally {
      if (renewTimer) clearInterval(renewTimer)
    }
  }

  async function loop() {
    const initial = Number(process.env.MOSS_CONFIRMATIONS_INITIAL_DELAY_MS ?? 1000)
    if (initial > 0) await sleep(initial)
    let failures = 0
    while (!stopped) {
      try {
        const mainId = await ensureMain()
        if (!mainId) {
          await sleep(2000)
          continue
        }
        const query = new URLSearchParams({
          mainSessionId: mainId, runtimeId: runtimeId(), waitMs: '25000',
        })
        const claim = await request(
          'GET', `/moss/web/confirmations/executions/next?${query.toString()}`,
          undefined, 32000)
        failures = 0
        if (claim) await handleClaim(claim)
      } catch (error) {
        failures += 1
        await sleep(Math.min(10_000, 1000 * 2 ** Math.min(3, failures)))
      }
    }
  }

  ctx.effect(() => () => {
    stopped = true
    if (timer) clearTimeout(timer)
    timer = null
  })
  void loop()
}
