// Moss 子代理工具：subagent_spawn / subagent_list / subagent_message / subagent_stop。
//
// 只操作**子代理**（Subagent）：事实在 DSH subagent catalog（parentId = 调用者），
// 由 subagent_spawn 用 moss-subagent preset 创建；消息走 ctx.subagents.sendMessage。
//
// 项目会话（WORKER Session）不在这里：创建走 session_spawn（moss-task-tools），
// 查看/接续/停止走 session_overview / session_continue / session_stop
// （moss-session-tools）。子代理只管理自己下一层，不做整树操作。
// 工具定义不 import @deepseek-ai/dsh-tools：profile 不安装该包。

import { randomUUID } from 'node:crypto'

export const name = 'moss-agent-tools'
export const inject = [
  'tools', 'subagents', 'workingDirectory',
]

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const DEFAULT_TIMEOUT_MS = 5000
const CHILD_NAME = /^[a-z][a-z0-9-]{0,31}$/
const SUBAGENT_PRESET = 'moss-subagent'
const SUBAGENT_MAX_DEPTH = 2

class MossAgentToolError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossAgentToolError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossAgentToolError(code, message)
}

function endpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token) {
    fail('E_CONFIG', 'Moss 会话树工具缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss 会话树工具 Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss 会话树工具只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('Moss 会话树工具超时')), millis)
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
      const failure = new MossAgentToolError(
        code, `Moss Control ${method} ${path} 失败: ${response.status}`)
      failure.statusCode = response.status
      throw failure
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      fail('E_BAD_RESPONSE', `Moss Control ${method} ${path} 返回非法 JSON`)
    }
    return parsed
  } catch (error) {
    if (error instanceof MossAgentToolError) throw error
    if (signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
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

function firstLine(text) {
  const line = text.split('\n').map(part => part.trim()).find(part => part !== '')
  return (line ?? text).slice(0, 80)
}

function render(_args, value) {
  return [{ type: 'text', text: JSON.stringify(value) }]
}

function callerOf(exec) {
  const session = exec.agent?.session
  if (session === undefined || typeof session.id !== 'string') {
    fail('E_NO_SESSION', '会话树工具必须由 Agent 会话调用')
  }
  return { agent: exec.agent, session }
}

function isSubagent(agent) {
  const header = agent?.session?.header
  return header?.agentPreset === SUBAGENT_PRESET || header?.origin === 'subagent'
}

/** 项目会话：ledger 里 parentSessionId = 调用者的 worker。 */
async function ledgerChildren(callerId, signal) {
  const payload = await request(
    'GET', `/moss/web/session/${encodeURIComponent(callerId)}/children`, undefined, signal)
  const rows = Array.isArray(payload.children) ? payload.children : []
  return rows
    .filter(row => typeof row?.sessionId === 'string' && row.parentSessionId === callerId)
    .map(row => ({
      id: row.sessionId,
      label: row.subagentLabel ?? row.taskTitle ?? row.sessionId,
      kind: 'project',
      ...row.taskId === undefined || row.taskId === null ? {} : { taskId: row.taskId },
      live: false,
      ...row.lastActiveAt === undefined ? {} : { lastActiveAt: row.lastActiveAt },
    }))
}

/** 子代理：DSH catalog 里 parentId = 调用者的 child。`agent` 必须是调用者 Agent 本身。 */
async function subagentChildren(ctx, agent, signal) {
  if (isSubagent(agent)) return []
  let root
  try {
    root = ctx.subagents.rootOf(agent)
  } catch (error) {
    if (signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
    fail('E_CATALOG_UNAVAILABLE',
      `无法读取子代理目录: ${error instanceof Error ? error.message : String(error)}`)
  }
  let rows
  try {
    rows = await ctx.subagents.listDescendants(root.id, signal)
  } catch (error) {
    if (signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
    fail('E_CATALOG_UNAVAILABLE',
      `无法读取子代理目录: ${error instanceof Error ? error.message : String(error)}`)
  }
  const callerId = agent.session.id
  return rows
    .filter(row => row?.kind === 'child' && row.parentId === callerId)
    .map(row => ({
      id: row.id,
      ...row.name === undefined ? {} : { name: row.name },
      label: row.label ?? row.name ?? row.id,
      depth: row.depth,
      activity: row.activity,
      hasChildren: row.hasChildren === true,
    }))
}

/** 在子代理目录里按 name、再按 id 解析一个直接子代理。 */
async function findSubagent(ctx, agent, target, signal) {
  const subagents = await subagentChildren(ctx, agent, signal)
  return subagents.find(child => child.name === target)
    ?? subagents.find(child => child.id === target)
}

const SUBAGENT_OUTPUT = {
  type: 'object',
  additionalProperties: false,
  properties: {
    agents: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          id: { type: 'string' },
          name: { type: 'string' },
          label: { type: 'string' },
          depth: { type: 'number' },
          activity: { type: 'string' },
          hasChildren: { type: 'boolean' },
        },
        required: ['id', 'label'],
      },
    },
  },
  required: ['agents'],
}

function subagentListTool(ctx) {
  return {
    name: 'subagent_list',
    description: '列出本会话开的直接子代理。只返回直接下一级；看不到孙级或别人的子代理。项目会话用 session_overview / task_get 查看；子代理完成用 wait_agent 等。',
    parameters: { type: 'object', additionalProperties: false, properties: {} },
    output: { schema: SUBAGENT_OUTPUT, render },
    async execute(_args, exec) {
      const { agent } = callerOf(exec)
      if (isSubagent(agent)) {
        fail('E_SUBAGENT_LEAF', '子代理不能再管理下一级')
      }
      // v19 的旧 worker 会同时出现在 ledger 和子代理 catalog 里；按 id 排除，
      // 避免它被当成子代理列出。
      const projects = await ledgerChildren(agent.session.id, exec.signal)
      const projectIds = new Set(projects.map(project => project.id))
      const subagents = await subagentChildren(ctx, agent, exec.signal)
      return { agents: subagents.filter(child => !projectIds.has(child.id)) }
    },
  }
}

function subagentMessageTool(ctx) {
  return {
    name: 'subagent_message',
    description: '给一个直接子代理发消息，按 DSH 子代理消息投递。项目会话不走这里，用 session_continue。目标必须是自己直接子级列表里的 id；只有子代理可以用 name。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        agent: { type: 'string', description: '直接子级的 id，或子代理的 name' },
        message: { type: 'string', description: '要投递的完整消息' },
      },
      required: ['agent', 'message'],
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: { messageId: { type: 'string' } },
        required: ['messageId'],
      },
      render,
    },
    async execute(args, exec) {
      const target = requireText(args?.agent, 'agent')
      const message = requireText(args?.message, 'message')
      const { agent } = callerOf(exec)
      if (isSubagent(agent)) {
        fail('E_SUBAGENT_LEAF', '子代理不能再管理下一级')
      }
      // 先查 ledger：项目会话 id 直接指向 session_continue，且不依赖 catalog；
      // 同时把 v19 旧 worker 按 id 排除，避免按 name 命中后被当成子代理激活。
      const projects = await ledgerChildren(agent.session.id, exec.signal)
      if (projects.some(project => project.id === target)) {
        fail('E_USE_SESSION_CONTINUE', '项目会话不走 subagent_message，请用 session_continue')
      }
      const child = await findSubagent(ctx, agent, target, exec.signal)
      if (child === undefined) {
        fail('E_NOT_DIRECT_CHILD', `目标不是直接子代理: ${target}`)
      }
      if (projects.some(project => project.id === child.id)) {
        fail('E_USE_SESSION_CONTINUE', '项目会话不走 subagent_message，请用 session_continue')
      }
      const messageId = await ctx.subagents.sendMessage(
        agent, child.id, [{ type: 'text', text: message }], { signal: exec.signal })
      if (typeof messageId !== 'string' || messageId === '') {
        fail('E_MESSAGE_FAILED', 'DSH 子代理没有确认消息投递')
      }
      return { messageId }
    },
  }
}

function subagentSpawnTool(ctx) {
  return {
    name: 'subagent_spawn',
    description: '开一个子代理（Subagent）：一次性、不绑项目、不进项目列表、不单独出结果包，完成后结果回到本会话。不弹审批。子代理不能再开下一级，也不能管理会话。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        brief: { type: 'string', description: '完整任务说明；子代理只看到这段内容和自己的工作目录' },
        name: {
          type: 'string',
          description: '可选的小写英文名（字母开头，可含数字和连字符），用于 subagent_message 路由与展示',
        },
        label: { type: 'string', description: '可选展示标题；默认取 brief 第一行' },
      },
      required: ['brief'],
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          kind: { type: 'string', enum: ['activation'] },
          sessionId: { type: 'string' },
          name: { type: 'string' },
          label: { type: 'string' },
        },
        required: ['kind', 'sessionId', 'label'],
      },
      render,
    },
    async execute(args, exec) {
      const brief = requireText(args?.brief, 'brief')
      const name = optionalText(args?.name, 'name')
      if (name !== undefined && (!CHILD_NAME.test(name) || name === 'lead')) {
        fail('E_BAD_NAME', 'name 必须是小写字母开头的 1–32 位小写字母、数字或连字符')
      }
      const { agent, session } = callerOf(exec)
      const depth = session.header?.delegationDepth ?? 0
      if (isSubagent(agent) || depth >= SUBAGENT_MAX_DEPTH) {
        fail('E_SUBAGENT_LEAF', '子代理不能再开下一级')
      }
      const label = optionalText(args?.label, 'label')?.slice(0, 80) ?? firstLine(brief)
      const childId = randomUUID()
      const cwd = ctx.workingDirectory?.get(session) ?? session.header?.cwd
      let started
      try {
        started = await ctx.subagents.startActivation({
          provider: 'spawn',
          childId,
          label,
          ...name === undefined ? {} : { name },
          prompt: [{ type: 'text', text: brief }],
          parent: agent,
          ...cwd === undefined ? {} : { cwd },
          maxDepth: SUBAGENT_MAX_DEPTH,
          agentPreset: SUBAGENT_PRESET,
          delivery: 'parent',
          signal: exec.signal,
        })
      } catch (error) {
        if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
        const code = typeof error?.code === 'string' ? error.code : ''
        const message = error instanceof Error ? error.message : String(error)
        if (code === 'DUPLICATE_AGENT_NAME' || code === 'DUPLICATE_CHILD'
            || message.includes('already used') || message.includes('already exists')) {
          fail('E_NAME_TAKEN', `子代理 name 已被占用: ${name ?? childId}`)
        }
        if (code === 'ACTIVATION_LIMIT_REACHED' || /limit reached|capacity/i.test(message)) {
          fail('E_CAPACITY', `DSH 子代理并发已满: ${message}`)
        }
        if (code === 'DEPTH_EXCEEDED' || code === 'INVALID_DEPTH') {
          fail('E_DEPTH', `子代理深度不合法: ${message}`)
        }
        if (code.startsWith('agent-preset/') || message.includes('preset')) {
          fail('E_SUBAGENT_PRESET', `moss-subagent preset 不可用: ${message}`)
        }
        fail('E_SPAWN_FAILED', `子代理启动失败: ${message}`)
      }
      return {
        kind: 'activation',
        sessionId: typeof started?.childId === 'string' ? started.childId : childId,
        ...name === undefined ? {} : { name },
        label,
      }
    },
  }
}

function subagentStopTool(ctx) {
  return {
    name: 'subagent_stop',
    description: '停止自己的一个直接子代理的当前工作。只接受直接子代理的 id 或 name；孙级与别人的子代理不可停，项目会话用 session_stop。子代理不能调用。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        agent: { type: 'string', description: '直接子代理的 id 或 name' },
      },
      required: ['agent'],
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          agent: { type: 'string' },
          accepted: { type: 'boolean' },
        },
        required: ['agent', 'accepted'],
      },
      render: (_args, value) => [{
        type: 'text',
        text: `interrupt requested for agent ${value.agent}`,
      }],
    },
    async execute(args, exec) {
      const target = requireText(args?.agent, 'agent')
      const { agent } = callerOf(exec)
      if (isSubagent(agent)) {
        fail('E_SUBAGENT_LEAF', '子代理不能再管理下一级')
      }
      const projects = await ledgerChildren(agent.session.id, exec.signal)
      if (projects.some(project => project.id === target)) {
        fail('E_NOT_DIRECT_CHILD', '项目会话不是子代理，请用 session_stop')
      }
      const child = await findSubagent(ctx, agent, target, exec.signal)
      if (child === undefined || projects.some(project => project.id === child.id)) {
        fail('E_NOT_DIRECT_CHILD', `目标不是直接子代理: ${target}`)
      }
      try {
        ctx.subagents.interrupt(child.id, { kind: 'ancestor', agent })
      } catch (error) {
        if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
        fail('E_STOP_FAILED',
          `停止子代理失败: ${error instanceof Error ? error.message : String(error)}`)
      }
      return { agent: child.id, accepted: true }
    },
  }
}

export function apply(ctx) {
  for (const build of [subagentSpawnTool, subagentListTool, subagentMessageTool, subagentStopTool]) {
    ctx.effect(() => ctx.tools.register(build(ctx)))
  }
}
