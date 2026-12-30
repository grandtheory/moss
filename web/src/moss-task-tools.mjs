// Moss 工作台的工具面：task_create / task_update / session_spawn / task_list /
// task_get / attention_list / result_submit。
//
// task_create / task_update / session_spawn 是工作台写入口：
// - 任务归类只通过 task_create / task_update；
// - 创建项目会话只通过 session_spawn（原始 subagent / subagent_fork 由
//   moss-role-tools 在模型工具面隐藏；profile 顶层 disabled 管不到 preset 副本）。
// 角色可见性由 moss-role-tools 控制；本文件只负责工具契约与 Control 调用。
//
// 工具定义不 import @deepseek-ai/dsh-tools：profile 不安装该包，插件目录
// 里的裸 import 会解析失败。这里按 ToolDefinition 的公开形状直接注册，参数
// 由工具自己校验，输出按 DSH 的 JSON-value schema 子集声明。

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

export const name = 'moss-task-tools'
export const inject = [
  'tools', 'approval', 'sessions', 'mossAttention',
  'sessionController', 'workspaceRegistry',
]

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const WORKSPACE_ENV = 'MOSS_WORKSPACE_PATH'
const DEFAULT_TIMEOUT_MS = 5000
const CONFIRMATION_POLL_ENV = 'MOSS_CONFIRMATION_POLL_MS'
const CONFIRMATION_POLL_DEFAULT_MS = 300

function confirmationPollMs() {
  const configured = Number(process.env[CONFIRMATION_POLL_ENV] ?? CONFIRMATION_POLL_DEFAULT_MS)
  return Number.isFinite(configured) && configured > 0 ? configured : CONFIRMATION_POLL_DEFAULT_MS
}

function waitForAbortable(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      fail('E_CANCELLED', 'Moss 工作台工具调用已取消')
    }
    const onAbort = () => {
      clearTimeout(timer)
      reject(Object.assign(new Error('Moss 工作台工具调用已取消'), { code: 'E_CANCELLED' }))
    }
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

/**
 * 等待用户在确认卡片上确认/取消；工具调用在用户响应前保持挂起，
 * 结果或错误直接作为 tool result 返回给模型，本轮会话不结束。
 */
async function waitForConfirmation(proposal, mainSessionId, exec) {
  const proposalId = proposal?.proposalId
  if (typeof proposalId !== 'string' || proposalId === '') {
    fail('E_BAD_RESPONSE', '确认方案没有返回 proposalId')
  }
  let current = proposal
  while (true) {
    const status = String(current?.status ?? '').toLowerCase()
    if (status === 'confirmed') return current
    if (status === 'cancelled') {
      fail('E_CONFIRMATION_CANCELLED', '用户取消了确认，没有创建任何内容')
    }
    if (status === 'expired') {
      fail('E_CONFIRMATION_EXPIRED', '确认卡片已过期，请重新发起')
    }
    if (status === 'pending' && current?.errorCode) {
      fail(current.errorCode, current.errorMessage ?? '创建失败，请重试')
    }
    if (status !== 'pending' && status !== 'executing') {
      fail('E_CONFIRMATION_FAILED', `未知确认状态: ${status || 'empty'}`)
    }
    await waitForAbortable(confirmationPollMs(), exec.signal)
    const list = await request(
      'GET',
      withQuery('/moss/web/confirmations', new URLSearchParams({ mainSessionId })),
      undefined,
      exec.signal,
    )
    const found = Array.isArray(list?.proposals)
      ? list.proposals.find(candidate => candidate?.proposalId === proposalId)
      : undefined
    if (found === undefined) {
      fail('E_CONFIRMATION_NOT_FOUND', '确认方案不存在或已失效')
    }
    current = found
  }
}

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
      const detail = parsed && typeof parsed.message === 'string' && parsed.message !== ''
        ? parsed.message
        : `Moss Control ${method} ${path} 失败: ${response.status}`
      const failure = new MossTaskToolError(code, detail)
      failure.statusCode = response.status
      throw failure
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
    archived: Boolean(task.archived),
    relativePath: String(task.relativePath),
  }
}

const TASK_OUTPUT = {
  type: 'object',
  additionalProperties: false,
  properties: {
    taskId: { type: 'string' },
    title: { type: 'string' },
    archived: { type: 'boolean' },
    relativePath: { type: 'string' },
    nodeId: { type: 'string' },
    nodeName: { type: 'string' },
    projectDir: { type: 'string' },
  },
  required: ['taskId', 'title', 'archived', 'relativePath'],
}

const SPAWN_OUTPUT = {
  type: 'object',
  additionalProperties: false,
  properties: {
    kind: { type: 'string', enum: ['activation'] },
    sessionId: { type: 'string' },
    taskId: { type: 'string' },
    label: { type: 'string' },
    assignmentId: { type: 'string' },
    nodeId: { type: 'string' },
    projectDir: { type: 'string' },
  },
  required: ['kind', 'sessionId', 'taskId', 'label'],
}

function render(_args, value) {
  return [{ type: 'text', text: JSON.stringify(value) }]
}

/** 只读工具把发起会话带给 Control；UI/Remote 不带，Control 保持原行为。 */
function actorParams(exec, params = new URLSearchParams()) {
  const actor = exec.agent?.session?.id
  if (actor !== undefined) params.set('actorSessionId', actor)
  return params
}

function mainDispatchRegistry(ctx) {
  return typeof ctx.get === 'function' ? ctx.get('mossMainDispatch') : undefined
}

function withQuery(path, params) {
  const query = params.toString()
  return query === '' ? path : `${path}?${query}`
}

function taskCreateTool(ctx) {
  return {
  name: 'task_create',
  description: '创建一个项目（仅主会话可用）。调用会弹出确认卡片，用户确认后创建并返回项目；用户取消、过期或失败时返回错误，本轮继续。本地项目目录由系统按最终项目名称自动生成。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {
      title: { type: 'string', description: '项目名称，用户一眼能看懂要做什么' },
      description: {
        type: 'string',
        description: '项目描述：要解决什么、做到什么算完成；最多 8000 字符，可选',
      },
      node: {
        type: 'string',
        description: '可选运行节点（节点 id 或名称；缺省按默认节点偏好/服务器）',
      },
    },
    required: ['title'],
  },
  output: { schema: TASK_OUTPUT, render },
  async execute(args, exec) {
    const title = requireText(args?.title, 'title')
    const description = optionalText(args?.description, 'description')
    const node = optionalText(args?.node ?? args?.nodeId, 'node')
    if (exec.agent?.session === undefined) {
      fail('E_NO_SESSION', 'task_create 必须由 Agent 会话调用')
    }
    const proposal = await request('POST', '/moss/web/confirmations', {
      mainSessionId: exec.agent.session.id,
      kind: 'create_project',
      target: {
        title,
        ...description === undefined ? {} : { description },
        ...node === undefined ? {} : { nodeId: node },
      },
    }, exec.signal)
    const confirmed = await waitForConfirmation(proposal, exec.agent.session.id, exec)
    const result = confirmed.result ?? {}
    const taskId = result.taskId ?? confirmed.proposedTaskId
    if (typeof taskId !== 'string' || taskId === '') {
      fail('E_BAD_RESPONSE', '创建项目没有返回 taskId')
    }
    let task
    try {
      task = await request(
        'GET',
        withQuery(`/moss/web/tasks/${encodeURIComponent(taskId)}`, actorParams(exec)),
        undefined,
        exec.signal,
      )
    } catch {
      task = undefined
    }
    if (task !== undefined) {
      ctx.get?.('mossPromptData')?.setTask?.(task)
    }
    const nodeId = task?.nodeId ?? result.nodeId
    const nodeName = task?.node?.name ?? confirmed.nodeName
    const projectDir = task?.projectDir ?? result.projectDir ?? confirmed.projectDir
    return {
      taskId,
      title: task?.title ?? confirmed.title ?? title,
      archived: false,
      relativePath: task?.relativePath ?? `tasks/${taskId}`,
      ...(typeof nodeId === 'string' && nodeId !== '' ? { nodeId } : {}),
      ...(typeof nodeName === 'string' && nodeName !== '' ? { nodeName } : {}),
      ...(typeof projectDir === 'string' && projectDir !== ''
        ? { projectDir } : {}),
    }
  },
  }
}

function taskUpdateTool(ctx) {
  return {
  name: 'task_update',
  description: '更新项目的名称、描述或项目提示词；archived 用来归档或恢复。仅主会话可用，项目没有工作流状态。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {
      taskId: { type: 'string', description: '要更新的项目 id' },
      title: { type: 'string' },
      description: { type: 'string', description: '项目描述；传空串清空' },
      instructions: { type: 'string', description: '项目提示词；传空串清空' },
      archived: { type: 'boolean', description: 'true 归档，false 恢复' },
    },
    required: ['taskId'],
  },
  output: { schema: TASK_OUTPUT, render },
  async execute(args, exec) {
    const taskId = requireText(args?.taskId, 'taskId')
    const body = {}
    // 显式传空串表示清空；未传字段保持不动，与 Control PATCH 语义一致。
    for (const field of ['title', 'description', 'instructions']) {
      if (args?.[field] === undefined) continue
      if (typeof args[field] !== 'string') {
        fail('E_BAD_ARGS', `${field} 必须是字符串`)
      }
      const value = args[field].trim()
      if (field === 'title' && value === '') {
        fail('E_BAD_ARGS', 'title 不能为空')
      }
      body[field] = value
    }
    if (args?.archived !== undefined) {
      if (typeof args.archived !== 'boolean') fail('E_BAD_ARGS', 'archived 必须是布尔值')
      body.archived = args.archived
    }
    if (Object.keys(body).length === 0) {
      fail('E_BAD_ARGS', 'task_update 至少需要一个要更新的字段')
    }
    const actorSessionId = exec.agent?.session?.id
    if (actorSessionId !== undefined) body.actorSessionId = actorSessionId
    const task = await request(
      'PATCH', `/moss/web/tasks/${encodeURIComponent(taskId)}`, body, exec.signal)
    ctx.get?.('mossPromptData')?.setTask?.(task)
    return taskSummary(task)
  },
  }
}

/** 项目会话的 cwd 就是项目目录，与人创建（v15）一致。 */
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

async function bestEffort(ctx, label, run) {
  try {
    return await run()
  } catch (error) {
    ctx.logger.warn(`moss-task-tools: ${label} failed: ${error?.message ?? error}`)
    return undefined
  }
}

async function spawnEvent(ctx, sessionId, taskId, type, payload, signal) {
  await bestEffort(ctx, `${type} event`, () => request('POST', '/moss/web/events', {
    sessionId,
    taskId,
    type,
    payload,
  }, signal))
}

function attentionFor(ctx, producer) {
  const service = ctx.get('mossAttention')
  if (service === undefined) return undefined
  return service.forProducer(producer)
}

function truncate(value, max) {
  if (typeof value !== 'string') return undefined
  return value.length <= max ? value : value.slice(0, max)
}

async function openApprovalAttention(ctx, taskId, sessionId, childId, label, brief, signal) {
  const attention = attentionFor(ctx, 'moss.approval')
  if (attention === undefined) return undefined
  try {
    const item = await attention.emit({
      kind: 'APPROVAL',
      title: truncate(`批准创建会话：${label}`, 200),
      body: truncate(brief, 4000),
      refs: { taskId, sessionId },
      actions: [{ id: 'open', label: '去审批', target: 'main' }],
      dismissible: false,
      dedupeKey: `approval:${childId}`,
    }, signal)
    return typeof item.attentionId === 'string' ? item.attentionId : undefined
  } catch (error) {
    // 角色越权是硬失败：不弹审批、不写事件；只有暂时性错误才降级。
    if (error?.code === 'E_NOT_MAIN_SESSION'
        || error?.statusCode === 401 || error?.statusCode === 403) {
      throw error
    }
    ctx.logger.warn(`moss-task-tools: approval attention create failed: ${error?.message ?? error}`)
    return undefined
  }
}

async function resolveAttentionQuietly(ctx, attentionId, state, reason, signal) {
  if (attentionId === undefined) return
  const attention = attentionFor(ctx, 'moss.approval')
  if (attention === undefined) return
  await bestEffort(ctx, `attention ${state}`,
    () => attention.transition(attentionId, state, reason, signal))
}

function sessionSpawnTool(ctx) {
  return {
  name: 'session_spawn',
  description: '在一个项目里启动新的项目会话（仅主会话可用）。调用会弹出确认卡片，用户确认后创建并派发会话；用户取消、过期或失败时返回错误，本轮继续。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {
      taskId: { type: 'string', description: '项目会话归属的项目 id' },
      label: { type: 'string', description: '项目会话标题，显示在项目下面' },
      brief: { type: 'string', description: '交给项目会话的完整项目说明' },
    },
    required: ['taskId', 'label', 'brief'],
  },
  output: { schema: SPAWN_OUTPUT, render },
  async execute(args, exec) {
    const taskId = requireText(args?.taskId, 'taskId')
    const label = requireText(args?.label, 'label')
    const brief = requireText(args?.brief, 'brief')
    if (exec.agent?.session === undefined) {
      fail('E_NO_SESSION', 'session_spawn 必须由 Agent 会话调用')
    }
    const proposal = await request('POST', '/moss/web/confirmations', {
      mainSessionId: exec.agent.session.id,
      kind: 'new_session',
      target: { taskId, label, brief },
    }, exec.signal)
    const confirmed = await waitForConfirmation(proposal, exec.agent.session.id, exec)
    const result = confirmed.result ?? {}
    const sessionId = result.sessionId ?? confirmed.proposedSessionId
    if (typeof sessionId !== 'string' || sessionId === '') {
      fail('E_BAD_RESPONSE', '创建项目会话没有返回 sessionId')
    }
    const assignmentId = result.assignmentId ?? confirmed.assignmentId
    const nodeId = result.nodeId ?? confirmed.nodeId
    const projectDir = result.projectDir ?? confirmed.projectDir
    return {
      kind: 'activation',
      sessionId,
      taskId: result.taskId ?? confirmed.taskId ?? taskId,
      label: confirmed.label ?? label,
      ...(typeof assignmentId === 'string' && assignmentId !== ''
        ? { assignmentId } : {}),
      ...(typeof nodeId === 'string' && nodeId !== '' ? { nodeId } : {}),
      ...(typeof projectDir === 'string' && projectDir !== ''
        ? { projectDir } : {}),
    }
  },
  }
}

function nodeListTool(_ctx) {
  return {
  name: 'node_list',
  description: '列出当前账号可用的运行节点（服务器与本地节点）及其状态、Moss 主目录和新建项目默认节点偏好。仅主会话可用；用于在创建项目/会话方案前确认节点名称与在线状态。',
  parameters: {
    type: 'object',
    additionalProperties: false,
    properties: {},
  },
  output: { schema: { type: 'object' }, render },
  async execute(_args, exec) {
    return request('GET', withQuery('/moss/web/nodes', actorParams(exec)), undefined, exec.signal)
  },
  }
}

function taskListTool(_ctx) {
  return {
    name: 'task_list',
    description: '列出当前用户的项目（默认不含已归档）。仅主会话可用；工具自动带上发起会话，项目会话调用会被 Control 拒绝。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        archived: {
          type: 'string',
          enum: ['hide', 'only', 'all'],
          description: '默认 hide；only 只看归档，all 全部',
        },
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: { tasks: { type: 'array', items: { type: 'object' } } },
        required: ['tasks'],
      },
      render,
    },
    async execute(args, exec) {
      const archived = optionalText(args?.archived, 'archived') ?? 'hide'
      const params = actorParams(exec, new URLSearchParams({
        archived: archived.toLowerCase(),
      }))
      return request('GET', withQuery('/moss/web/tasks', params), undefined, exec.signal)
    },
  }
}

function taskGetTool(_ctx) {
  return {
    name: 'task_get',
    description: '读取一个项目的详情：项目描述、项目提示词、项目会话和结果包摘要。仅主会话可用；工具自动带上发起会话。结果是读取 ResultPack 的入口。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: { taskId: { type: 'string', description: '项目 id' } },
      required: ['taskId'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const taskId = requireText(args?.taskId, 'taskId')
      return request('GET',
        withQuery(`/moss/web/tasks/${encodeURIComponent(taskId)}`, actorParams(exec)),
        undefined, exec.signal)
    },
  }
}

function attentionListTool(_ctx) {
  return {
    name: 'attention_list',
    description: '列出当前用户未处理的待处理事项。仅主会话可用；主会话只读，不替用户做决定。',
    parameters: { type: 'object', additionalProperties: false, properties: {} },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: { attention: { type: 'array', items: { type: 'object' } } },
        required: ['attention'],
      },
      render,
    },
    async execute(_args, exec) {
      return request('GET',
        withQuery('/moss/web/attention', actorParams(exec)), undefined, exec.signal)
    },
  }
}

function resultSubmitTool(_ctx) {
  return {
    name: 'result_submit',
    description: '为当前项目会话提交结构化结果包：结论、产物、证据、待决问题、建议下一步。只能提交自己的 session；主会话与兄弟项目会话不能代交。结束时由主会话通过 task_get 读取。',
    parameters: {
      type: 'object',
      additionalProperties: false,
      properties: {
        taskId: { type: 'string', description: '项目 id' },
        sessionId: {
          type: 'string',
          description: '当前项目会话 id；可省略，省略时用当前会话 id。填了别的会话会被拒绝',
        },
        summary: { type: 'string', description: '一句话结论' },
        artifacts: {
          type: 'array',
          items: { type: 'string' },
          description: '产物相对路径，通常在项目 files/ 下',
        },
        evidence: { type: 'array', items: { type: 'string' } },
        openQuestions: { type: 'array', items: { type: 'string' } },
        nextSteps: { type: 'array', items: { type: 'string' } },
      },
      required: ['taskId', 'summary'],
    },
    output: { schema: { type: 'object' }, render },
    async execute(args, exec) {
      const taskId = requireText(args?.taskId, 'taskId')
      const summary = requireText(args?.summary, 'summary')
      const actorSessionId = exec.agent?.session?.id
      if (actorSessionId === undefined) {
        fail('E_NO_SESSION', 'result_submit 必须由项目会话调用')
      }
      // sessionId 可省略：从环境变量/提示里找自己的 id 对模型是额外负担，
      // 绑定事实是 exec.agent.session.id。显式写了别的会话仍然拒绝；
      // 先 trim，避免模型把 id 连同空白一起填进来时误报“代交”。
      const requestedSessionId = optionalText(args?.sessionId, 'sessionId')?.trim() || undefined
      if (requestedSessionId !== undefined && requestedSessionId !== actorSessionId) {
        fail('E_RESULT_SESSION_MISMATCH', '只能提交当前会话自己的结果包')
      }
      const sessionId = actorSessionId
      const body = { taskId, sessionId, actorSessionId, summary }
      for (const key of ['artifacts', 'evidence', 'openQuestions', 'nextSteps']) {
        const value = args?.[key]
        if (value === undefined) continue
        if (!Array.isArray(value)) fail('E_BAD_ARGS', `${key} 必须是数组`)
        body[key] = value.map(item => String(item))
      }
      return request('POST', '/moss/web/results', body, exec.signal)
    },
  }
}

export function apply(ctx) {
  const attention = attentionFor(ctx, 'moss.approval')
  if (attention !== undefined) {
    void ctx.get('mossAttention').register({
      producer: 'moss.approval',
      kinds: [{ kind: 'APPROVAL', defaultEnabled: true, ttlSeconds: null }],
    }).catch(error => {
      ctx.logger.warn(`moss-task-tools: approval register failed: ${error?.message ?? error}`)
    })
  }
  for (const build of [
    taskCreateTool, taskUpdateTool, sessionSpawnTool,
    nodeListTool, taskListTool, taskGetTool, attentionListTool,
    resultSubmitTool,
  ]) {
    ctx.effect(() => ctx.tools.register(build(ctx)))
  }
}
