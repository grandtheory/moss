// moss-attention：待处理 inbox 的 DSH 服务插件。
//
// 其他插件 `inject: ['mossAttention']`，用 `ctx.get('mossAttention')` 拿到
// 本服务；不要相对路径 import，也不要改全局配置。服务统一拥有 Control
// HTTP、Bearer token、超时、producer 注入、默认 session 与 best-effort 迁移。

export const name = 'moss-attention'

const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const SESSION_ENV = 'MOSS_ATTENTION_SESSION_ID'
const FALLBACK_SESSION_ENV = 'MOSS_TOOL_GUARD_SESSION_ID'
const DEFAULT_TIMEOUT_MS = 5000

class MossAttentionError extends Error {
  constructor(code, message) {
    super(message)
    this.name = 'MossAttentionError'
    this.code = code
  }
}

function fail(code, message) {
  throw new MossAttentionError(code, message)
}

function endpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[TOKEN_ENV]
  if (!base || !token) {
    fail('E_CONFIG', 'moss-attention 缺少 Control URL 或 token')
  }
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    fail('E_CONFIG', 'moss-attention Control URL 不合法')
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    fail('E_CONFIG', 'moss-attention 只接受 127.0.0.1 回环 HTTP')
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function runtimeSessionId() {
  return process.env[SESSION_ENV] ?? process.env[FALLBACK_SESSION_ENV]
}

function timeoutSignal(signal, millis) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(new Error('moss-attention 超时')), millis)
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

function createAttentionService(ctx) {
  async function call(method, path, body, signal) {
    const { base, token } = endpoint()
    const timeout = Number(process.env.MOSS_ATTENTION_TIMEOUT_MS)
    const timed = timeoutSignal(signal,
      Number.isFinite(timeout) && timeout > 0 ? timeout : DEFAULT_TIMEOUT_MS)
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
        const failure = new MossAttentionError(
          code, `Moss Control ${method} ${path} 失败: ${response.status}`)
        failure.statusCode = response.status
        throw failure
      }
      if (response.status === 204) return {}
      if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
        fail('E_BAD_RESPONSE', `Moss Control ${method} ${path} 返回非法 JSON`)
      }
      return parsed
    } catch (error) {
      if (error instanceof MossAttentionError) throw error
      if (signal?.aborted) fail('E_CANCELLED', 'moss-attention 调用已取消')
      fail('E_UNAVAILABLE', 'Moss Control 不可达或超时')
    } finally {
      timed.close()
    }
  }

  async function register({ producer, kinds }, signal) {
    if (typeof producer !== 'string' || !Array.isArray(kinds) || kinds.length === 0) {
      fail('E_BAD_ARGS', 'register 需要 producer 与至少一个 kind')
    }
    return call('POST', '/moss/web/attention/producers', { producer, kinds }, signal)
  }

  function forProducer(producer) {
    if (typeof producer !== 'string' || producer.trim() === '') {
      fail('E_BAD_ARGS', 'forProducer 需要 producer')
    }

    function emit(envelope, signal) {
      const sessionId = envelope?.refs?.sessionId ?? runtimeSessionId()
      return call('POST', '/moss/web/attention', {
        ...envelope,
        schemaVersion: 1,
        producer,
        refs: {
          ...sessionId === undefined ? {} : { sessionId },
          ...(envelope?.refs ?? {}),
        },
      }, signal)
    }

    function transition(attentionId, to, reason, signal) {
      return call('POST',
        `/moss/web/attention/${encodeURIComponent(attentionId)}/transition`,
        { to, by: producer, ...reason === undefined ? {} : { reason } }, signal)
    }

    async function withAttention(envelope, run, { signal, bestEffort = true } = {}) {
      let item
      try {
        item = await emit(envelope, signal)
      } catch (error) {
        if (!bestEffort) throw error
        ctx.logger?.warn?.(`moss-attention: emit failed: ${error?.message ?? error}`)
        return run(signal)
      }
      try {
        const result = await run(signal)
        await transition(item.attentionId, 'RESOLVED', 'completed', signal).catch(failure => {
          ctx.logger?.warn?.(`moss-attention: resolve ${item.attentionId} failed: ${
            failure?.message ?? failure}`)
        })
        return result
      } catch (error) {
        await transition(item.attentionId, 'CANCELLED', 'failed', signal).catch(failure => {
          ctx.logger?.warn?.(`moss-attention: cancel ${item.attentionId} failed: ${
            failure?.message ?? failure}`)
        })
        throw error
      }
    }

    return { producer, emit, transition, withAttention }
  }

  return { register, forProducer }
}

export function apply(ctx) {
  ctx.provide('mossAttention', createAttentionService(ctx))
}
