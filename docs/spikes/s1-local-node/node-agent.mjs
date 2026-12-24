#!/usr/bin/env node
// S1 spike: moss node prototype.
//
// Responsibilities proved here:
// - outbound TLS WebSocket to the Portal Node Gateway (pairing, token auth,
//   heartbeat, command ack);
// - loopback-only Node Bridge accepting DSH Host plugin events/commands;
// - launching a stock DSH Web Host on 127.0.0.1 and exchanging its launch
//   token for a server-side cookie;
// - local SQLite command/event ledger with duplicate-command idempotence,
//   event outbox and reconnect probe;
// - reverse-tunnel target for Portal DSH HTTP/WS/SSE proxying.
//
// The spike does not implement the full v37 Assignment ledger or any
// arbitrary remote shell/file commands.

import { spawn } from 'node:child_process'
import { createWriteStream, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync, chmodSync, copyFileSync } from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import WebSocket, { WebSocketServer } from 'ws'

import {
  delay, filterRequestHeaders, filterResponseHeaders, makeId, makeLogger,
  parseArgs, readJsonBody, redactText, sendJson,
} from './lib/common.mjs'
import { NodeLedger } from './lib/ledger.mjs'
import {
  PROTOCOL, isWithinAnyRoot, requireId, validateDispatch,
} from './lib/protocol.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const args = parseArgs(process.argv.slice(2))
const runtimeDir = path.resolve(args['runtime-dir'] ?? path.join(here, '.runtime', 'node'))
const projectRoot = path.resolve(args['project-root'] ?? process.cwd())
const portalUrl = args['portal-url'] ?? 'wss://127.0.0.1:18090/node-gateway'
const caCertPath = args['tls-ca'] ? path.resolve(args['tls-ca']) : null
const nodeName = args['node-name'] ?? 's1-local-node'
const pairingCode = args['pairing-code'] ?? process.env.S1_PAIRING_CODE ?? undefined
const heartbeatMs = Number(args['heartbeat-ms'] ?? 1000)
const logFile = path.resolve(args['log-file'] ?? path.join(runtimeDir, 'node-agent.log'))
const allowedRoots = [projectRoot]
const log = makeLogger(logFile, `node:${nodeName}`)

mkdirSync(runtimeDir, { recursive: true })
mkdirSync(projectRoot, { recursive: true })
const ledgerPath = path.join(runtimeDir, 'node-ledger.sqlite')
const credentialPath = path.join(runtimeDir, 'credential.json')
const ledger = new NodeLedger(ledgerPath)

let nodeId = null
let nodeToken = null
let lastEventSeq = 0
let stopping = false
let portalSocket = null
let helloAcked = false
let hostBaseUrl = null
let hostLaunchUrl = null
let hostCookie = null
let hostProcess = null
let bridgeReady = false
let bridgeBaseUrl = null
let fixtureBaseUrl = null
let heartbeatTimer = null
let reconnectAttempt = 0
let currentConnectionId = 0
let sentThisConnection = new Set()
let commandWaiters = []
const activeProxyRequests = new Map()
const activeProxySockets = new Map()
const tunnelStats = {
  maxBufferedAmount: 0,
  httpRequests: 0,
  wsStreams: 0,
  sseChunks: 0,
  chunksSent: 0,
  bytesSent: 0,
}

if (existsSync(credentialPath)) {
  try {
    const credential = JSON.parse(readFileSync(credentialPath, 'utf8'))
    nodeId = credential.nodeId ?? null
    nodeToken = credential.nodeToken ?? null
  } catch {
    // ignore malformed credential; pairing code can still initialize a fresh node
  }
}

function saveCredential() {
  if (!nodeId || !nodeToken) return
  writeFileSync(credentialPath, JSON.stringify({ nodeId, nodeToken }, null, 2))
  chmodSync(credentialPath, 0o600)
}

function sendPortal(frame) {
  if (portalSocket !== null && portalSocket.readyState === WebSocket.OPEN) {
    portalSocket.send(JSON.stringify({ ...frame, nodeId: frame.nodeId ?? nodeId ?? undefined }))
    return true
  }
  return false
}

function wsSendWithBackpressure(ws, payload, onDrain) {
  tunnelStats.maxBufferedAmount = Math.max(tunnelStats.maxBufferedAmount, ws.bufferedAmount)
  return ws.send(payload, error => {
    if (error) return
    if (onDrain) onDrain()
  })
}

// ---------------------------------------------------------------------------
// Local fixture endpoint (used only to exercise SSE / large responses /
// backpressure through the same Portal tunnel; never exposed beyond loopback).
// ---------------------------------------------------------------------------
function startFixtureServer() {
  return new Promise(resolve => {
    const fixtureWss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 * 1024 })
    const server = http.createServer((req, res) => {
      const url = new URL(req.url, 'http://127.0.0.1')
      if (url.pathname === '/__s1/health') {
        sendJson(res, 200, { ok: true, node: nodeName, projectRoot })
        return
      }
      if (url.pathname === '/__s1/sse') {
        const count = Math.max(1, Math.min(1000, Number(url.searchParams.get('count') ?? 5)))
        const intervalMs = Math.max(10, Math.min(5000, Number(url.searchParams.get('intervalMs') ?? 120)))
        res.writeHead(200, {
          'content-type': 'text/event-stream; charset=utf-8',
          'cache-control': 'no-cache',
          connection: 'keep-alive',
          'x-accel-buffering': 'no',
        })
        res.write(': connected\n\n')
        let n = 0
        const timer = setInterval(() => {
          if (res.destroyed) { clearInterval(timer); return }
          n += 1
          res.write(`event: tick\ndata: ${JSON.stringify({ n, at: Date.now() })}\n\n`)
          if (n >= count) {
            clearInterval(timer)
            res.end()
          }
        }, intervalMs)
        res.on('close', () => clearInterval(timer))
        return
      }
      if (url.pathname === '/__s1/large') {
        const bytes = Math.max(1, Math.min(64 * 1024 * 1024, Number(url.searchParams.get('bytes') ?? 1024 * 1024)))
        const chunkSize = Math.max(1024, Math.min(64 * 1024, Number(url.searchParams.get('chunk') ?? 32 * 1024)))
        res.writeHead(200, {
          'content-type': 'application/octet-stream',
          'content-length': String(bytes),
          'cache-control': 'no-store',
        })
        let written = 0
        let seq = 0
        const writeMore = () => {
          while (written < bytes && !res.destroyed) {
            const size = Math.min(chunkSize, bytes - written)
            const chunk = Buffer.alloc(size, 0x41 + (seq % 26))
            written += size
            seq += 1
            if (!res.write(chunk)) {
              res.once('drain', writeMore)
              return
            }
          }
          if (!res.destroyed) res.end()
        }
        writeMore()
        return
      }
      if (url.pathname === '/__s1/echo') {
        const chunks = []
        req.on('data', chunk => chunks.push(chunk))
        req.on('end', () => {
          sendJson(res, 200, { ok: true, bytes: Buffer.concat(chunks).length })
        })
        return
      }
      sendJson(res, 404, { error: 'fixture-not-found', path: url.pathname })
    })
    server.on('upgrade', (req, socket, head) => {
      const url = new URL(req.url, 'http://127.0.0.1')
      if (url.pathname !== '/__s1/ws' && url.pathname !== '/__s1/ws-large') {
        socket.destroy()
        return
      }
      fixtureWss.handleUpgrade(req, socket, head, ws => {
        ws.on('message', (data, isBinary) => {
          if (url.pathname === '/__s1/ws-large') {
            const bytes = Math.max(1, Math.min(16 * 1024 * 1024, Number(url.searchParams.get('bytes') ?? 1024 * 1024)))
            ws.send(Buffer.alloc(bytes, 0x42), { binary: true })
            return
          }
          ws.send(data, { binary: isBinary })
        })
        ws.send(JSON.stringify({ type: 'fixture.ws.ready', path: url.pathname }))
      })
    })
    server.listen(0, '127.0.0.1', () => {
      const address = server.address()
      fixtureBaseUrl = `http://127.0.0.1:${address.port}`
      log('fixture.listening', { base: fixtureBaseUrl })
      resolve(server)
    })
  })
}

// ---------------------------------------------------------------------------
// Loopback-only Node Bridge (compatibility layer for local Host plugins).
// ---------------------------------------------------------------------------
function notifyCommandWaiters() {
  const waiters = commandWaiters
  commandWaiters = []
  for (const resolve of waiters) resolve()
}

async function waitForCommand(waitMs) {
  const deadline = Date.now() + waitMs
  while (!stopping) {
    const command = ledger.nextUndelivered()
    if (command) return command
    const remaining = deadline - Date.now()
    if (remaining <= 0) return undefined
    await new Promise(resolve => {
      commandWaiters.push(resolve)
      const timer = setTimeout(resolve, Math.min(remaining, 200))
      timer.unref?.()
    })
  }
  return undefined
}

function commandPromptText(command) {
  const parts = command.envelope?.parts ?? []
  return parts
    .filter(part => part?.type === 'text' && typeof part.text === 'string')
    .map(part => part.text)
    .join('\n')
    .trim()
}

function startBridgeServer() {
  return new Promise(resolve => {
    const server = http.createServer(async (req, res) => {
      const url = new URL(req.url, 'http://127.0.0.1')
      try {
        if (req.method === 'GET' && url.pathname === '/moss/web/bridge/health') {
          sendJson(res, 200, { ok: true, nodeName, nodeId, hostReady: bridgeReady, ledger: ledger.stats() })
          return
        }
        if (req.method === 'GET' && url.pathname === '/moss/web/bridge/status') {
          sendJson(res, 200, {
            ok: true, nodeId, hostReady: bridgeReady, stats: ledger.stats(),
            tunnelStats, connectionId: currentConnectionId,
          })
          return
        }
        if (req.method === 'POST' && url.pathname === '/moss/web/bridge/ready') {
          const body = await readJsonBody(req)
          bridgeReady = true
          log('bridge.host_ready', { pid: body?.pid, projectRoot: body?.projectRoot })
          sendJson(res, 200, { ok: true })
          return
        }
        if (req.method === 'GET' && url.pathname === '/moss/web/bridge/commands/next') {
          const waitMs = Math.max(0, Math.min(5000, Number(url.searchParams.get('waitMs') ?? 0)))
          const command = await waitForCommand(waitMs)
          if (!command) {
            res.writeHead(204)
            res.end()
            return
          }
          ledger.markDelivered(command.commandId)
          const text = commandPromptText(command)
          sendJson(res, 200, {
            commandId: command.commandId,
            assignmentId: command.assignmentId,
            requestId: command.requestId,
            messageId: command.messageId,
            leaseId: command.leaseId,
            nodeId: command.nodeId,
            sessionId: command.sessionId,
            projectRoot: command.projectRoot ?? projectRoot,
            text,
            envelope: command.envelope,
          })
          log('bridge.command_delivered', {
            commandId: command.commandId, assignmentId: command.assignmentId,
          })
          return
        }
        if (req.method === 'POST' && url.pathname === '/moss/web/bridge/command-result') {
          const body = await readJsonBody(req)
          const commandId = body?.commandId
          if (typeof commandId !== 'string') {
            sendJson(res, 400, { error: 'commandId required' })
            return
          }
          ledger.markCommandResult(commandId, {
            ok: body.ok === true,
            sessionId: body.sessionId ?? null,
            accepted: body.accepted === true,
            promptCalls: body.promptCalls,
            error: body.error ? redactText(body.error) : undefined,
          })
          log('bridge.command_result', {
            commandId, ok: body.ok === true, sessionId: body.sessionId ?? null,
            promptCalls: body.promptCalls, error: body.error ?? null,
          })
          if (body.ok !== true) {
            const frame = {
              type: 'assignment.report', assignmentId: body.assignmentId ?? null,
              requestId: body.requestId ?? null, messageId: body.messageId ?? null,
              commandId, sessionId: body.sessionId ?? null, nodeId,
              kind: 'failed', summary: `prompt rejected: ${redactText(body.error ?? 'unknown')}`,
              reasonKind: 'error',
              eventId: makeId('evt'),
            }
            ledger.enqueueEvent(frame, frame.eventId)
            flushOutbox()
          }
          sendJson(res, 200, { ok: true })
          return
        }
        if (req.method === 'POST' && url.pathname === '/moss/web/bridge/events') {
          const body = await readJsonBody(req)
          const event = body?.event
          const eventType = event?.type
          if (typeof body?.sessionId !== 'string' || typeof eventType !== 'string') {
            sendJson(res, 400, { error: 'sessionId and event.type required' })
            return
          }
          if (eventType !== 'turn/start' && eventType !== 'turn/end') {
            sendJson(res, 200, { ok: true, ignored: true })
            return
          }
          const commandId = body.commandId ?? null
          const command = commandId ? ledger.commandByAssignment(body.assignmentId) : undefined
          if (commandId && !command) {
            sendJson(res, 404, { error: 'command not found for event' })
            return
          }
          const sessionId = body.sessionId
          const turn = event?.data?.turn ?? null
          const reason = event?.data?.reason ?? null
          const reasonKind = body.reasonKind ?? reason?.kind ?? null
          const eventId = makeId('evt')
          const safeSession = sessionId.replace(/[^A-Za-z0-9_.@-]/g, '_')
          const seqPart = event?.seq ?? Date.now()
          lastEventSeq = Math.max(lastEventSeq, Number(event?.seq) || 0)
          const eventIds = []
          if (eventType === 'turn/start') {
            if (command) {
              ledger.markStarted(commandId, sessionId)
              const started = {
                type: 'assignment.started',
                commandId, assignmentId: command.assignmentId, requestId: command.requestId,
                messageId: command.messageId, nodeId, sessionId, turn,
                eventId: `evt_started_${safeSession}_${seqPart}`,
              }
              ledger.enqueueEvent(started, started.eventId)
              eventIds.push(started.eventId)
            }
            const turnEvent = {
              type: 'turn.event', eventId: `evt_turn_${safeSession}_${seqPart}`,
              commandId, assignmentId: command?.assignmentId ?? body.assignmentId ?? null,
              requestId: command?.requestId ?? body.requestId ?? null,
              messageId: command?.messageId ?? body.messageId ?? null,
              nodeId, sessionId,
              event: { type: 'turn/start', turn, seq: event?.seq, time: event?.time },
            }
            ledger.enqueueEvent(turnEvent, turnEvent.eventId)
            eventIds.push(turnEvent.eventId)
          } else {
            const kind = reasonKind === 'completed'
              ? 'ready' : reasonKind === 'aborted' ? 'dropped' : 'failed'
            const summary = typeof body.lastAssistantMessage === 'string' && body.lastAssistantMessage.trim() !== ''
              ? body.lastAssistantMessage.trim().slice(0, 500)
              : `turn ended: ${reasonKind ?? 'unknown'}`
            if (command) {
              const report = {
                type: 'assignment.report',
                commandId, assignmentId: command.assignmentId, requestId: command.requestId,
                messageId: command.messageId, nodeId, sessionId, turn,
                kind, summary, reasonKind, eventId: `evt_report_${safeSession}_${seqPart}`,
              }
              ledger.markReported(commandId, report)
              ledger.enqueueEvent(report, report.eventId)
              eventIds.push(report.eventId)
            }
            const turnEvent = {
              type: 'turn.event', eventId: `evt_turn_${safeSession}_${seqPart}`,
              commandId, assignmentId: command?.assignmentId ?? body.assignmentId ?? null,
              requestId: command?.requestId ?? body.requestId ?? null,
              messageId: command?.messageId ?? body.messageId ?? null,
              nodeId, sessionId,
              event: {
                type: 'turn/end', turn, seq: event?.seq, time: event?.time,
                reasonKind, summary: typeof body.lastAssistantMessage === 'string'
                  ? body.lastAssistantMessage.slice(0, 200) : undefined,
              },
            }
            ledger.enqueueEvent(turnEvent, turnEvent.eventId)
            eventIds.push(turnEvent.eventId)
          }
          log('bridge.turn_event', {
            sessionId, eventType, turn, seq: event?.seq, reasonKind,
            assignmentId: command?.assignmentId ?? body.assignmentId ?? null,
            eventIds,
          })
          flushOutbox()
          sendJson(res, 202, { accepted: true, eventIds })
          return
        }
        sendJson(res, 404, { error: 'bridge-route-not-found' })
      } catch (error) {
        log('bridge.error', { path: url.pathname, error: redactText(error?.message ?? String(error)) })
        if (!res.headersSent) sendJson(res, 400, { error: redactText(error?.message ?? String(error)) })
        else res.end()
      }
    })
    server.listen(0, '127.0.0.1', () => {
      const address = server.address()
      bridgeBaseUrl = `http://127.0.0.1:${address.port}`
      log('bridge.listening', { base: bridgeBaseUrl })
      resolve(server)
    })
  })
}

// ---------------------------------------------------------------------------
// Stock DSH profile + Host process (loopback only).
// ---------------------------------------------------------------------------
function resolveDshCommand() {
  if (process.env.DSH_CMD_JSON) {
    const parsed = JSON.parse(process.env.DSH_CMD_JSON)
    if (!Array.isArray(parsed) || parsed.length === 0) throw new Error('DSH_CMD_JSON must be a non-empty array')
    return parsed
  }
  if (process.env.DSH_BIN) return [process.env.DSH_BIN]
  const npxRoot = path.join(os.homedir(), '.npm', '_npx')
  if (existsSync(npxRoot)) {
    const candidates = []
    for (const dir of readdirSync(npxRoot)) {
      const bin = path.join(npxRoot, dir, 'node_modules', '.bin', 'dsh')
      if (existsSync(bin)) {
        const pkg = path.join(npxRoot, dir, 'node_modules', '@deepseek-ai', 'dsh', 'package.json')
        let version = ''
        try { version = JSON.parse(readFileSync(pkg, 'utf8')).version } catch { /* ignore */ }
        candidates.push({ bin, version, mtime: statSync(bin).mtimeMs })
      }
    }
    candidates.sort((a, b) => {
      const preferred = (v) => v === '0.2.3-alpha.2' ? 1 : 0
      return preferred(b.version) - preferred(a.version) || b.mtime - a.mtime
    })
    if (candidates.length > 0) return [candidates[0].bin]
  }
  return ['npx', '-y', '@deepseek-ai/dsh@0.2.3-alpha.2']
}

function installSpikeProfile(dshHome) {
  const profileDir = path.join(dshHome, 'profiles', 's1-spike')
  const pluginsDir = path.join(profileDir, 'plugins')
  mkdirSync(pluginsDir, { recursive: true })
  copyFileSync(path.join(here, 's1-node-bridge.mjs'), path.join(pluginsDir, 's1-node-bridge.mjs'))
  writeFileSync(path.join(profileDir, 'package.json'), JSON.stringify({
    name: 'dsh-profile-s1-spike',
    private: true,
    dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
  }, null, 2))
  writeFileSync(path.join(profileDir, 'cordis.patch.yml'), [
    '- insert:',
    '    - id: s1-node-bridge',
    '      name: ./plugins/s1-node-bridge.mjs',
    '',
  ].join('\n'))
  return profileDir
}

function childEnv(dshHome) {
  const env = {
    PATH: process.env.PATH ?? '',
    HOME: process.env.HOME ?? os.homedir(),
    TMPDIR: process.env.TMPDIR ?? os.tmpdir(),
    LANG: process.env.LANG ?? 'en_US.UTF-8',
    TERM: process.env.TERM ?? 'dumb',
    DSH_HOME: dshHome,
    S1_NODE_BRIDGE_URL: bridgeBaseUrl,
    S1_PROJECT_ROOT: projectRoot,
  }
  for (const key of [
    'DEEPSEEK_API_KEY', 'DEEPSEEK_BASE_URL', 'XIAOMI_API_KEY',
    'HTTPS_PROXY', 'HTTP_PROXY', 'NO_PROXY', 'NODE_EXTRA_CA_CERTS',
  ]) {
    if (process.env[key] !== undefined) env[key] = process.env[key]
  }
  return env
}

async function exchangeHostCookie(launchUrl) {
  const response = await fetch(launchUrl, { redirect: 'manual' })
  const raw = typeof response.headers.getSetCookie === 'function'
    ? response.headers.getSetCookie()
    : (response.headers.get('set-cookie') ? [response.headers.get('set-cookie')] : [])
  const cookies = raw.map(value => value.split(';', 2)[0].trim()).filter(Boolean)
  if (cookies.length === 0) {
    throw new Error(`DSH launch token exchange returned no cookie (HTTP ${response.status})`)
  }
  return cookies.join('; ')
}

function startDshHost(dshHome) {
  return new Promise((resolve, reject) => {
    const command = resolveDshCommand()
    const profileDir = installSpikeProfile(dshHome)
    const dshArgs = ['--profile', 's1-spike', '--no-open', '--host', '127.0.0.1', '--port', '0']
    log('host.spawning', {
      command: command[0], profileDir,
      args: dshArgs, allowedRoots,
    })
    const child = spawn(command[0], [...command.slice(1), ...dshArgs], {
      cwd: projectRoot,
      env: childEnv(dshHome),
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    hostProcess = child
    let settled = false
    let stdoutBuffer = ''
    let stderrBuffer = ''
    const onReady = async launchUrl => {
      if (settled) return
      settled = true
      try {
        const parsed = new URL(launchUrl)
        if (parsed.hostname !== '127.0.0.1') {
          throw new Error(`DSH Host must bind loopback, got ${parsed.hostname}`)
        }
        hostLaunchUrl = launchUrl
        hostBaseUrl = `${parsed.protocol}//${parsed.host}`
        hostCookie = await exchangeHostCookie(launchUrl)
        log('host.ready', {
          base: hostBaseUrl,
          cookieExchanged: true,
          token: '[redacted]',
        })
        resolve({ hostBaseUrl, launchUrl, cookie: hostCookie, child })
      } catch (error) {
        reject(error)
      }
    }
    child.stdout.on('data', chunk => {
      stdoutBuffer += chunk.toString('utf8')
      let index
      while ((index = stdoutBuffer.indexOf('\n')) >= 0) {
        const line = stdoutBuffer.slice(0, index).trimEnd()
        stdoutBuffer = stdoutBuffer.slice(index + 1)
        const match = /^dsh web: (http:\/\/\S+)$/.exec(line)
        if (match) {
          void onReady(match[1])
        } else if (line !== '') {
          log('host.stdout', { line: redactText(line).slice(0, 400) })
        }
      }
    })
    child.stderr.on('data', chunk => {
      stderrBuffer += chunk.toString('utf8')
      let index
      while ((index = stderrBuffer.indexOf('\n')) >= 0) {
        const line = stderrBuffer.slice(0, index).trimEnd()
        stderrBuffer = stderrBuffer.slice(index + 1)
        if (line !== '') log('host.stderr', { line: redactText(line).slice(0, 400) })
      }
    })
    child.on('exit', code => {
      log('host.exited', { code })
      if (!settled) {
        settled = true
        reject(new Error(`DSH Host exited before launch URL (code ${code})`))
      }
    })
    child.on('error', error => {
      if (!settled) {
        settled = true
        reject(error)
      }
    })
    setTimeout(() => {
      if (!settled) {
        settled = true
        reject(new Error('timeout waiting for DSH Host launch URL'))
      }
    }, 30000).unref()
  })
}

// ---------------------------------------------------------------------------
// Portal tunnel frame handlers.
// ---------------------------------------------------------------------------
function flushOutbox() {
  if (!portalSocket || portalSocket.readyState !== WebSocket.OPEN || !helloAcked) return
  for (const pending of ledger.pendingEvents(500)) {
    if (sentThisConnection.has(pending.eventId)) continue
    const frame = { ...pending.frame, eventId: pending.eventId, nodeId }
    sentThisConnection.add(pending.eventId)
    try {
      portalSocket.send(JSON.stringify(frame))
      ledger.markEventSent(pending.eventId)
    } catch (error) {
      sentThisConnection.delete(pending.eventId)
      log('outbox.send_failed', { eventId: pending.eventId, error: redactText(error.message) })
      return
    }
  }
}

function handleAssignmentDispatch(frame) {
  try {
    validateDispatch(frame)
  } catch (error) {
    log('dispatch.invalid', { commandId: frame?.commandId, error: error.message })
    const rejection = {
      type: 'assignment.rejected',
      commandId: frame?.commandId ?? null,
      assignmentId: frame?.assignmentId ?? null,
      requestId: frame?.requestId ?? null,
      messageId: frame?.messageId ?? null,
      nodeId: nodeId ?? frame?.nodeId ?? null,
      code: 'E_BAD_DISPATCH',
      message: error.message,
    }
    ledger.rejectCommand(frame ?? {}, rejection.code, rejection.message)
    sendPortal(rejection)
    return
  }
  if (frame.nodeId !== nodeId) {
    sendPortal({
      type: 'assignment.rejected', commandId: frame.commandId,
      assignmentId: frame.assignmentId, requestId: frame.requestId,
      messageId: frame.messageId, nodeId, code: 'E_NODE_MISMATCH',
      message: 'dispatch target node does not match connection',
    })
    return
  }
  const dispatchRoot = frame.projectRoot ?? projectRoot
  if (!isWithinAnyRoot(dispatchRoot, allowedRoots)) {
    ledger.rejectCommand(frame, 'E_OUTSIDE_ALLOWED_ROOT', `projectRoot outside allowed roots: ${dispatchRoot}`)
    sendPortal({
      type: 'assignment.rejected', commandId: frame.commandId,
      assignmentId: frame.assignmentId, requestId: frame.requestId,
      messageId: frame.messageId, nodeId, code: 'E_OUTSIDE_ALLOWED_ROOT',
      message: 'projectRoot outside allowed roots',
    })
    log('dispatch.rejected', { commandId: frame.commandId, code: 'E_OUTSIDE_ALLOWED_ROOT' })
    return
  }
  const normalizedFrame = { ...frame, projectRoot: dispatchRoot }
  const recorded = ledger.recordCommand(normalizedFrame)
  const accepted = {
    type: 'assignment.accepted',
    commandId: frame.commandId,
    assignmentId: frame.assignmentId,
    requestId: frame.requestId,
    messageId: frame.messageId,
    nodeId,
    duplicate: recorded.duplicate,
    persistedAt: recorded.command.receivedAt,
  }
  sendPortal(accepted)
  log('dispatch.accepted', {
    commandId: frame.commandId, assignmentId: frame.assignmentId,
    duplicate: recorded.duplicate, persisted: true,
  })
  if (!recorded.duplicate) notifyCommandWaiters()
}

function handleProbe(frame) {
  const ids = Array.isArray(frame.assignments)
    ? frame.assignments.map(item => typeof item === 'string' ? item : item?.assignmentId)
    : []
  const entries = ledger.probeEntries(ids)
  const result = {
    type: 'probe.result',
    probeId: frame.probeId,
    nodeId,
    entries,
  }
  ledger.recordProbe({ probeId: frame.probeId, request: frame, result })
  sendPortal(result)
  log('probe.result', { probeId: frame.probeId, entries: entries.map(e => ({
    assignmentId: e.assignmentId, known: e.known, state: e.state,
    executed: e.executed, eventCount: e.eventCount, reportKind: e.reportKind,
  })) })
}

function handleProxyHttpRequest(frame) {
  const target = frame.target === 'fixture' ? fixtureBaseUrl : hostBaseUrl
  if (!target) {
    sendPortal({ type: 'proxy.http.error', reqId: frame.reqId, message: 'local target not ready' })
    return
  }
  const url = new URL(`${frame.path}${frame.query ? `?${frame.query}` : ''}`, target)
  if (url.hostname !== '127.0.0.1') {
    sendPortal({ type: 'proxy.http.error', reqId: frame.reqId, message: 'non-loopback target refused' })
    return
  }
  const headers = filterRequestHeaders(frame.headers)
  if (frame.target !== 'fixture' && hostCookie) headers.cookie = hostCookie
  let body
  if (typeof frame.bodyBase64 === 'string' && frame.bodyBase64 !== '') {
    body = Buffer.from(frame.bodyBase64, 'base64')
    headers['content-length'] = String(body.length)
  }
  tunnelStats.httpRequests += 1
  const entry = { req: null, res: null, paused: false }
  const req = http.request(url, { method: frame.method, headers }, res => {
    entry.res = res
    const responseHeaders = filterResponseHeaders(res.headers)
    if ((res.headers['content-type'] ?? '').startsWith('text/event-stream')) {
      responseHeaders['cache-control'] = 'no-cache'
      responseHeaders['x-accel-buffering'] = 'no'
    }
    sendPortal({
      type: 'proxy.http.response.start', reqId: frame.reqId,
      status: res.statusCode, statusMessage: res.statusMessage,
      headers: responseHeaders,
    })
    let seq = 0
    let bytes = 0
    let paused = false
    const onDrain = () => {
      if (paused && !res.destroyed) {
        paused = false
        res.resume()
      }
    }
    res.on('data', chunk => {
      if (!portalSocket || portalSocket.readyState !== WebSocket.OPEN) {
        req.destroy()
        return
      }
      bytes += chunk.length
      tunnelStats.chunksSent += 1
      tunnelStats.bytesSent += chunk.length
      if ((res.headers['content-type'] ?? '').startsWith('text/event-stream')) {
        tunnelStats.sseChunks += 1
      }
      const payload = JSON.stringify({
        type: 'proxy.http.response.chunk', reqId: frame.reqId,
        seq: seq++, encoding: 'base64', data: chunk.toString('base64'),
      })
      const ok = wsSendWithBackpressure(portalSocket, payload, onDrain)
      if (!ok) {
        paused = true
        res.pause()
      }
    })
    res.on('end', () => {
      sendPortal({
        type: 'proxy.http.response.end', reqId: frame.reqId,
        bytes, chunks: seq,
      })
      activeProxyRequests.delete(frame.reqId)
    })
    res.on('error', error => {
      sendPortal({
        type: 'proxy.http.error', reqId: frame.reqId,
        message: redactText(error?.message ?? String(error)),
      })
      activeProxyRequests.delete(frame.reqId)
    })
  })
  entry.req = req
  activeProxyRequests.set(frame.reqId, entry)
  req.on('error', error => {
    activeProxyRequests.delete(frame.reqId)
    sendPortal({
      type: 'proxy.http.error', reqId: frame.reqId,
      message: redactText(error?.message ?? String(error)),
    })
  })
  if (body) req.write(body)
  req.end()
}

function handleProxyWsOpen(frame) {
  const fixtureTarget = frame.target === 'fixture' || frame.path.startsWith('/__s1/')
  const targetBase = fixtureTarget ? fixtureBaseUrl : hostBaseUrl
  if (!targetBase) {
    sendPortal({ type: 'proxy.ws.open.ack', streamId: frame.streamId, ok: false, message: 'local target not ready' })
    return
  }
  const base = new URL(targetBase)
  const wsUrl = `ws://127.0.0.1:${base.port}${frame.path}${frame.query ? `?${frame.query}` : ''}`
  const headers = {}
  if (!fixtureTarget && hostCookie) headers.Cookie = hostCookie
  headers.Origin = targetBase
  tunnelStats.wsStreams += 1
  const upstream = new WebSocket(wsUrl, {
    headers,
    perMessageDeflate: false,
    maxPayload: 64 * 1024 * 1024,
  })
  activeProxySockets.set(frame.streamId, upstream)
  let opened = false
  upstream.on('open', () => {
    opened = true
    sendPortal({ type: 'proxy.ws.open.ack', streamId: frame.streamId, ok: true })
    log('proxy.ws.open', { streamId: frame.streamId, path: frame.path })
  })
  upstream.on('message', (data, isBinary) => {
    const payload = JSON.stringify({
      type: 'proxy.ws.frame', streamId: frame.streamId, binary: isBinary,
      data: isBinary ? data.toString('base64') : data.toString('utf8'),
    })
    if (portalSocket && portalSocket.readyState === WebSocket.OPEN) {
      wsSendWithBackpressure(portalSocket, payload)
    }
  })
  upstream.on('close', (code, reason) => {
    activeProxySockets.delete(frame.streamId)
    if (opened) {
      sendPortal({
        type: 'proxy.ws.close', streamId: frame.streamId,
        code, reason: reason?.toString?.() ?? '',
      })
    } else {
      sendPortal({
        type: 'proxy.ws.open.ack', streamId: frame.streamId, ok: false,
        message: 'upstream closed before open',
      })
    }
  })
  upstream.on('error', error => {
    log('proxy.ws.error', { streamId: frame.streamId, error: redactText(error?.message ?? String(error)) })
    if (!opened) {
      sendPortal({
        type: 'proxy.ws.open.ack', streamId: frame.streamId, ok: false,
        message: redactText(error?.message ?? String(error)),
      })
    }
  })
}

function handlePortalFrame(frame) {
  switch (frame?.type) {
    case 'node.hello.ack':
      // handled by per-connection resolve in connectPortal; ignore duplicate here
      break
    case 'node.heartbeat.ack':
      break
    case 'assignment.dispatch':
      handleAssignmentDispatch(frame)
      break
    case 'probe':
      handleProbe(frame)
      break
    case 'event.ack':
      if (typeof frame.eventId === 'string') {
        ledger.ackEvent(frame.eventId)
      }
      break
    case 'proxy.http.request':
      handleProxyHttpRequest(frame)
      break
    case 'proxy.http.cancel': {
      const entry = activeProxyRequests.get(frame.reqId)
      if (entry) {
        entry.req?.destroy()
        activeProxyRequests.delete(frame.reqId)
      }
      break
    }
    case 'proxy.http.pause': {
      const entry = activeProxyRequests.get(frame.reqId)
      if (entry?.res && !entry.res.destroyed) {
        entry.paused = true
        entry.res.pause()
      }
      break
    }
    case 'proxy.http.resume': {
      const entry = activeProxyRequests.get(frame.reqId)
      if (entry?.res && !entry.res.destroyed) {
        entry.paused = false
        entry.res.resume()
      }
      break
    }
    case 'proxy.ws.open':
      handleProxyWsOpen(frame)
      break
    case 'proxy.ws.frame': {
      const ws = activeProxySockets.get(frame.streamId)
      if (!ws || ws.readyState !== WebSocket.OPEN) break
      const payload = frame.binary ? Buffer.from(frame.data, 'base64') : frame.data
      try { ws.send(payload, { binary: frame.binary === true }) } catch (error) {
        log('proxy.ws.send_failed', { streamId: frame.streamId, error: redactText(error.message) })
      }
      break
    }
    case 'proxy.ws.close': {
      const ws = activeProxySockets.get(frame.streamId)
      if (ws) {
        try { ws.close(frame.code ?? 1000, frame.reason ?? '') } catch { /* ignore */ }
      }
      break
    }
    default:
      log('portal.frame_unhandled', { type: frame?.type })
  }
}

function helloFrame() {
  const hello = {
    type: 'node.hello',
    protocol: PROTOCOL,
    nodeName,
    version: {
      spike: '0.1.0',
      moss: 'spike/s1-local-node',
      dsh: '0.2.3-alpha.2',
      node: process.version,
    },
    os: { platform: process.platform, arch: process.arch, release: os.release() },
    allowedRoots,
    capabilities: {
      models: ['deepseek-flash'],
      tools: ['bash', 'fs', 'fs-search'],
      slots: { max: 1 },
      dshHost: { loopbackOnly: true },
    },
    lastEventSeq,
    hostReady: bridgeReady,
    heartbeatMs,
  }
  if (nodeId && nodeToken) {
    hello.nodeId = nodeId
    hello.nodeToken = nodeToken
  } else if (pairingCode) {
    hello.pairingCode = pairingCode
  } else {
    throw new Error('no node credential and no pairing code')
  }
  return hello
}

function connectPortal() {
  if (stopping) return
  const options = {}
  if (caCertPath) options.ca = readFileSync(caCertPath)
  const socket = new WebSocket(portalUrl, options)
  portalSocket = socket
  helloAcked = false
  sentThisConnection = new Set()
  let helloResolved = false
  let helloResolve
  let helloReject
  const helloPromise = new Promise((resolve, reject) => { helloResolve = resolve; helloReject = reject })
  helloPromise.catch(() => {})

  socket.on('open', () => {
    try {
      const hello = helloFrame()
      socket.send(JSON.stringify(hello))
      log('portal.ws_open', {
        url: portalUrl, pairing: Boolean(hello.pairingCode),
        authenticated: Boolean(hello.nodeToken), allowedRoots,
      })
    } catch (error) {
      log('portal.hello_build_failed', { error: redactText(error.message) })
      socket.close(1011, 'hello failed')
      return
    }
  })

  const messageHandler = frame => {
    if (frame?.type === 'node.hello.ack') {
      if (!helloResolved) {
        helloResolved = true
        helloResolve(frame)
      }
      return
    }
    handlePortalFrame(frame)
  }
  socket.on('message', data => {
    let frame
    try { frame = JSON.parse(data.toString('utf8')) } catch {
      log('portal.invalid_json', { bytes: data.length })
      return
    }
    if (frame?.type === 'node.hello.ack') {
      messageHandler(frame)
      if (!helloAcked) {
        helloAcked = true
        reconnectAttempt = 0
        currentConnectionId += 1
        if (frame.nodeId) nodeId = frame.nodeId
        if (frame.nodeToken) {
          nodeToken = frame.nodeToken
          saveCredential()
        }
        if (frame.heartbeatMs !== undefined) {
          // use server hint for heartbeat cadence
          heartbeatIntervalMs = Math.max(250, Number(frame.heartbeatMs))
        }
        log('node.paired', {
          nodeId, reconnected: frame.reconnected === true,
          heartbeatMs: heartbeatIntervalMs, connectionId: currentConnectionId,
        })
        flushOutbox()
        sendHeartbeat()
      }
      return
    }
    try { messageHandler(frame) } catch (error) {
      log('portal.frame_error', { type: frame?.type, error: redactText(error.message) })
    }
  })
  socket.on('close', (code, reason) => {
    if (!helloResolved) {
      helloResolved = true
      helloReject(new Error(`portal socket closed before hello.ack (${code})`))
    }
    if (portalSocket === socket) portalSocket = null
    helloAcked = false
    sentThisConnection = new Set()
    log('portal.ws_closed', { code, reason: reason?.toString?.() ?? '', stopping })
    if (!stopping) scheduleReconnect()
  })
  socket.on('error', error => {
    log('portal.ws_error', { error: redactText(error?.message ?? String(error)) })
  })
  void helloPromise.catch(error => {
    log('portal.hello_failed', { error: redactText(error.message) })
    if (socket.readyState === WebSocket.OPEN) socket.close(1011, 'hello rejected')
  })
}

let heartbeatIntervalMs = heartbeatMs
let heartbeatSeq = 0
function sendHeartbeat() {
  if (!portalSocket || portalSocket.readyState !== WebSocket.OPEN || !helloAcked) return
  heartbeatSeq += 1
  sendPortal({
    type: 'node.heartbeat',
    seq: heartbeatSeq,
    sentAt: new Date().toISOString(),
    lastEventSeq,
    stats: {
      hostReady: bridgeReady,
      ledger: ledger.stats(),
      bufferedAmount: portalSocket.bufferedAmount,
    },
  })
}

function scheduleReconnect() {
  if (stopping) return
  reconnectAttempt += 1
  const delayMs = Math.min(3000, 250 * 2 ** Math.min(4, reconnectAttempt - 1))
  log('portal.reconnect_scheduled', { attempt: reconnectAttempt, delayMs })
  setTimeout(() => {
    if (!stopping) connectPortal()
  }, delayMs).unref?.()
}

function startHeartbeat() {
  if (heartbeatTimer) clearInterval(heartbeatTimer)
  heartbeatTimer = setInterval(sendHeartbeat, heartbeatMs)
  heartbeatTimer.unref?.()
}

function shutdown(exitCode = 0) {
  if (stopping) return
  stopping = true
  log('node.stopping', { code: exitCode })
  if (heartbeatTimer) clearInterval(heartbeatTimer)
  for (const entry of activeProxyRequests.values()) entry.req?.destroy()
  activeProxyRequests.clear()
  for (const ws of activeProxySockets.values()) {
    try { ws.close(1001, 'node stopping') } catch { /* ignore */ }
  }
  activeProxySockets.clear()
  if (portalSocket) {
    try { portalSocket.close(1000, 'node stopping') } catch { /* ignore */ }
  }
  if (hostProcess && hostProcess.exitCode === null) {
    hostProcess.kill('SIGTERM')
    setTimeout(() => {
      try { hostProcess?.kill('SIGKILL') } catch { /* ignore */ }
    }, 1500).unref?.()
  }
  ledger.close()
  setTimeout(() => process.exit(exitCode), 200).unref?.()
  // Keep event loop alive briefly for child termination; caller can kill if needed.
  process.exitCode = exitCode
}

process.on('SIGINT', () => shutdown(0))
process.on('SIGTERM', () => shutdown(0))

// ---------------------------------------------------------------------------
// Main.
// ---------------------------------------------------------------------------
async function main() {
  log('node.starting', {
    runtimeDir, projectRoot, allowedRoots, portalUrl,
    dshCommand: resolveDshCommand()[0],
    hasPairingCode: Boolean(pairingCode),
    hasCredential: Boolean(nodeId && nodeToken),
  })
  const fixtureServer = await startFixtureServer()
  const bridgeServer = await startBridgeServer()
  const dshHome = path.join(runtimeDir, 'dsh-home')
  mkdirSync(dshHome, { recursive: true })
  await startDshHost(dshHome)
  startHeartbeat()
  connectPortal()
  // keep references so graceful shutdown can close listeners
  process.on('exit', () => {
    try { bridgeServer.close() } catch { /* ignore */ }
    try { fixtureServer.close() } catch { /* ignore */ }
  })
}

main().catch(error => {
  log('node.fatal', { error: redactText(error?.stack ?? error?.message ?? String(error)) })
  shutdown(1)
})
