// Moss 会话树的直接子级工具：agent_spawn / list_my_agents / message_agent。
//
// 两类直接子级：
// - 项目子会话：事实在 Moss Session ledger（parentSessionId = 调用者），
//   v20 起都是 DSH 根会话；消息走 stock sessionController.prompt。
// - 临时子代理：事实在 DSH subagent catalog（parentId = 调用者），由
//   agent_spawn 用 moss-helper preset 创建；消息走 ctx.subagents.sendMessage。
//
// 只允许直接子级：每个会话只管理自己下一层，不做整树操作。
// 工具定义不 import @deepseek-ai/dsh-tools：profile 不安装该包。

import { randomUUID } from 'node:crypto'

export const name = 'moss-agent-tools'
export const inject = [
  'tools', 'subagents', 'agents', 'workingDirectory', 'sessionController',
]

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const DEFAULT_TIMEOUT_MS = 5000
const CHILD_NAME = /^[a-z][a-z0-9-]{0,31}$/
const HELPER_PRESET = 'moss-helper'
const HELPER_MAX_DEPTH = 2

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

function isHelper(agent) {
  return agent?.session?.header?.agentPreset === HELPER_PRESET
}

/** 项目子级：ledger 里 parentSessionId = 调用者的 worker。 */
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

/** 临时子级：DSH catalog 里 parentId = 调用者的 child。`agent` 必须是调用者 Agent 本身。 */
async function helperChildren(ctx, agent, signal) {
  if (isHelper(agent)) return []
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
      kind: 'helper',
      depth: row.depth,
      activity: row.activity,
      hasChildren: row.hasChildren === true,
    }))
}

/**
 * 解析一个直接子级。先查 ledger（项目子级只依赖 Control），命中 id 就不再读
 * catalog；只有按 name 或 helper id 时才需要子代理目录。
 */
async function findChild(ctx, agent, target, signal) {
  const projects = await ledgerChildren(agent.session.id, signal)
  const byId = projects.find(child => child.id === target)
  if (byId !== undefined) return byId
  const helpers = await helperChildren(ctx, agent, signal)
  const byName = helpers.find(child => child.name === target)
  if (byName !== undefined) {
    const duplicate = projects.find(child => child.id === byName.id)
    return duplicate === undefined ? byName : { ...duplicate, name: byName.name }
  }
  const byHelperId = helpers.find(child => child.id === target)
  if (byHelperId !== undefined) {
    const duplicate = projects.find(child => child.id === byHelperId.id)
    return duplicate === undefined ? byHelperId : { ...duplicate, name: byHelperId.name }
  }
  return undefined
}

async function collectChildren(ctx, agent, signal) {
  const callerId = agent.session.id
  const projects = await ledgerChildren(callerId, signal)
  for (const child of projects) {
    try {
      child.live = ctx.agents.get(child.id) !== undefined
    } catch {
      child.live = false
    }
  }
  // v19 的旧子代理 worker 同时在 ledger 与 catalog 里；按 id 去重，
  // 保留 ledger 语义（项目子级），并把 catalog 里的 name 补到那条上，
  // 这样按 id 或 name 发消息都走同一条 project 路径（旧 worker 统一报
  // E_LEGACY_SUBAGENT，而不是按 name 走子代理通道）。
  const helpers = await helperChildren(ctx, agent, signal)
  const helperById = new Map(helpers.map(child => [child.id, child]))
  for (const project of projects) {
    const helper = helperById.get(project.id)
    if (helper?.name !== undefined && project.name === undefined) {
      project.name = helper.name
    }
  }
  const projectIds = new Set(projects.map(child => child.id))
  return [...projects, ...helpers.filter(child => !projectIds.has(child.id))]
}

const AGENT_OUTPUT = {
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
          kind: { type: 'string', enum: ['project', 'helper'] },
          taskId: { type: 'string' },
          live: { type: 'boolean' },
          lastActiveAt: { type: 'string' },
          depth: { type: 'number' },
          activity: { type: 'string' },
          hasChildren: { type: 'boolean' },
        },
        required: ['id', 'label', 'kind'],
      },
    },
  },
  required: ['agents'],
}

function listMyAgentsTool(ctx) {
  return {
    name: 'list_my_agents',
    description: '列出自己的直接子级：项目子会话（含人创建与 task_spawn 创建）和本会话开的临时子代理。只返回直接下一级；看不到孙级或别人的子级。helper 与项目子会话的完成方式不同：项目子会话看结果包/完成未读，临时子代理用 wait_agent 等。',
    parameters: { type: 'object', additionalProperties: false, properties: {} },
    output: { schema: AGENT_OUTPUT, render },
    async execute(_args, exec) {
      const { agent } = callerOf(exec)
      if (isHelper(agent)) {
        fail('E_HELPER_LEAF', '临时子代理不能再管理下一级')
      }
      return { agents: await collectChildren(ctx, agent, exec.signal) }
    },
  }
}

function isOwnershipError(error) {
  const message = error instanceof Error ? error.message : String(error ?? '')
  return message.includes('owned by subagent routing')
}

function messageAgentTool(ctx) {
  return {
    name: 'message_agent',
    description: '给一个直接子级发消息。项目子会话会被唤醒并继续执行；临时子代理按 DSH 子代理消息投递。目标必须是自己直接子级列表里的 id 或 name。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        agent: { type: 'string', description: '直接子级的 id，或临时子代理的 name' },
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
      if (isHelper(agent)) {
        fail('E_HELPER_LEAF', '临时子代理不能再管理下一级')
      }
      const child = await findChild(ctx, agent, target, exec.signal)
      if (child === undefined) {
        fail('E_NOT_DIRECT_CHILD', `目标不是直接子级: ${target}`)
      }
      if (child.kind === 'helper') {
        const messageId = await ctx.subagents.sendMessage(
          agent, child.id, [{ type: 'text', text: message }], { signal: exec.signal })
        if (typeof messageId !== 'string' || messageId === '') {
          fail('E_MESSAGE_FAILED', 'DSH 子代理没有确认消息投递')
        }
        return { messageId }
      }
      const controller = ctx.get('sessionController')
      if (controller === undefined || typeof controller.prompt !== 'function') {
        fail('E_NO_SESSION_CONTROLLER', 'Host 没有 stock sessionController，不能给项目子会话发消息')
      }
      const requestId = randomUUID()
      try {
        await controller.prompt({
          sessionId: child.id,
          requestId,
          mode: 'queue',
          content: [{ type: 'text', text: `【来自父会话】\n\n${message}` }],
        }, exec.signal)
      } catch (error) {
        if (isOwnershipError(error)) {
          fail('E_LEGACY_SUBAGENT',
            '该项目子会话由旧版子代理承载，不能直接发消息；请通过项目与结果包管理')
        }
        if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
        fail('E_MESSAGE_FAILED',
          `消息投递失败: ${error instanceof Error ? error.message : String(error)}`)
      }
      return { messageId: requestId }
    },
  }
}

function agentSpawnTool(ctx) {
  return {
    name: 'agent_spawn',
    description: '开一个临时子代理（helper）：一次性、不绑项目、不进项目列表、不单独出结果包，完成后结果回到本会话。不弹审批。临时子代理不能再开下一级，也不能管理会话。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        brief: { type: 'string', description: '完整任务说明；helper 只看到这段内容和自己的工作目录' },
        name: {
          type: 'string',
          description: '可选的小写英文名（字母开头，可含数字和连字符），用于 message_agent 路由与展示',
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
      if (isHelper(agent) || depth >= HELPER_MAX_DEPTH) {
        fail('E_HELPER_LEAF', '临时子代理不能再开下一级')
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
          maxDepth: HELPER_MAX_DEPTH,
          agentPreset: HELPER_PRESET,
          delivery: 'parent',
          signal: exec.signal,
        })
      } catch (error) {
        if (exec.signal?.aborted) fail('E_CANCELLED', 'Moss 会话树工具调用已取消')
        const code = typeof error?.code === 'string' ? error.code : ''
        const message = error instanceof Error ? error.message : String(error)
        if (code === 'DUPLICATE_AGENT_NAME' || code === 'DUPLICATE_CHILD'
            || message.includes('already used') || message.includes('already exists')) {
          fail('E_NAME_TAKEN', `临时子代理 name 已被占用: ${name ?? childId}`)
        }
        if (code === 'ACTIVATION_LIMIT_REACHED' || /limit reached|capacity/i.test(message)) {
          fail('E_CAPACITY', `DSH 子代理并发已满: ${message}`)
        }
        if (code === 'DEPTH_EXCEEDED' || code === 'INVALID_DEPTH') {
          fail('E_DEPTH', `临时子代理深度不合法: ${message}`)
        }
        if (code.startsWith('agent-preset/') || message.includes('preset')) {
          fail('E_HELPER_PRESET', `moss-helper preset 不可用: ${message}`)
        }
        fail('E_SPAWN_FAILED', `临时子代理启动失败: ${message}`)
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

export function apply(ctx) {
  for (const build of [agentSpawnTool, listMyAgentsTool, messageAgentTool]) {
    ctx.effect(() => ctx.tools.register(build(ctx)))
  }
}
