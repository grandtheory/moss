// Moss Tool Guard 的 DSH Web 适配器。
//
// 挂在 tools/execute（around dispatch），位于 DSH 自己的 pre-execute/guards/审批
// 之后、工具体之前。一个 Host 内可以有多个 DSH session；这里沿
// session.header.parentSession 归到 root session，再向 Moss Web Control 申请。
// 任何无法确认的失败都抛错，让工具体不执行。

import { createHash } from 'node:crypto'

export const name = 'moss-tool-guard'
export const inject = ['tools', 'sessions']

const CONTROL_ENV = 'MOSS_WEB_CONTROL_URL'
const TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const ENABLED_ENV = 'MOSS_WEB_TOOL_GUARD'
const TIMEOUT_ENV = 'MOSS_TOOL_GUARD_TIMEOUT_MS'
const DEFAULT_TIMEOUT_MS = 3000

class MossToolGuardError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossToolGuardError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossToolGuardError(code, message)
}

function endpoint() {
  const base = process.env[CONTROL_ENV]
  const token = process.env[TOKEN_ENV]
  if (!base || !token) {
    fail('E_CONFIG', 'Moss Tool Guard 缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss Tool Guard Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss Tool Guard 只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function timeoutMs() {
  const raw = process.env[TIMEOUT_ENV]
  if (!raw) {
    return DEFAULT_TIMEOUT_MS
  }
  const value = Number.parseInt(raw, 10)
  if (!Number.isFinite(value) || value <= 0) {
    fail('E_CONFIG', 'MOSS_TOOL_GUARD_TIMEOUT_MS 必须是正整数')
  }
  return value
}

function canonical(value) {
  if (value === null) {
    return 'null'
  }
  if (Array.isArray(value)) {
    return '[' + value.map(canonical).join(',') + ']'
  }
  if (typeof value === 'object') {
    const keys = Object.keys(value).sort()
    return '{' + keys.map((key) => JSON.stringify(key) + ':' + canonical(value[key])).join(',') + '}'
  }
  const encoded = JSON.stringify(value)
  return encoded === undefined ? 'null' : encoded
}

function digest(args) {
  return 'sha256:' + createHash('sha256').update(canonical(args)).digest('hex')
}

// 只有 DSH 进程的 HOME 真的是 workspace 时，`~/x` 才是 workspace 里的 `x`。
// 隔离模式由 portal 同时设置 HOME 与 MOSS_WORKSPACE_PATH；staging 的 off 模式
// 继承 HOME，此时不要改写路径，避免把授权记录成 DSH 从未访问的位置。
function tildeIsWorkspace() {
  const workspace = process.env.MOSS_WORKSPACE_PATH
  return workspace !== undefined && workspace !== '' && process.env.HOME === workspace
}

function guardPath(value) {
  if (!tildeIsWorkspace()) {
    // DSH expands `~` to its own HOME, which is not the workspace here; report
    // no path so a tool that requires one fails closed instead of authorizing a
    // workspace path DSH will never write.
    return value === '~' || value.startsWith('~/') ? null : value
  }
  if (value === '~') {
    return null
  }
  if (value.startsWith('~/')) {
    // Strip the tilde and extra slashes; a bare root has no path argument to
    // check (the Java policy rejects the workspace root itself).
    const rest = value.slice(1).replace(/^\/+/, '')
    return rest === '' || rest === '.' ? null : rest
  }
  return value
}

function pathOf(tool, args) {
  if (!args || typeof args !== 'object' || Array.isArray(args)) {
    return null
  }
  // visualize 的 `path` 是 DSH_HOME 下插件持有的卡片文件，不是工作区路径；
  // 交给 Tool Guard 会误判为 E_PATH_ESCAPE。
  if (tool === 'visualize') {
    return null
  }
  if (typeof args.file_path === 'string' && args.file_path.trim() !== '') {
    return guardPath(args.file_path)
  }
  if (typeof args.path === 'string' && args.path.trim() !== '') {
    return guardPath(args.path)
  }
  if ((tool.startsWith('office_') || tool.startsWith('document_'))
      && typeof args.input === 'string' && args.input.trim() !== '') {
    return guardPath(args.input)
  }
  return null
}

function rootSession(ctx, session) {
  let current = session
  const seen = new Set()
  // Only subagent Sessions inherit their creator's authorization. Side
  // conversations and ordinary forks may also carry parentSession but are
  // promptable roots and must be authorized as themselves.
  while (current?.header?.origin === 'subagent'
      && current.header.parentSession !== undefined
      && !seen.has(current.id)) {
    seen.add(current.id)
    const parent = ctx.sessions?.get?.(current.header.parentSession)
    if (parent === undefined) break
    current = parent
  }
  return current
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('Moss Tool Guard timeout')), millis)
  const forward = () => controller.abort(signal.reason)
  if (signal.aborted) {
    forward()
  } else {
    signal.addEventListener('abort', forward, { once: true })
  }
  return {
    signal: controller.signal,
    close() {
      clearTimeout(timer)
      signal.removeEventListener('abort', forward)
    },
  }
}

async function post(base, token, path, body, signal, millis) {
  const timed = timeoutSignal(signal, millis)
  try {
    const response = await fetch(base + path, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: 'Bearer ' + token,
      },
      body: JSON.stringify(body),
      signal: timed.signal,
    })
    if (!response.ok) {
      fail('E_HTTP', 'Moss Tool Guard HTTP ' + response.status + ' ' + path)
    }
    let parsed
    try {
      parsed = await response.json()
    } catch {
      fail('E_BAD_RESPONSE', 'Moss Tool Guard 返回非法 JSON')
    }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      fail('E_BAD_RESPONSE', 'Moss Tool Guard 返回非对象')
    }
    return parsed
  } catch (error) {
    if (error instanceof MossToolGuardError) {
      throw error
    }
    fail('E_UNAVAILABLE', 'Moss Tool Guard 不可达或超时')
  } finally {
    timed.close()
  }
}

function toolCallIdOf(root, exec) {
  const actorSessionId = exec.agent?.session?.id
  if (typeof actorSessionId !== 'string' || actorSessionId === '') {
    fail('E_NO_SESSION', 'Moss Tool Guard 无法解析 DSH session')
  }
  if (exec.callId === undefined || exec.callId === null
      || String(exec.callId).trim() === '') {
    fail('E_CALL_ID', 'Moss Tool Guard 无法解析 DSH toolCallId')
  }
  return actorSessionId === root.id
    ? String(exec.callId)
    : actorSessionId + ':' + String(exec.callId)
}

async function authorize(base, token, root, exec, millis) {
  const response = await post(base, token, '/moss/web/tool/authorize', {
    sessionId: root.id,
    toolCallId: toolCallIdOf(root, exec),
    tool: String(exec.name),
    path: pathOf(String(exec.name), exec.arguments),
    argsDigest: digest(exec.arguments),
  }, exec.signal, millis)
  if (response.decision === 'allow') {
    if (typeof response.authorizationId !== 'string' || response.authorizationId === '') {
      fail('E_BAD_RESPONSE', 'Moss Tool Guard allow 缺少 authorizationId')
    }
    return response.authorizationId
  }
  if (response.decision === 'ask') {
    fail('E_APPROVAL_NOT_ENABLED', 'Moss Tool Guard 审批未启用')
  }
  const reason = typeof response.reason === 'string' ? response.reason : 'E_DENIED'
  fail(reason, 'Moss Tool Guard 拒绝: ' + reason)
}

async function dispatched(base, token, root, exec, authorizationId, millis) {
  const response = await post(base, token, '/moss/web/tool/dispatched', {
    sessionId: root.id,
    authorizationId,
    toolCallId: toolCallIdOf(root, exec),
  }, exec.signal, millis)
  if (response.dispatched !== true) {
    fail('E_DISPATCH', 'Moss Tool Guard 派发标记失败')
  }
}

// v14：Worker 只能由 session_spawn 创建。即使部署把 Tool Guard 关掉，也不能
// 让模型绕开归属、cwd 与用户审批直接开子会话。
const RAW_DELEGATION_TOOLS = new Set(['subagent', 'subagent_fork'])

export function apply(ctx) {
  const enabled = process.env[ENABLED_ENV] === 'on'
  let base
  let token
  let millis
  let configError
  if (enabled) {
    try {
      ({ base, token } = endpoint())
      millis = timeoutMs()
    } catch (error) {
      configError = error
    }
  }

  ctx.on('tools/execute', async (exec, next) => {
    if (typeof exec?.name === 'string' && RAW_DELEGATION_TOOLS.has(exec.name)) {
      fail('E_USE_AGENT_SPAWN', '一次性委派请用 subagent_spawn；项目会话请用 session_spawn')
    }
    if (!enabled) {
      return next()
    }
    if (configError !== undefined) {
      // 与 runtime 插件同理：apply 抛错不会让 DSH 停止，必须让这次调用失败。
      throw configError
    }
    if (exec.signal && exec.signal.aborted) {
      fail('E_CANCELLED', 'Moss Tool Guard 调用已取消')
    }
    if (typeof exec.name !== 'string' || exec.name.trim() === '') {
      fail('E_TOOL_NAME', 'Moss Tool Guard 无法解析 DSH tool name')
    }
    if (exec.arguments === null || typeof exec.arguments !== 'object'
        || Array.isArray(exec.arguments)) {
      fail('E_BAD_ARGS', 'Moss Tool Guard 的参数不是 JSON 对象')
    }
    const root = rootSession(ctx, exec.agent?.session)
    if (root === undefined) {
      fail('E_NO_SESSION', 'Moss Tool Guard 无法解析 root session')
    }
    const authorizationId = await authorize(base, token, root, exec, millis)
    await dispatched(base, token, root, exec, authorizationId, millis)
    return next()
  })
}
