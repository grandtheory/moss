import { createHash, randomBytes } from 'node:crypto'
import { appendFileSync, mkdirSync } from 'node:fs'
import { dirname } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

export { delay }

export function parseArgs(argv) {
  const out = {}
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (!arg.startsWith('--')) continue
    const eq = arg.indexOf('=')
    if (eq > 2) {
      out[arg.slice(2, eq)] = arg.slice(eq + 1)
    } else {
      const next = argv[i + 1]
      if (next !== undefined && !next.startsWith('--')) {
        out[arg.slice(2)] = next
        i += 1
      } else {
        out[arg.slice(2)] = true
      }
    }
  }
  return out
}

export function makeId(prefix) {
  return `${prefix}_${randomBytes(9).toString('hex')}`
}

export function hashToken(token) {
  return createHash('sha256').update(token).digest('hex')
}

export function readJsonBody(req, limitBytes = 8 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = []
    let size = 0
    req.on('data', chunk => {
      size += chunk.length
      if (size > limitBytes) {
        reject(new Error('request body too large'))
        req.destroy()
        return
      }
      chunks.push(chunk)
    })
    req.on('end', () => {
      if (chunks.length === 0) {
        resolve(undefined)
        return
      }
      const text = Buffer.concat(chunks).toString('utf8')
      if (text.trim() === '') {
        resolve(undefined)
        return
      }
      try { resolve(JSON.parse(text)) } catch (error) { reject(error) }
    })
    req.on('error', reject)
  })
}

export function sendJson(res, status, value, headers = {}) {
  const body = JSON.stringify(value, null, 2)
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    ...headers,
  })
  res.end(body)
}

export function parseCookieHeader(header) {
  const out = {}
  if (typeof header !== 'string') return out
  for (const part of header.split(';')) {
    const eq = part.indexOf('=')
    if (eq < 0) continue
    const name = part.slice(0, eq).trim()
    if (name !== '') out[name] = decodeURIComponent(part.slice(eq + 1).trim())
  }
  return out
}

export function serializeCookie(name, value, options = {}) {
  const parts = [`${name}=${encodeURIComponent(value)}`]
  parts.push(`Path=${options.path ?? '/'}`)
  if (options.httpOnly !== false) parts.push('HttpOnly')
  if (options.secure === true) parts.push('Secure')
  if (options.sameSite) parts.push(`SameSite=${options.sameSite}`)
  if (options.maxAge !== undefined) parts.push(`Max-Age=${options.maxAge}`)
  return parts.join('; ')
}

export const REQUEST_HEADER_ALLOWLIST = new Set([
  'accept', 'accept-language', 'content-type', 'range',
  'if-none-match', 'if-modified-since', 'cache-control', 'user-agent',
])

export const RESPONSE_HEADER_SKIP = new Set([
  'set-cookie', 'connection', 'transfer-encoding', 'content-length',
  'keep-alive', 'proxy-authenticate', 'proxy-authorization', 'te',
  'trailer', 'upgrade', 'sec-websocket-accept', 'sec-websocket-extensions',
  'sec-websocket-key', 'sec-websocket-protocol', 'sec-websocket-version',
])

export function filterRequestHeaders(headers) {
  const out = {}
  for (const [name, value] of Object.entries(headers ?? {})) {
    if (value === undefined) continue
    if (REQUEST_HEADER_ALLOWLIST.has(name.toLowerCase())) out[name.toLowerCase()] = value
  }
  return out
}

export function filterResponseHeaders(headers) {
  const out = {}
  for (const [name, value] of Object.entries(headers ?? {})) {
    if (value === undefined) continue
    if (RESPONSE_HEADER_SKIP.has(name.toLowerCase())) continue
    out[name.toLowerCase()] = Array.isArray(value) ? value.join(', ') : String(value)
  }
  return out
}

export function makeLogger(filePath, label) {
  if (filePath) mkdirSync(dirname(filePath), { recursive: true })
  return function log(event, fields = {}) {
    const record = {
      ts: new Date().toISOString(),
      label,
      event,
      ...fields,
    }
    const line = JSON.stringify(record)
    if (filePath) appendFileSync(filePath, `${line}\n`)
    process.stdout.write(`${line}\n`)
  }
}

export function redactText(text) {
  return String(text)
    .replace(/token=[^&\s]+/gi, 'token=[redacted]')
    .replace(/Bearer\s+[A-Za-z0-9._~+/-]+=*/gi, 'Bearer [redacted]')
    .replace(/nodeToken["':\s]+[A-Za-z0-9._~+/-]+/gi, 'nodeToken=[redacted]')
    .replace(/nt_[A-Za-z0-9._~+/-]+/g, 'nt_[redacted]')
}

export function waitFor(predicate, timeoutMs, intervalMs = 50, label = 'condition') {
  const deadline = Date.now() + timeoutMs
  return new Promise((resolve, reject) => {
    const tick = () => {
      let value
      try { value = predicate() } catch (error) { reject(error); return }
      if (value) { resolve(value); return }
      if (Date.now() >= deadline) {
        reject(new Error(`timeout waiting for ${label}`))
        return
      }
      setTimeout(tick, intervalMs)
    }
    tick()
  })
}
