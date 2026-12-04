/**
 * Moss runtime plugin: the Host half of one Principal's Agent Runtime.
 *
 * P1 only binds the Host to its Control: report ready/stopped and observe
 * session/agent lifecycle. Turn authorization, Session ledger adoption and
 * tool guard calls land in P2/P3. Nothing here replaces a DSH controller.
 */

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
    throw new Error(`${path}: ${response.status}`)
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

/** P1 binds the Principal workspace; other services are added in P2/P3. */
export const inject = ['workspaceRegistry']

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

  // Workspace 由 Moss provision；这里只把它登记进 DSH 的标准 registry，
  // 不替换 workspace-controller。重复启动时已存在就跳过。
  const workspacePath = process.env.MOSS_WORKSPACE_PATH
  if (workspacePath !== undefined && workspacePath !== '') {
    void ctx.workspaceRegistry.create(workspacePath)
      .then(workspace => ctx.logger.info(
        `moss-runtime-plugin: workspace ${workspace?.id ?? workspacePath}`))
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
    const adoption = post('/moss/web/session/created', { sessionId: session.id })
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
      try {
        await post('/moss/web/session/created', { sessionId: session.id })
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

  ctx.on('session/event', (session, event) => {
    if (event.type !== 'turn/end') return
    // 子 agent 的 turn/end 不是 root 轮次，不能用来结束 root 的审计行。
    if (isSubagentSession(session)) return
    void post('/moss/web/turn/ended', {
      sessionId: session.id,
      turn: event.data.turn,
      status: event.data.reason?.kind ?? 'unknown',
    }).catch(error => ctx.logger.warn(
      `moss-runtime-plugin: turn end ${session.id}#${event.data.turn} failed: ${error.message ?? error}`))
  })

  ctx.effect(() => () => {
    void post('/moss/web/runtime/stopped', runtime)
      .catch(() => {})
  })
}
