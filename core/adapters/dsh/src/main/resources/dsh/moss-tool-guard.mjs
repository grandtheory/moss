// Moss Tool Guard 的 DSH 执行前适配器。
//
// 挂在 tools/execute（around dispatch），位于 DSH 自己的 pre-execute/guards/审批
// 之后、工具体之前：DSH 的 self-consent 不会被 Moss 抢走，而 Moss 的 allow/deny
// 是工具体执行前的最后一道门。任何无法确认的失败都抛错，让工具体不执行。

import { createHash } from 'node:crypto'
import { writeFileSync } from 'node:fs'

export const name = 'moss-tool-guard'
export const inject = ['tools']

const URL_ENV = 'MOSS_TOOL_GUARD_URL'
const TOKEN_ENV = 'MOSS_TOOL_GUARD_TOKEN'
const SESSION_ENV = 'MOSS_TOOL_GUARD_SESSION_ID'
const TIMEOUT_ENV = 'MOSS_TOOL_GUARD_TIMEOUT_MS'
const READY_ENV = 'MOSS_TOOL_GUARD_READY_FILE'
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
  const base = process.env[URL_ENV]
  const token = process.env[TOKEN_ENV]
  const sessionId = process.env[SESSION_ENV]
  if (!base || !token || !sessionId) {
    fail('E_CONFIG', 'Moss Tool Guard 缺少 URL、token 或 session')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'Moss Tool Guard URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'Moss Tool Guard 只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token, sessionId }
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
// 网关启动 DSH 时同时设置 HOME 与 MOSS_WORKSPACE_PATH；两者不一致时不要改写，
// 避免把授权记录成 DSH 从未访问的位置。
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
    const rest = value.slice(1).replace(/^\/+/, '')
    return rest === '' || rest === '.' ? null : rest
  }
  return value
}

function pathOf(tool, args) {
  if (!args || typeof args !== 'object' || Array.isArray(args)) {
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

function markReady(sessionId) {
  const file = process.env[READY_ENV]
  if (!file) {
    return
  }
  try {
    writeFileSync(file, sessionId, { encoding: 'utf8', mode: 0o600 })
  } catch {
    fail('E_READY', 'Moss Tool Guard 无法写入就绪标记')
  }
}

function toolCallIdOf(runtimeSessionId, exec) {
  const actorSessionId = exec.agent && exec.agent.id
  if (typeof actorSessionId !== 'string' || actorSessionId === '') {
    fail('E_NO_SESSION', 'Moss Tool Guard 无法解析 DSH session')
  }
  if (exec.callId === undefined || exec.callId === null
      || String(exec.callId).trim() === '') {
    fail('E_CALL_ID', 'Moss Tool Guard 无法解析 DSH toolCallId')
  }
  // Subagent/PTC 会在同一个 Runtime 里产生子 session；token 与 turn 账本绑的是
  // 根 session，所以子调用的身份仍上报根 session，并用子 session 前缀保证 call id 不撞。
  return actorSessionId === runtimeSessionId
    ? String(exec.callId)
    : actorSessionId + ':' + String(exec.callId)
}

async function authorize(base, token, runtimeSessionId, exec, millis) {
  const body = {
    sessionId: runtimeSessionId,
    toolCallId: toolCallIdOf(runtimeSessionId, exec),
    tool: String(exec.name),
    path: pathOf(String(exec.name), exec.arguments),
    argsDigest: digest(exec.arguments),
  }
  const response = await post(base, token, '/moss/tools/authorize', body, exec.signal, millis)
  const decision = response.decision
  if (decision === 'allow') {
    if (typeof response.authorizationId !== 'string' || response.authorizationId === '') {
      fail('E_BAD_RESPONSE', 'Moss Tool Guard allow 缺少 authorizationId')
    }
    return response.authorizationId
  }
  if (decision === 'ask') {
    fail('E_APPROVAL_NOT_ENABLED', 'Moss Tool Guard 审批未启用')
  }
  const reason = typeof response.reason === 'string' ? response.reason : 'E_DENIED'
  fail(reason, 'Moss Tool Guard 拒绝: ' + reason)
}

async function dispatched(base, token, runtimeSessionId, exec, authorizationId, millis) {
  const response = await post(base, token, '/moss/tools/dispatched', {
    authorizationId,
    toolCallId: toolCallIdOf(runtimeSessionId, exec),
  }, exec.signal, millis)
  if (response.dispatched !== true) {
    fail('E_DISPATCH', 'Moss Tool Guard 派发标记失败')
  }
}

export function apply(ctx) {
  const { base, token, sessionId } = endpoint()
  const millis = timeoutMs()

  ctx.on('tools/execute', async (exec, next) => {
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
    const authorizationId = await authorize(base, token, sessionId, exec, millis)
    await dispatched(base, token, sessionId, exec, authorizationId, millis)
    return next()
  })
  markReady(sessionId)
}
