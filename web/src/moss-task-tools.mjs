// Moss 工作台的工具面：task_create / task_update / task_spawn。
//
// 这三个工具是 DSH 与 Moss Control 之间唯一的工作台写入口：
// - 任务归类只通过 task_create / task_update；
// - 创建 Worker 只通过 task_spawn（原始 subagent / subagent_fork 在 cordis
//   patch 与 tool guard 两层禁用）。
//
// 工具定义不 import @deepseek-ai/dsh-tools：profile 不安装该包，插件目录
// 里的裸 import 会解析失败。这里按 ToolDefinition 的公开形状直接注册，参数
// 由工具自己校验，输出按 DSH 的 JSON-value schema 子集声明。

import { randomUUID } from 'node:crypto'
import { existsSync, mkdirSync, rmSync } from 'node:fs'
import { isAbsolute, join, resolve, sep } from 'node:path'

export const name = 'moss-task-tools'
export const inject = ['tools', 'subagents', 'approval', 'sessions']

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const WORKSPACE_ENV = 'MOSS_WORKSPACE_PATH'
const DEFAULT_TIMEOUT_MS = 5000
const CHILD_NAME = /^[a-z][a-z0-9-]{0,31}$/

class MossTaskToolError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossTaskToolError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossTaskToolError(code, message)
}

function endpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token) {
    fail('E_CONFIG', 'Moss 工作台工具缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss 工作台工具 Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss 工作台工具只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('Moss 工作台工具超时')), millis)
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
      fail(code, `Moss Control ${method} ${path} 失败: ${response.status}`)
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      fail('E_BAD_RESPONSE', `Moss Control ${method} ${path} 返回非法 JSON`)
    }
    return parsed
  } catch (error) {
    if (error instanceof MossTaskToolError) {
      throw error
    }
    if (signal?.aborted) {
      fail('E_CANCELLED', 'Moss 工作台工具调用已取消')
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

function taskSummary(task) {
  return {
    taskId: String(task.taskId),
    title: String(task.title),
    status: String(task.status),
    relativePath: String(task.relativePath),
  }
}

const TASK_OUTPUT = {
  type: 'object',
  additionalProperties: false,
  properties: {
    taskId: { type: 'string' },
    title: { type: 'string' },
    status: { type: 'string' },
    relativePath: { type: 'string' },
  },
  required: ['taskId', 'title', 'status', 'relativePath'],
}

const SPAWN_OUTPUT = {
  type: 'object',
  additionalProperties: false,
  properties: {
    kind: { type: 'string', enum: ['activation'] },
    name: { type: 'string' },
    sessionId: { type: 'string' },
    taskId: { type: 'string' },
    label: { type: 'string' },
  },
  required: ['kind', 'name', 'sessionId', 'taskId', 'label'],
}

function render(_args, value) {
  return [{ type: 'text', text: JSON.stringify(value) }]
}

function taskCreateTool(_ctx) {
  return {
  name: 'task_create',
  description: '创建一个项目（工作项的归类文件夹）。项目是会话的归属，不是执行单元；创建后可用 task_spawn 在其中启动会话。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {
      title: { type: 'string', description: '项目标题，用户一眼能看懂要做什么' },
      goal: { type: 'string', description: '项目目标，可选' },
      acceptance: { type: 'string', description: '验收标准，可选' },
    },
    required: ['title'],
  },
  output: { schema: TASK_OUTPUT, render },
  async execute(args, exec) {
    const title = requireText(args?.title, 'title')
    const task = await request('POST', '/moss/web/tasks', {
      title,
      goal: optionalText(args?.goal, 'goal'),
      acceptance: optionalText(args?.acceptance, 'acceptance'),
    }, exec.signal)
    return taskSummary(task)
  },
  }
}

function taskUpdateTool(_ctx) {
  return {
  name: 'task_update',
  description: '更新项目的标题、目标、验收标准或状态。状态只能按 INBOX→ACTIVE→WAITING/DONE→ARCHIVED 迁移。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {
      taskId: { type: 'string', description: '要更新的项目 id' },
      title: { type: 'string' },
      goal: { type: 'string' },
      acceptance: { type: 'string' },
      status: {
        type: 'string',
        enum: ['INBOX', 'ACTIVE', 'WAITING', 'DONE', 'ARCHIVED'],
      },
    },
    required: ['taskId'],
  },
  output: { schema: TASK_OUTPUT, render },
  async execute(args, exec) {
    const taskId = requireText(args?.taskId, 'taskId')
    const body = {}
    const title = optionalText(args?.title, 'title')
    const goal = optionalText(args?.goal, 'goal')
    const acceptance = optionalText(args?.acceptance, 'acceptance')
    if (title !== undefined) body.title = title
    if (goal !== undefined) body.goal = goal
    if (acceptance !== undefined) body.acceptance = acceptance
    if (args?.status !== undefined) body.status = requireText(args.status, 'status')
    if (Object.keys(body).length === 0) {
      fail('E_BAD_ARGS', 'task_update 至少需要一个要更新的字段')
    }
    const task = await request(
      'PATCH', `/moss/web/tasks/${encodeURIComponent(taskId)}`, body, exec.signal)
    return taskSummary(task)
  },
  }
}

function resolveChildCwd(task, name) {
  const workspace = process.env[WORKSPACE_ENV]
  if (!workspace) {
    fail('E_NO_WORKSPACE', 'Host 没有 MOSS_WORKSPACE_PATH，不能为子会话分配目录')
  }
  const workspaceRoot = resolve(workspace)
  const taskRoot = resolve(workspaceRoot, String(task.relativePath))
  if (taskRoot !== workspaceRoot && !taskRoot.startsWith(workspaceRoot + sep)) {
    fail('E_BAD_TASK_PATH', '项目目录越出 Principal workspace')
  }
  const cwd = join(taskRoot, 'sessions', name)
  if (!cwd.startsWith(taskRoot + sep)) {
    fail('E_BAD_TASK_PATH', '子会话目录越出项目目录')
  }
  return cwd
}

function taskSpawnTool(ctx) {
  return {
  name: 'task_spawn',
  description: '在一个项目里启动新的子会话（Worker）。先弹出 DSH 原生审批，用户批准后才创建；拒绝则什么也不创建。子会话完成后通过结果包回到主会话。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {
      taskId: { type: 'string', description: '子会话归属的项目 id' },
      label: { type: 'string', description: '子会话标题，显示在项目下面' },
      brief: { type: 'string', description: '交给子会话的完整项目说明' },
      name: {
        type: 'string',
        description: '可选的小写英文名（字母开头，可含数字和连字符），用于目录与模型引用',
      },
    },
    required: ['taskId', 'label', 'brief'],
  },
  output: { schema: SPAWN_OUTPUT, render },
  async execute(args, exec) {
    const taskId = requireText(args?.taskId, 'taskId')
    const label = requireText(args?.label, 'label')
    const brief = requireText(args?.brief, 'brief')
    const name = optionalText(args?.name, 'name')
    if (name !== undefined) {
      if (!CHILD_NAME.test(name) || name === 'lead') {
        fail('E_BAD_NAME', 'name 必须是小写字母开头的 1–32 位小写字母、数字或连字符')
      }
    }
    if (exec.agent?.session === undefined) {
      fail('E_NO_SESSION', 'task_spawn 必须由 Agent 会话调用')
    }

    const task = await request('GET', `/moss/web/tasks/${encodeURIComponent(taskId)}`,
      undefined, exec.signal)
    if (task.status !== 'INBOX' && task.status !== 'ACTIVE') {
      fail('E_TASK_NOT_ACTIVE', `项目状态是 ${task.status}，不能启动子会话`)
    }

    const childName = name ?? `worker-${randomUUID().slice(0, 8)}`
    const childId = randomUUID()
    const cwd = resolveChildCwd(task, childName)
    if (existsSync(cwd)) {
      fail('E_DIR_EXISTS', `子会话目录已存在: ${cwd}`)
    }

    // 用户同意后才落盘、预留 ledger、启动 child。denied / cancelled /
    // unavailable 都不创建任何东西。
    const outcome = await ctx.approval.request({
      agent: exec.agent,
      toolName: 'task_spawn',
      ...exec.callId === undefined ? {} : { callId: exec.callId },
      reason: `创建会话：${label}\n\n${brief}`,
      signal: exec.signal,
    })
    if (outcome !== 'allowed-once') {
      fail(outcome === 'rejected' ? 'E_SPAWN_DENIED' : 'E_APPROVAL_UNAVAILABLE',
        outcome === 'rejected' ? '用户拒绝创建子会话' : '创建子会话的审批不可用')
    }

    const parent = exec.agent.session
    mkdirSync(cwd, { recursive: true, mode: 0o700 })
    try {
      await request('POST', '/moss/web/task/reserve', {
        taskId,
        sessionId: childId,
        parentSessionId: parent.id,
        label,
        cwd,
      }, exec.signal)
    } catch (error) {
      rmSync(cwd, { recursive: true, force: true })
      throw error
    }

    let started
    try {
      started = await ctx.subagents.startActivation({
        provider: 'spawn',
        childId,
        label,
        name: childName,
        prompt: [{ type: 'text', text: brief }],
        parent: exec.agent,
        cwd,
        maxDepth: 1,
        signal: exec.signal,
        delivery: 'parent',
      })
    } catch (error) {
      await request('POST', '/moss/web/task/spawn-failed', { sessionId: childId }, undefined)
        .catch(() => {})
      rmSync(cwd, { recursive: true, force: true })
      fail('E_SPAWN_FAILED',
        `子会话启动失败: ${error instanceof Error ? error.message : String(error)}`)
    }

    // 预留已成功；确认只是补齐审计。确认失败不影响已经运行的 child。
    await request('POST', '/moss/web/task/spawned', {
      taskId, sessionId: started.childId ?? childId,
    }, undefined).catch(error => {
      ctx.logger.warn(`moss-task-tools: confirm ${childId} failed: ${error?.message ?? error}`)
    })

    return {
      kind: 'activation',
      name: started.name ?? childName,
      sessionId: started.childId ?? childId,
      taskId,
      label,
    }
  },
  }
}

export function apply(ctx) {
  for (const build of [taskCreateTool, taskUpdateTool, taskSpawnTool]) {
    ctx.effect(() => ctx.tools.register(build(ctx)))
  }
}
