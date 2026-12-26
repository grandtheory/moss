/**
 * Moss role tools: hide tools a session role must not see.
 *
 * 主会话（MAIN Session）管理项目、派项目会话、读全局待处理、操作 Goal；
 * 项目会话（WORKER Session）只做项目里的活，并用 result_submit 收口；
 * 子代理（SUBAGENT，agentPreset=moss-subagent）只有干活工具。
 * 归属事实在 Moss Session ledger；工具面第一帧先用 session 形状预分类，
 * 只有 cwd 缺失/不在 workspace 内的会话才在 pre-step 问 Control。
 *
 * 可见性用 DSH 公开的 per-agent `agent.ctx.tools.restrict({deny})`。
 * DSH 在 agent/pre-step 之前就解析工具集并组装 system prompt，所以限制必须在
 * agent/created 完成，不能等 pre-step。
 *
 * 第一帧分类只读 session 形状，不查网络（按顺序）：
 * - agentPreset=moss-subagent → SUBAGENT（子代理）；
 * - origin=subagent → SUBAGENT（DSH 子代理会话）；
 * - isSeeded=true 的普通分支 → WORKER；
 * - cwd 在 <workspace>/tasks/ 下 → WORKER（人创建/工具创建的项目会话）；
 * - 其它有 cwd 的 root 会话 → MAIN；
 * - 无 cwd / 无 workspace → PENDING，pre-step 再查 Control 的 Session ledger，下一步生效。
 *
 * cwd 只用于工具面的预分类，不是归属或授权事实；归属仍以 Session ledger 为准，
 * 管理写工具与全局读工具由 Control 另行校验（见 ADR 0023）。
 *
 * profile 只复制单文件插件（install-profile.mjs 把 <name>.mjs 复制成
 * plugins/<name>/index.mjs），所以这里不 import 其它 Moss 插件文件。
 */

import { realpathSync } from 'node:fs'
import { resolve, sep } from 'node:path'

export const name = 'moss-role-tools'
export const inject = ['tools', 'agents']

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const WORKSPACE_ENV = 'MOSS_WORKSPACE_PATH'
const ROLE_TIMEOUT_MS = 2000

/** 只有主会话可用的管理与全局读工具。 */
const MAIN_ONLY = Object.freeze([
  'task_create', 'task_update', 'session_spawn', 'node_list', 'task_list', 'task_get',
  'session_overview', 'session_detail', 'session_dispatch', 'session_continue', 'session_stop',
  'attention_list', 'attention_answer', 'attention_decide',
  'create_goal', 'get_goal', 'update_goal',
  'present',
])

/** 只有项目会话可用的收口工具。 */
const WORKER_ONLY = Object.freeze(['result_submit'])

/** v20 的委派/直接子级管理工具；持久会话可见，PENDING 与 SUBAGENT 由 deny 隐藏。 */
const MOSS_AGENT_TOOLS = Object.freeze([
  'subagent_spawn', 'subagent_list', 'subagent_message', 'subagent_stop',
])

/**
 * 与 Project/Task 模型无关或模型不需要的高风险工具；持久会话都隐藏，但不卸载。
 *
 * - list_agents / send_message：原生整树语义；v20 由 subagent_list / subagent_message
 *   接管，只允许直接子级。
 * - subagent / subagent_fork：dsh-web-app 的 per-session preset 会重新挂一份，
 *   profile 顶层的 `disabled: true` 管不到 preset 里的副本（2026-12-12 本地
 *   真实 Host 走查发现两者仍在模型工具面）。
 */
const REMOVED = Object.freeze([
  'team_task_create', 'team_task_get', 'team_task_update', 'team_task_list',
  'workflow', 'plugin_manager', 'subagent', 'subagent_fork', 'result_get',
  'list_agents', 'send_message',
])

/**
 * 这些名字是否被注册取决于 profile / preset，缺了不能把 applied 永远判成 false：
 * - result_get 已从本版注册面删除，只在旧 profile 仍注册时顺便隐藏；
 * - subagent / subagent_fork 由 dsh-web-app 的 per-session preset 提供，标准
 *   preset 有、minimal 之类可能没有；
 * - list_agents / send_message 由 tool-subagent-control 提供，subagent preset 不挂。
 */
const OPTIONAL_REMOVED = new Set([
  'result_get', 'subagent', 'subagent_fork', 'list_agents', 'send_message',
  // v20 的 Moss 工具由 moss-agent-tools 注册；旧 profile 没有它们时不能把
  // PENDING/SUBAGENT 的 applied 永远判成 false。
  ...MOSS_AGENT_TOOLS,
  // subagent preset 不挂 Goal / present / tool-subagent-control；这些名字在
  // SUBAGENT_DENY 里，不能让 missing 把 applied 永远判成 false。
  'create_goal', 'get_goal', 'update_goal', 'present', 'wait_agent',
  // subagent preset 不挂 workflow / plugin-manager；它们在 REMOVED 里。
  'workflow', 'plugin_manager',
  // node_list 由 moss-task-tools 注册；旧 profile 没有它时不能让 applied 永远为 false。
  'node_list',
])

const MAIN_DENY = Object.freeze([...WORKER_ONLY, ...REMOVED])
const WORKER_DENY = Object.freeze([...MAIN_ONLY, ...REMOVED])
/** 等待自身收件箱的工具；项目会话与主会话可用，子代理与 PENDING 不可见。 */
const WAIT_AGENT = 'wait_agent'
const PENDING_DENY = Object.freeze([
  ...new Set([...MAIN_ONLY, ...WORKER_ONLY, ...REMOVED, ...MOSS_AGENT_TOOLS, WAIT_AGENT]),
])
const SUBAGENT_DENY = Object.freeze([
  ...new Set([
    ...MAIN_ONLY, ...WORKER_ONLY, ...REMOVED, ...MOSS_AGENT_TOOLS, WAIT_AGENT,
    // 子代理的回复给父会话读，卡片对用户不可见；直接收走工具，
    // 不靠提示词说“不要出卡片”。
    'visualize',
  ]),
])

function mainPathText() {
  // 主会话 cwd 在隔离模式下就是 workspace 根，但 staging 可能不同；
  // 绝对路径对两者都成立，同时保留 tasks/<id>/... 的相对形状。
  const workspace = process.env[WORKSPACE_ENV]
  const prefix = workspace ? `${resolve(workspace)}/` : ''
  return [
    '工作台产出检索：',
    `- 项目目录：${prefix}tasks/<taskId>/（task_get 的 relativePath；项目会话也在这里工作）`,
    `- 项目输入与产物：${prefix}tasks/<taskId>/files/`,
    '读项目结果用 task_get（sessions + results）；结果包的 artifacts 是相对项目 files/ 的路径。',
  ].join('\n')
}

function controlEndpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token) return undefined
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    return undefined
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    return undefined
  }
  return { base: base.replace(/\/+$/, ''), token }
}

/** 返回 MAIN / WORKER；undefined 表示尚未采纳、网络失败或响应不合法。 */
async function fetchRole(sessionId) {
  const endpoint = controlEndpoint()
  if (endpoint === undefined) return undefined
  try {
    const response = await fetch(
      `${endpoint.base}/moss/web/session/${encodeURIComponent(sessionId)}/role`, {
        headers: { Authorization: `Bearer ${endpoint.token}` },
        signal: AbortSignal.timeout(ROLE_TIMEOUT_MS),
      })
    if (!response.ok) return undefined
    const body = await response.json()
    return body?.role === 'MAIN' || body?.role === 'WORKER' ? body.role : undefined
  } catch {
    return undefined
  }
}

function isSubagentSession(agent) {
  return agent?.session?.header?.origin === 'subagent'
}

/** 只用于可见性预分类：agentPreset/origin/cwd/isSeeded 是 session 形状，不是项目归属。 */
function localRole(agent) {
  // v20：子代理由专用 preset 承载；origin=subagent 也是 DSH 子代理会话。
  if (agent?.session?.header?.agentPreset === 'moss-subagent') return 'SUBAGENT'
  if (isSubagentSession(agent)) return 'SUBAGENT'
  // v17 的普通分支是 seeded fork：主会话不可分支，seeded root 都是项目会话分支。
  // 保留 isSeeded 先于 cwd：分支 cwd 可能继承父会话而不在 tasks/ 下。
  if (agent?.session?.header?.isSeeded === true) return 'WORKER'
  const cwd = agent?.session?.header?.cwd
  const workspace = process.env[WORKSPACE_ENV]
  if (typeof cwd !== 'string' || cwd === '' || !workspace) return undefined
  let resolved
  let root
  try {
    // DSH 记录的是 canonical cwd；workspace 可能经过符号链接，尽量按真实路径比较。
    resolved = canonical(cwd)
    root = canonical(workspace)
  } catch {
    return undefined
  }
  // Moss 的项目会话总在项目目录下（tasks/<taskId> 或其分支继承的 cwd）；
  // 其余 root 会话按主会话处理。归属/授权仍由 Control 校验。
  if (resolved.startsWith(resolve(root, 'tasks') + sep)) return 'WORKER'
  return 'MAIN'
}

function canonical(path) {
  try {
    return realpathSync(path)
  } catch {
    return resolve(path)
  }
}

export function apply(ctx) {
  const roleOf = new Map()        // Agent -> 'MAIN' | 'WORKER' | 'SUBAGENT'
  const roleBySession = new Map() // Session id -> role；给提示词插件读
  const roleOwnerBySession = new Map() // Session id -> Agent；防旧 agent 释放时删掉新缓存
  const restriction = new Map()   // Agent -> dispose
  const applied = new Map()       // Agent -> boolean（精确列表是否全部应用）
  const context = new Map()       // Agent -> dispose
  const resolving = new Map()     // Agent -> Promise
  const disposed = new Set()      // Agent 已 disposed；迟到的 fetchRole 不再写限制
  const knownCache = new Map()    // Agent -> Set；首次应用时缓存的完整可收紧名字
  let closed = false              // 插件已卸载

  /**
   * 提示词插件只读角色，不复制分类规则。优先用 agent/created 已采纳的角色；
   * 没有时按 session 形状预分类（不发网络请求，装配路径不能等 Control）。
   */
  function roleOfSession(session) {
    const id = session?.id
    if (typeof id === 'string' && id !== '') {
      const known = roleBySession.get(id)
      if (known !== undefined) return known
    }
    return localRole({ session })
  }

  ctx.provide?.('mossRole', { roleOfSession })

  function active(agent) {
    return !closed && !disposed.has(agent)
  }

  function namesFromEntries(entries) {
    let list = entries
    if (list instanceof Map) list = [...list.values()]
    else if (!Array.isArray(list) && list != null
        && typeof list !== 'string' && typeof list[Symbol.iterator] === 'function') {
      list = [...list]
    }
    if (!Array.isArray(list)) return undefined
    const set = new Set()
    for (const entry of list) {
      const name = typeof entry === 'string'
        ? entry
        : entry?.name ?? entry?.definition?.name
      if (typeof name === 'string' && name !== '') set.add(name)
    }
    return set.size > 0 ? set : undefined
  }

  /**
   * restrict() 接受 agent 继承链上的工具名，不只全局层：dsh-web-app 把大部分
   * 模型工具挂在 per-session preset（祖先 scope），所以必须读 agent 视图的
   * 工具名。
   *
   * DSH 0.2.3-alpha.3 移除了 schemas() 与 view().restrictableNames，改为
   * ctx.tools.getAll(agent)；alpha.2 仍走旧接口。按新接口优先、旧接口兜底，
   * 避免生产 alpha.3 静默跳过限制、把完整工具面暴露给模型。
   */
  function knownTools(agent) {
    const cached = knownCache.get(agent)
    if (cached !== undefined) {
      // 后注册的工具会出现在 agent 可见视图里；补进缓存，避免误判 missing。
      try {
        const fresh = namesFromEntries(agent.ctx.tools.getAll?.(agent))
        if (fresh !== undefined) for (const name of fresh) cached.add(name)
      } catch {
        // getAll 不可用时保留旧缓存
      }
      try {
        for (const tool of agent.ctx.tools.schemas(agent)) cached.add(tool.name)
      } catch {
        // alpha.3 没有 schemas()
      }
      return cached
    }
    try {
      const set = namesFromEntries(agent.ctx.tools.getAll?.(agent))
      if (set !== undefined) {
        knownCache.set(agent, set)
        return set
      }
    } catch {
      // fall through to the alpha.2 interfaces
    }
    let lastError
    try {
      const view = agent.ctx.tools.view(agent)
      if (view?.restrictableNames instanceof Set) {
        knownCache.set(agent, view.restrictableNames)
        return view.restrictableNames
      }
      if (Array.isArray(view?.restrictableNames)) {
        const set = new Set(view.restrictableNames)
        knownCache.set(agent, set)
        return set
      }
    } catch (error) {
      lastError = error
    }
    try {
      // alpha.2 兜底：agent 视图的可见工具。首次应用时还没有本插件的限制，
      // 集合完整；缓存它，后续 reapply 不会因为旧限制而少算名字。
      const set = new Set(agent.ctx.tools.schemas(agent).map(tool => tool.name))
      knownCache.set(agent, set)
      return set
    } catch (error) {
      lastError = error
      ctx.logger.debug(
        `moss-role-tools: tool names unavailable: ${lastError?.message ?? lastError}`)
      return undefined
    }
  }

  function applyDeny(agent, names) {
    if (!active(agent)) return false
    const known = knownTools(agent)
    if (known === undefined) {
      applied.set(agent, false)
      return false
    }
    const deny = names.filter(name => known.has(name))
    const missing = names
      .filter(name => !OPTIONAL_REMOVED.has(name))
      .filter(name => !known.has(name)).length
    // 先装新的，再摘旧的；新的失败时旧限制仍在，避免 fail-open。
    let next
    if (deny.length > 0) {
      try {
        next = agent.ctx.tools.restrict({ deny })
      } catch (error) {
        ctx.logger.warn(
          `moss-role-tools: restrict failed: ${error?.message ?? error}`)
        applied.set(agent, false)
        return false
      }
    }
    const previous = restriction.get(agent)
    restriction.delete(agent)
    try {
      previous?.()
    } catch (error) {
      ctx.logger.debug(
        `moss-role-tools: lifting prior restriction failed: ${error?.message ?? error}`)
    }
    if (next !== undefined) restriction.set(agent, next)
    applied.set(agent, missing === 0)
    return missing === 0
  }

  function ensureMainContext(agent) {
    if (!active(agent) || context.has(agent)) return
    try {
      const prompt = agent.ctx.systemPrompt
      const configured = prompt.getContextOrder('PLUGIN_CLIS')
      const order = Number.isFinite(configured) ? configured : 220
      context.set(agent, prompt.context({
        name: 'moss:main-workspace-paths',
        order,
        interpolate: false,
        text: mainPathText(),
      }))
    } catch (error) {
      ctx.logger.warn(
        `moss-role-tools: main path context failed: ${error?.message ?? error}`)
    }
  }

  function denyFor(role) {
    if (role === 'MAIN') return MAIN_DENY
    if (role === 'WORKER') return WORKER_DENY
    return SUBAGENT_DENY
  }

  function setRole(agent, role) {
    if (!active(agent)) return
    roleOf.set(agent, role)
    const sessionId = agent.session?.id
    if (typeof sessionId === 'string' && sessionId !== '') {
      roleBySession.set(sessionId, role)
      roleOwnerBySession.set(sessionId, agent)
    }
    applyDeny(agent, denyFor(role))
    if (role === 'MAIN') ensureMainContext(agent)
  }

  async function ensureRole(agent) {
    if (agent?.ctx?.tools === undefined || agent.session === undefined) return
    const existing = roleOf.get(agent)
    if (existing !== undefined) {
      if (applied.get(agent) !== true) applyDeny(agent, denyFor(existing))
      if (existing === 'MAIN') ensureMainContext(agent)
      return
    }
    const local = localRole(agent)
    if (local !== undefined) {
      setRole(agent, local)
      return
    }
    const sessionId = agent.session.id
    if (typeof sessionId !== 'string' || sessionId === '') return
    if (resolving.has(agent)) {
      await resolving.get(agent)
      return
    }
    const pending = (async () => {
      const role = await fetchRole(sessionId)
      if (role === undefined) {
        // 会话尚未采纳/链接，或 Control 暂时不可达：只留公共工具，下一步重试。
        if (applied.get(agent) !== true) applyDeny(agent, PENDING_DENY)
        return
      }
      setRole(agent, role)
    })().finally(() => resolving.delete(agent))
    resolving.set(agent, pending)
    await pending
  }

  function attach(agent) {
    if (agent?.ctx?.tools === undefined || agent.session === undefined) return
    try {
      const role = localRole(agent)
      if (role === undefined) {
        applyDeny(agent, PENDING_DENY)
      } else {
        setRole(agent, role)
      }
    } catch (error) {
      // agent/created 的监听器抛错会让 agent 创建失败；工具可见性失败只记日志。
      ctx.logger.warn(
        `moss-role-tools: baseline restrict failed: ${error?.message ?? error}`)
    }
  }

  function detach(agent) {
    for (const map of [restriction, context]) {
      try {
        map.get(agent)?.()
      } catch (error) {
        ctx.logger.debug(
          `moss-role-tools: dispose failed: ${error?.message ?? error}`)
      }
      map.delete(agent)
    }
    const sessionId = agent.session?.id
    if (typeof sessionId === 'string' && sessionId !== ''
        && roleOwnerBySession.get(sessionId) === agent) {
      roleOwnerBySession.delete(sessionId)
      roleBySession.delete(sessionId)
    }
    roleOf.delete(agent)
    applied.delete(agent)
    resolving.delete(agent)
    knownCache.delete(agent)
    disposed.add(agent)
  }

  ctx.on('agent/created', ({ agent }) => attach(agent), { global: true })
  ctx.on('agent/pre-step', async ({ agent }, next) => {
    try {
      await ensureRole(agent)
    } catch (error) {
      ctx.logger.debug(
        `moss-role-tools: role resolution failed: ${error?.message ?? error}`)
    }
    return next()
  }, { global: true })
  ctx.on('agent/disposed', ({ agent }) => detach(agent), { global: true })

  ctx.effect(() => () => {
    closed = true
    roleBySession.clear()
    roleOwnerBySession.clear()
    for (const agent of new Set([...restriction.keys(), ...context.keys()])) {
      detach(agent)
    }
  })

  // 插件加载晚于已有 agent（恢复会话）时，列表补一次。
  for (const agent of ctx.agents.list()) attach(agent)
}
