#!/usr/bin/env node
// S1 spike: minimal Portal Node Gateway + DSH reverse proxy harness.
//
// This is a spike harness, not the production Spring Portal. It intentionally
// mirrors the seams of the real Portal:
// - Node Registry + one-time pairing code -> node token (stored as SHA-256);
// - outbound Node WebSocket control channel (WSS) with hello/heartbeat/dispatch/
//   probe/event ack;
// - browser-facing DSH HTTP / SSE / WebSocket proxy routed through that same
//   outbound WSS tunnel (no inbound port on the Node);
// - one active-node cookie for experimenting with stock DSH multi-Host
//   switching under one Portal origin.
//
// It is loopback-only and uses a generated self-signed TLS CA for the WSS link.

import { timingSafeEqual } from 'node:crypto'
import { createWriteStream, existsSync, mkdirSync, readFileSync, writeFileSync, chmodSync } from 'node:fs'
import http from 'node:http'
import https from 'node:https'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import WebSocket, { WebSocketServer } from 'ws'

import {
  delay, filterRequestHeaders, filterResponseHeaders, hashToken, makeId, makeLogger,
  parseArgs, parseCookieHeader, readJsonBody, redactText, sendJson, serializeCookie,
  waitFor,
} from './lib/common.mjs'
import { PROTOCOL, makeEnvelope } from './lib/protocol.mjs'
import { ensureTls } from './lib/tls.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const args = parseArgs(process.argv.slice(2))
const runtimeDir = path.resolve(args['runtime-dir'] ?? path.join(here, '.runtime', 'portal'))
const port = Number(args.port ?? 18090)
const host = '127.0.0.1'
const logFile = path.resolve(args['log-file'] ?? path.join(runtimeDir, 'portal-gateway.log'))
const log = makeLogger(logFile, 'portal')
const ACTIVE_NODE_COOKIE = 'moss_s1_active_node'
const ACCESS_COOKIE = 'moss_s1_access'
const DEFAULT_HEARTBEAT_MS = 1000
const MAX_TUNNEL_PAYLOAD = 64 * 1024 * 1024
const WS_HIGH_WATER = 1024 * 1024
const listenHttp = args['listen-http'] === true || args['listen-http'] === 'true'
const accessToken = typeof args['access-token'] === 'string'
  ? args['access-token']
  : (process.env.S1_PORTAL_ACCESS_TOKEN ?? null)
const accessTokenHash = accessToken ? hashToken(accessToken) : null
const pairingCodeInput = typeof args['pairing-code'] === 'string'
  ? args['pairing-code']
  : (process.env.S1_PAIRING_CODE ?? null)

mkdirSync(runtimeDir, { recursive: true })
const tls = listenHttp
  ? null
  : args.cert && args.key
    ? {
        caCert: args.ca ? path.resolve(args.ca) : null,
        serverCert: path.resolve(args.cert),
        serverKey: path.resolve(args.key),
        certPem: readFileSync(path.resolve(args.cert), 'utf8'),
        keyPem: readFileSync(path.resolve(args.key), 'utf8'),
      }
    : ensureTls(runtimeDir)

function constantTimeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false
  try {
    return timingSafeEqual(Buffer.from(a, 'utf8'), Buffer.from(b, 'utf8'))
  } catch {
    return false
  }
}

function tokenMatches(candidate) {
  if (accessTokenHash === null) return true
  if (typeof candidate !== 'string' || candidate === '') return false
  return constantTimeEqualHex(hashToken(candidate), accessTokenHash)
}

function isAuthorized(req) {
  if (accessTokenHash === null) return true
  const headers = req.headers
  const authorization = headers.authorization
  if (typeof authorization === 'string' && authorization.startsWith('Bearer ')
      && tokenMatches(authorization.slice(7).trim())) {
    return true
  }
  if (tokenMatches(headers['x-moss-s1-access'])) return true
  const cookies = parseCookieHeader(headers.cookie)
  return constantTimeEqualHex(cookies[ACCESS_COOKIE], accessTokenHash)
}

const state = {
  nodes: new Map(),
  pairings: new Map(),
  assignments: new Map(),
  commands: new Map(),
  events: [],
  probes: new Map(),
  activeNodeId: args['default-node'] ?? null,
  pendingHttp: new Map(),
  browserWsStreams: new Map(),
  tunnelStats: {
    httpRequests: 0,
    httpChunks: 0,
    httpBytes: 0,
    wsStreams: 0,
    wsFrames: 0,
    wsBytes: 0,
    maxNodeBufferedAmount: 0,
    maxBrowserBufferedAmount: 0,
    cancelled: 0,
  },
}

function sanitizeState() {
  return {
    ts: new Date().toISOString(),
    activeNodeId: state.activeNodeId,
    nodes: [...state.nodes.values()].map(node => ({
      nodeId: node.nodeId,
      nodeName: node.nodeName,
      online: node.online,
      lastSeen: node.lastSeen,
      connectedAt: node.connectedAt,
      allowedRoots: node.allowedRoots,
      version: node.version,
      os: node.os,
      capabilities: node.capabilities,
      heartbeatCount: node.heartbeatCount,
      lastHeartbeatStats: node.lastHeartbeatStats,
      lastDisconnectReason: node.lastDisconnectReason,
    })),
    assignments: [...state.assignments.values()].map(assignment => ({
      assignmentId: assignment.assignmentId,
      requestId: assignment.requestId,
      messageId: assignment.messageId,
      nodeId: assignment.nodeId,
      commandId: assignment.commandId,
      leaseId: assignment.leaseId,
      sessionId: assignment.sessionId,
      status: assignment.status,
      createdAt: assignment.createdAt,
      acceptedAt: assignment.acceptedAt,
      startedAt: assignment.startedAt,
      reportedAt: assignment.reportedAt,
      duplicateAccepted: assignment.duplicateAccepted,
      rejected: assignment.rejected,
      report: assignment.report,
      turns: assignment.turns,
    })),
    probes: [...state.probes.values()].map(probe => ({
      probeId: probe.probeId,
      nodeId: probe.nodeId,
      assignmentIds: probe.assignmentIds,
      sentAt: probe.sentAt,
      answeredAt: probe.answeredAt,
      result: probe.result,
    })),
    events: state.events.slice(-200),
    tunnelStats: state.tunnelStats,
    pairingCount: state.pairings.size,
  }
}

function recordEvent(type, fields = {}) {
  const entry = { ts: new Date().toISOString(), type, ...fields }
  state.events.push(entry)
  if (state.events.length > 2000) state.events.splice(0, state.events.length - 2000)
  log(type, fields)
}

function pairingFile() {
  return path.join(runtimeDir, 'portal-pairing.json')
}

function createPairing(code) {
  const value = code ?? `PAIR-${makeId('s1').slice(3, 11).toUpperCase()}`
  const expiry = new Date(Date.now() + 15 * 60 * 1000).toISOString()
  state.pairings.set(value, { code: value, expiresAt: expiry, used: false })
  writeFileSync(pairingFile(), JSON.stringify({ pairingCode: value, expiresAt: expiry }, null, 2))
  chmodSync(pairingFile(), 0o600)
  recordEvent('pairing.created', { expiresAt: expiry, file: pairingFile() })
  return value
}

createPairing(pairingCodeInput)

function nodeForSocket(ws) {
  for (const node of state.nodes.values()) {
    if (node.ws === ws) return node
  }
  return null
}

function sendNode(node, frame) {
  if (!node?.ws || node.ws.readyState !== WebSocket.OPEN) return false
  const payload = JSON.stringify(frame)
  state.tunnelStats.maxNodeBufferedAmount = Math.max(
    state.tunnelStats.maxNodeBufferedAmount, node.ws.bufferedAmount)
  try {
    node.ws.send(payload)
    return true
  } catch (error) {
    recordEvent('node.send_failed', { nodeId: node.nodeId, error: redactText(error.message) })
    return false
  }
}

function pickNode(nodeId) {
  if (nodeId) return state.nodes.get(nodeId)
  if (state.activeNodeId && state.nodes.has(state.activeNodeId)) {
    return state.nodes.get(state.activeNodeId)
  }
  return [...state.nodes.values()].find(node => node.online) ?? null
}

function sendProbe(node, assignmentIds) {
  const probeId = makeId('probe')
  const ids = [...new Set(assignmentIds)]
  const probe = {
    probeId,
    nodeId: node.nodeId,
    assignmentIds: ids,
    sentAt: new Date().toISOString(),
    answeredAt: null,
    result: null,
  }
  state.probes.set(probeId, probe)
  sendNode(node, {
    type: 'probe', protocol: PROTOCOL, probeId, nodeId: node.nodeId,
    assignments: ids.map(assignmentId => {
      const assignment = state.assignments.get(assignmentId)
      return { assignmentId, requestId: assignment?.requestId, commandId: assignment?.commandId }
    }),
  })
  recordEvent('probe.sent', { probeId, nodeId: node.nodeId, assignments: ids.length })
  return probeId
}

// ---------------------------------------------------------------------------
// Node Gateway.
// ---------------------------------------------------------------------------
const nodeWss = new WebSocketServer({ noServer: true, maxPayload: MAX_TUNNEL_PAYLOAD })

function handleNodeHello(ws, frame) {
  if (frame.protocol !== PROTOCOL) {
    ws.send(JSON.stringify({
      type: 'node.hello.reject', protocol: PROTOCOL, code: 'E_PROTOCOL',
      message: `unsupported protocol: ${frame.protocol}`,
    }))
    ws.close(1008, 'protocol mismatch')
    recordEvent('node.hello_rejected', { code: 'E_PROTOCOL', protocol: frame.protocol })
    return
  }
  if (!Array.isArray(frame.allowedRoots) || frame.allowedRoots.length === 0) {
    ws.send(JSON.stringify({
      type: 'node.hello.reject', protocol: PROTOCOL, code: 'E_ALLOWED_ROOTS',
      message: 'allowedRoots required',
    }))
    ws.close(1008, 'allowedRoots required')
    return
  }
  let node
  let issuedToken = null
  let reconnected = false
  if (typeof frame.nodeId === 'string' && typeof frame.nodeToken === 'string') {
    const existing = state.nodes.get(frame.nodeId)
    if (!existing || existing.revokedAt) {
      ws.send(JSON.stringify({
        type: 'node.hello.reject', protocol: PROTOCOL, code: 'E_NODE_REVOKED',
        message: 'unknown or revoked node',
      }))
      ws.close(1008, 'unknown or revoked node')
      recordEvent('node.auth_rejected', { nodeId: frame.nodeId, code: 'E_NODE_REVOKED' })
      return
    }
    if (hashToken(frame.nodeToken) !== existing.nodeTokenHash) {
      ws.send(JSON.stringify({
        type: 'node.hello.reject', protocol: PROTOCOL, code: 'E_BAD_TOKEN',
        message: 'invalid node token',
      }))
      ws.close(1008, 'invalid node token')
      recordEvent('node.auth_rejected', { nodeId: frame.nodeId, code: 'E_BAD_TOKEN' })
      return
    }
    node = existing
    reconnected = true
  } else if (typeof frame.pairingCode === 'string') {
    const pairing = state.pairings.get(frame.pairingCode)
    if (!pairing || pairing.used || Date.parse(pairing.expiresAt) < Date.now()) {
      ws.send(JSON.stringify({
        type: 'node.hello.reject', protocol: PROTOCOL, code: 'E_PAIRING',
        message: 'pairing code invalid, used or expired',
      }))
      ws.close(1008, 'pairing code invalid, used or expired')
      recordEvent('node.auth_rejected', { code: 'E_PAIRING' })
      return
    }
    issuedToken = makeId('nt')
    node = {
      nodeId: makeId('node'),
      nodeTokenHash: hashToken(issuedToken),
      nodeName: frame.nodeName ?? 'unnamed-node',
      allowedRoots: frame.allowedRoots,
      version: frame.version ?? {},
      os: frame.os ?? {},
      capabilities: frame.capabilities ?? {},
      online: false,
      lastSeen: null,
      connectedAt: null,
      ws: null,
      heartbeatCount: 0,
      lastHeartbeatStats: null,
      lastDisconnectReason: null,
      revokedAt: null,
    }
    state.nodes.set(node.nodeId, node)
    pairing.used = true
    recordEvent('node.paired', { nodeId: node.nodeId, nodeName: node.nodeName })
  } else {
    ws.send(JSON.stringify({
      type: 'node.hello.reject', protocol: PROTOCOL, code: 'E_AUTH',
      message: 'nodeId+nodeToken or pairingCode required',
    }))
    ws.close(1008, 'authentication required')
    recordEvent('node.auth_rejected', { code: 'E_AUTH' })
    return
  }

  // Replacing an old socket for the same node is a reconnect.
  if (node.ws && node.ws !== ws && node.ws.readyState === WebSocket.OPEN) {
    node.lastDisconnectReason = 'replaced-by-reconnect'
    try { node.ws.close(1000, 'replaced by reconnect') } catch { /* ignore */ }
  }
  node.ws = ws
  node.online = true
  node.lastSeen = Date.now()
  node.connectedAt = new Date().toISOString()
  node.nodeName = frame.nodeName ?? node.nodeName
  node.allowedRoots = frame.allowedRoots ?? node.allowedRoots
  node.version = frame.version ?? node.version
  node.os = frame.os ?? node.os
  node.capabilities = frame.capabilities ?? node.capabilities
  node.heartbeatCount = 0
  node.lastHeartbeatStats = null
  node.lastDisconnectReason = null
  if (state.activeNodeId === null) state.activeNodeId = node.nodeId

  const ack = {
    type: 'node.hello.ack',
    protocol: PROTOCOL,
    nodeId: node.nodeId,
    reconnected,
    heartbeatMs: DEFAULT_HEARTBEAT_MS,
    serverTime: new Date().toISOString(),
    portal: 'moss-s1-portal-harness',
  }
  if (issuedToken) ack.nodeToken = issuedToken
  ws.send(JSON.stringify(ack))
  recordEvent(reconnected ? 'node.reconnected' : 'node.online', {
    nodeId: node.nodeId, nodeName: node.nodeName, allowedRoots: node.allowedRoots,
    version: node.version, heartbeatMs: DEFAULT_HEARTBEAT_MS,
  })
  const assignmentIds = [...state.assignments.values()]
    .filter(assignment => assignment.nodeId === node.nodeId)
    .map(assignment => assignment.assignmentId)
  if (assignmentIds.length > 0) {
    // Always probe after a (re)connect when there is node work to reconcile.
    sendProbe(node, assignmentIds)
  }
}

function handleNodeFrame(ws, frame) {
  const node = nodeForSocket(ws)
  if (!node && frame?.type !== 'node.hello') {
    recordEvent('node.frame_before_hello', { type: frame?.type })
    return
  }
  switch (frame?.type) {
    case 'node.hello':
      handleNodeHello(ws, frame)
      break
    case 'node.heartbeat':
      node.lastSeen = Date.now()
      node.heartbeatCount += 1
      node.lastHeartbeatStats = frame.stats ?? null
      sendNode(node, {
        type: 'node.heartbeat.ack', protocol: PROTOCOL,
        nodeId: node.nodeId, serverTime: new Date().toISOString(),
      })
      break
    case 'assignment.accepted': {
      const assignment = state.assignments.get(frame.assignmentId)
      if (assignment) {
        if (assignment.status === 'dispatched' || assignment.status === 'accepted') {
          assignment.status = 'accepted'
        }
        assignment.acceptedAt ??= frame.persistedAt ?? new Date().toISOString()
        assignment.duplicateAccepted = assignment.duplicateAccepted || frame.duplicate === true
      }
      recordEvent('assignment.accepted', {
        assignmentId: frame.assignmentId, commandId: frame.commandId,
        nodeId: node.nodeId, duplicate: frame.duplicate === true,
      })
      break
    }
    case 'assignment.started': {
      const assignment = state.assignments.get(frame.assignmentId)
      if (assignment) {
        assignment.status = 'started'
        assignment.startedAt = new Date().toISOString()
        assignment.sessionId = frame.sessionId ?? assignment.sessionId
      }
      recordEvent('assignment.started', {
        assignmentId: frame.assignmentId, commandId: frame.commandId,
        sessionId: frame.sessionId, turn: frame.turn, nodeId: node.nodeId,
      })
      break
    }
    case 'assignment.report': {
      const assignment = state.assignments.get(frame.assignmentId)
      const report = {
        kind: frame.kind, summary: frame.summary, reasonKind: frame.reasonKind,
        turn: frame.turn, sessionId: frame.sessionId,
        eventId: frame.eventId, receivedAt: new Date().toISOString(),
      }
      if (assignment) {
        assignment.status = 'reported'
        assignment.reportedAt = report.receivedAt
        assignment.sessionId = frame.sessionId ?? assignment.sessionId
        assignment.report = report
      }
      recordEvent('assignment.report', {
        assignmentId: frame.assignmentId, commandId: frame.commandId,
        sessionId: frame.sessionId, kind: frame.kind, summary: frame.summary,
      })
      break
    }
    case 'assignment.rejected': {
      const assignment = state.assignments.get(frame.assignmentId)
      if (assignment) {
        assignment.status = 'rejected'
        assignment.rejected = { code: frame.code, message: frame.message }
      }
      recordEvent('assignment.rejected', {
        assignmentId: frame.assignmentId, commandId: frame.commandId,
        code: frame.code, message: frame.message,
      })
      break
    }
    case 'turn.event': {
      const assignment = state.assignments.get(frame.assignmentId)
      if (assignment) {
        assignment.turns.push({
          type: frame.event?.type, turn: frame.event?.turn,
          seq: frame.event?.seq, time: frame.event?.time,
          reasonKind: frame.event?.reasonKind,
        })
      }
      recordEvent('turn.event', {
        assignmentId: frame.assignmentId, sessionId: frame.sessionId,
        event: frame.event?.type, turn: frame.event?.turn,
        seq: frame.event?.seq, reasonKind: frame.event?.reasonKind,
      })
      break
    }
    case 'probe.result': {
      const probe = state.probes.get(frame.probeId)
      if (probe) {
        probe.result = frame.entries
        probe.answeredAt = new Date().toISOString()
      }
      recordEvent('probe.result', {
        probeId: frame.probeId, nodeId: node.nodeId,
        entries: frame.entries,
      })
      break
    }
    case 'proxy.http.request':
    case 'proxy.http.cancel':
    case 'proxy.ws.open':
    case 'proxy.http.response.start':
    case 'proxy.http.response.chunk':
    case 'proxy.http.response.end':
    case 'proxy.http.error':
    case 'proxy.ws.open.ack':
    case 'proxy.ws.frame':
    case 'proxy.ws.close':
      handleNodeTunnelFrame(node, frame)
      break
    default:
      recordEvent('node.frame_unhandled', { type: frame?.type })
  }
  // Acknowledge outbox frames so the Node can stop resending them.
  if (typeof frame?.eventId === 'string'
      && ['turn.event', 'assignment.started', 'assignment.report', 'assignment.rejected'].includes(frame.type)) {
    sendNode(node, { type: 'event.ack', protocol: PROTOCOL, eventId: frame.eventId })
  }
}

nodeWss.on('connection', ws => {
  ws.on('message', data => {
    let frame
    try {
      frame = JSON.parse(data.toString('utf8'))
    } catch {
      recordEvent('node.invalid_json', { bytes: data.length })
      return
    }
    try {
      handleNodeFrame(ws, frame)
    } catch (error) {
      recordEvent('node.frame_error', { type: frame?.type, error: redactText(error.message) })
    }
  })
  ws.on('close', (code, reason) => {
    const node = nodeForSocket(ws)
    if (node) {
      node.online = false
      node.ws = null
      node.lastDisconnectReason = `${code}:${reason?.toString?.() ?? ''}`
      recordEvent('node.offline', { nodeId: node.nodeId, code, reason: reason?.toString?.() ?? '' })
    }
    for (const [reqId, pending] of state.pendingHttp) {
      if (pending.nodeId === node?.nodeId) {
        try {
          if (!pending.res.headersSent) pending.res.writeHead(502)
          pending.res.end('node disconnected')
        } catch { /* ignore */ }
        state.pendingHttp.delete(reqId)
      }
    }
    for (const [streamId, stream] of state.browserWsStreams) {
      if (stream.nodeId === node?.nodeId) {
        try { stream.browser.close(1011, 'node disconnected') } catch { /* ignore */ }
        state.browserWsStreams.delete(streamId)
      }
    }
  })
  ws.on('error', error => {
    recordEvent('node.ws_error', { error: redactText(error?.message ?? String(error)) })
  })
})

// Heartbeat liveness check: mark online=false when lastSeen is too old.
setInterval(() => {
  const now = Date.now()
  for (const node of state.nodes.values()) {
    if (node.online && node.lastSeen && now - node.lastSeen > DEFAULT_HEARTBEAT_MS * 5) {
      node.online = false
      node.lastDisconnectReason = 'heartbeat_timeout'
      recordEvent('node.heartbeat_timeout', { nodeId: node.nodeId })
    }
  }
}, 1000).unref?.()

// ---------------------------------------------------------------------------
// Tunnel proxy: Portal browser HTTP / WS / SSE -> Node local Host (or fixture).
// ---------------------------------------------------------------------------
function targetForPath(urlPath) {
  return urlPath.startsWith('/__s1/') ? 'fixture' : 'host'
}

function handleNodeTunnelFrame(node, frame) {
  switch (frame.type) {
    case 'proxy.http.response.start': {
      const pending = state.pendingHttp.get(frame.reqId)
      if (!pending) return
      pending.headersSent = true
      const headers = frame.headers ?? {}
      if ((headers['content-type'] ?? '').startsWith('text/event-stream')) {
        headers['cache-control'] = 'no-cache'
        headers['x-accel-buffering'] = 'no'
      }
      pending.res.writeHead(frame.status ?? 502, frame.statusMessage, headers)
      pending.res.flushHeaders?.()
      break
    }
    case 'proxy.http.response.chunk': {
      const pending = state.pendingHttp.get(frame.reqId)
      if (!pending) return
      const chunk = Buffer.from(frame.data ?? '', frame.encoding === 'base64' ? 'base64' : 'utf8')
      state.tunnelStats.httpChunks += 1
      state.tunnelStats.httpBytes += chunk.length
      const ok = pending.res.write(chunk)
      if (!ok) {
        pending.paused = true
        sendNode(node, { type: 'proxy.http.pause', reqId: frame.reqId })
        pending.res.once('drain', () => {
          if (pending.paused) {
            pending.paused = false
            sendNode(node, { type: 'proxy.http.resume', reqId: frame.reqId })
          }
        })
      }
      break
    }
    case 'proxy.http.response.end': {
      const pending = state.pendingHttp.get(frame.reqId)
      if (!pending) return
      state.pendingHttp.delete(frame.reqId)
      if (!pending.res.writableEnded) pending.res.end()
      recordEvent('proxy.http.end', {
        reqId: frame.reqId, nodeId: node.nodeId, path: pending.path,
        bytes: frame.bytes, chunks: frame.chunks,
      })
      break
    }
    case 'proxy.http.error': {
      const pending = state.pendingHttp.get(frame.reqId)
      if (!pending) return
      state.pendingHttp.delete(frame.reqId)
      if (!pending.res.headersSent) {
        sendJson(pending.res, 502, { error: 'node_proxy_error', message: frame.message })
      } else if (!pending.res.writableEnded) {
        pending.res.end()
      }
      recordEvent('proxy.http.error', { reqId: frame.reqId, nodeId: node.nodeId, message: frame.message })
      break
    }
    case 'proxy.ws.open.ack': {
      const stream = state.browserWsStreams.get(frame.streamId)
      if (!stream) return
      if (!frame.ok) {
        try { stream.browser.close(1011, frame.message ?? 'upstream failed') } catch { /* ignore */ }
        state.browserWsStreams.delete(frame.streamId)
        recordEvent('proxy.ws.open_failed', { streamId: frame.streamId, message: frame.message })
        return
      }
      stream.opened = true
      for (const queued of stream.queue.splice(0)) {
        sendNode(node, { type: 'proxy.ws.frame', streamId: frame.streamId, ...queued })
      }
      recordEvent('proxy.ws.opened', { streamId: frame.streamId, nodeId: node.nodeId, path: stream.path })
      break
    }
    case 'proxy.ws.frame': {
      const stream = state.browserWsStreams.get(frame.streamId)
      if (!stream) return
      const data = frame.binary ? Buffer.from(frame.data, 'base64') : frame.data
      state.tunnelStats.wsFrames += 1
      state.tunnelStats.wsBytes += Buffer.byteLength(data)
      state.tunnelStats.maxBrowserBufferedAmount = Math.max(
        state.tunnelStats.maxBrowserBufferedAmount, stream.browser.bufferedAmount)
      if (stream.browser.readyState === WebSocket.OPEN) {
        stream.browser.send(data, { binary: frame.binary === true })
      }
      break
    }
    case 'proxy.ws.close': {
      const stream = state.browserWsStreams.get(frame.streamId)
      if (!stream) return
      state.browserWsStreams.delete(frame.streamId)
      try {
        if (stream.browser.readyState === WebSocket.OPEN || stream.browser.readyState === WebSocket.CONNECTING) {
          stream.browser.close(frame.code ?? 1000, frame.reason ?? '')
        }
      } catch { /* ignore */ }
      break
    }
    default:
      break
  }
}

function activeNodeForRequest(req) {
  const cookies = parseCookieHeader(req.headers.cookie)
  const cookieNode = cookies[ACTIVE_NODE_COOKIE]
  if (cookieNode && state.nodes.has(cookieNode)) return state.nodes.get(cookieNode)
  return pickNode()
}

function handlePortalHttp(req, res) {
  const url = new URL(req.url, 'https://127.0.0.1')
  if (url.pathname === '/__portal/health') {
    sendJson(res, 200, { ok: true, service: 'moss-s1-portal-harness', nodes: state.nodes.size })
    return
  }
  if (url.pathname === '/__portal/enter') {
    if (accessTokenHash === null) {
      const next = url.searchParams.get('next') ?? '/'
      res.writeHead(302, { location: next.startsWith('/') && !next.startsWith('//') ? next : '/' })
      res.end()
      return
    }
    const supplied = url.searchParams.get('token') ?? ''
    if (!tokenMatches(supplied)) {
      recordEvent('portal.auth_rejected', { path: url.pathname })
      sendJson(res, 401, { error: 'access token required' })
      return
    }
    const next = url.searchParams.get('next') ?? '/'
    res.writeHead(302, {
      location: next.startsWith('/') && !next.startsWith('//') ? next : '/',
      'set-cookie': serializeCookie(ACCESS_COOKIE, accessTokenHash, {
        httpOnly: true, sameSite: 'Lax', secure: !listenHttp, maxAge: 4 * 3600, path: '/',
      }),
    })
    res.end()
    return
  }
  if (accessTokenHash !== null && url.pathname === '/manifest.webmanifest' && !isAuthorized(req)) {
    // Chrome's manifest fetch can omit cookies; return a neutral manifest for
    // unauthenticated probes instead of proxying it to the Node or logging 401.
    res.writeHead(200, {
      'content-type': 'application/manifest+json; charset=utf-8',
      'cache-control': 'no-store',
    })
    res.end(JSON.stringify({ name: 'Moss S1 Spike', short_name: 'Moss S1', start_url: '/', display: 'standalone' }))
    return
  }
  if (accessTokenHash !== null && url.pathname !== '/node-gateway' && !isAuthorized(req)) {
    recordEvent('portal.auth_rejected', { path: url.pathname })
    sendJson(res, 401, { error: 'access token required' }, { 'www-authenticate': 'Bearer realm="moss-s1"' })
    return
  }
  if (url.pathname === '/__portal/api/state') {
    sendJson(res, 200, sanitizeState())
    return
  }
  if (url.pathname === '/__portal/select-node') {
    const nodeId = url.searchParams.get('nodeId')
    const next = url.searchParams.get('next') ?? '/'
    if (!nodeId || !state.nodes.has(nodeId)) {
      sendJson(res, 404, { error: 'unknown node', nodeId })
      return
    }
    res.writeHead(302, {
      location: next.startsWith('/') && !next.startsWith('//') ? next : '/',
      'set-cookie': serializeCookie(ACTIVE_NODE_COOKIE, nodeId, { httpOnly: false, sameSite: 'Lax' }),
    })
    res.end()
    return
  }
  if (url.pathname.startsWith('/__portal/api/')) {
    handlePortalApi(req, res, url)
    return
  }
  if (url.pathname === '/node-gateway') {
    sendJson(res, 426, { error: 'websocket upgrade required' })
    return
  }
  proxyHttp(req, res, url)
}

async function handlePortalApi(req, res, url) {
  try {
    if (req.method === 'GET' && url.pathname === '/__portal/api/state') {
      sendJson(res, 200, sanitizeState())
      return
    }
    if (req.method === 'GET' && url.pathname === '/__portal/api/assignments') {
      const assignmentId = url.searchParams.get('assignmentId')
      if (assignmentId) {
        const assignment = state.assignments.get(assignmentId)
        sendJson(res, assignment ? 200 : 404, assignment ?? { error: 'assignment not found' })
      } else {
        sendJson(res, 200, { assignments: [...state.assignments.values()] })
      }
      return
    }
    if (req.method === 'POST' && url.pathname === '/__portal/api/pairing') {
      const body = await readJsonBody(req)
      const code = createPairing(body?.pairingCode)
      sendJson(res, 201, { pairingCodeFile: pairingFile(), expiresAt: state.pairings.get(code).expiresAt })
      return
    }
    if (req.method === 'POST' && url.pathname === '/__portal/api/dispatch') {
      const body = await readJsonBody(req)
      const node = pickNode(body?.nodeId)
      if (!node) {
        sendJson(res, 503, { error: 'no node available' })
        return
      }
      if (!node.online) {
        sendJson(res, 409, { error: 'node offline', nodeId: node.nodeId })
        return
      }
      const text = typeof body?.text === 'string' ? body.text.trim() : ''
      if (text === '') {
        sendJson(res, 400, { error: 'text required' })
        return
      }
      const commandId = body.commandId ?? makeId('cmd')
      const assignmentId = body.assignmentId ?? makeId('asg')
      const requestId = body.requestId ?? makeId('req')
      const messageId = body.messageId ?? makeId('msg')
      const leaseId = body.leaseId ?? makeId('lease')
      const projectRoot = body.projectRoot ?? node.allowedRoots?.[0]
      if (!projectRoot) {
        sendJson(res, 400, { error: 'node has no allowed roots' })
        return
      }
      const existing = state.assignments.get(assignmentId)
      if (!existing) {
        const envelope = makeEnvelope({
          messageId, assignmentId, requestId, nodeId: node.nodeId,
          fromSessionId: body.fromSessionId ?? 'main',
          toSessionId: body.toSessionId ?? 'local-worker', text,
        })
        const frame = {
          type: 'assignment.dispatch',
          protocol: PROTOCOL,
          commandId, assignmentId, requestId, messageId, leaseId,
          nodeId: node.nodeId,
          sessionId: body.sessionId ?? null,
          projectRoot,
          envelope,
          createdAt: new Date().toISOString(),
        }
        const assignment = {
          assignmentId, requestId, messageId, commandId, leaseId,
          nodeId: node.nodeId, sessionId: body.sessionId ?? null,
          status: 'dispatched', createdAt: frame.createdAt,
          acceptedAt: null, startedAt: null, reportedAt: null,
          duplicateAccepted: false, report: null, turns: [],
          envelope, textLength: text.length,
        }
        state.assignments.set(assignmentId, assignment)
        state.commands.set(commandId, { frame, assignmentId })
        sendNode(node, frame)
        recordEvent('assignment.dispatched', {
          assignmentId, commandId, requestId, messageId, nodeId: node.nodeId,
          sessionId: assignment.sessionId,
        })
      } else {
        const command = state.commands.get(commandId)
        if (!command) {
          sendJson(res, 409, { error: 'assignment exists but commandId not found' })
          return
        }
        // Explicit resend for idempotence testing: same commandId/assignmentId.
        sendNode(node, command.frame)
        recordEvent('assignment.resent', {
          assignmentId, commandId, requestId, messageId, nodeId: node.nodeId,
        })
      }
      sendJson(res, 202, {
        assignmentId, commandId, requestId, messageId, leaseId, nodeId: node.nodeId,
      })
      return
    }
    if (req.method === 'POST' && url.pathname === '/__portal/api/probe') {
      const body = await readJsonBody(req)
      const node = pickNode(body?.nodeId)
      if (!node || !node.online) {
        sendJson(res, 409, { error: 'node not online' })
        return
      }
      const ids = Array.isArray(body?.assignmentIds)
        ? body.assignmentIds
        : [...state.assignments.values()].filter(a => a.nodeId === node.nodeId).map(a => a.assignmentId)
      const probeId = sendProbe(node, ids)
      sendJson(res, 202, { probeId, nodeId: node.nodeId, assignmentIds: ids })
      return
    }
    if (req.method === 'POST' && url.pathname === '/__portal/api/disconnect-node') {
      const body = await readJsonBody(req)
      const node = pickNode(body?.nodeId)
      if (!node || !node.ws) {
        sendJson(res, 404, { error: 'node not connected' })
        return
      }
      const nodeId = node.nodeId
      node.lastDisconnectReason = 'admin-disconnect'
      try { node.ws.terminate() } catch { /* ignore */ }
      recordEvent('node.admin_disconnect', { nodeId })
      sendJson(res, 202, { nodeId, disconnected: true })
      return
    }
    if (req.method === 'POST' && url.pathname === '/__portal/api/revoke-node') {
      const body = await readJsonBody(req)
      const node = pickNode(body?.nodeId)
      if (!node) {
        sendJson(res, 404, { error: 'node not found' })
        return
      }
      node.revokedAt = new Date().toISOString()
      if (node.ws) {
        try { node.ws.close(1008, 'revoked') } catch { /* ignore */ }
      }
      recordEvent('node.revoked', { nodeId: node.nodeId })
      sendJson(res, 200, { nodeId: node.nodeId, revoked: true })
      return
    }
    sendJson(res, 404, { error: 'portal-api-not-found' })
  } catch (error) {
    recordEvent('portal.api_error', { path: url.pathname, error: redactText(error?.message ?? String(error)) })
    if (!res.headersSent) sendJson(res, 400, { error: redactText(error?.message ?? String(error)) })
    else res.end()
  }
}

async function proxyHttp(req, res, url) {
  const node = activeNodeForRequest(req)
  if (!node) {
    res.writeHead(503, { 'content-type': 'text/plain; charset=utf-8' })
    res.end('no online node')
    return
  }
  if (!node.online || !node.ws) {
    res.writeHead(503, { 'content-type': 'text/plain; charset=utf-8' })
    res.end(`node offline: ${node.nodeId}`)
    return
  }
  let bodyBase64
  try {
    const chunks = []
    let size = 0
    for await (const chunk of req) {
      size += chunk.length
      if (size > 64 * 1024 * 1024) throw new Error('body too large')
      chunks.push(chunk)
    }
    if (chunks.length > 0) bodyBase64 = Buffer.concat(chunks).toString('base64')
  } catch (error) {
    res.writeHead(413, { 'content-type': 'text/plain' })
    res.end(redactText(error.message))
    return
  }
  const reqId = makeId('http')
  const pending = {
    reqId, nodeId: node.nodeId, res, path: url.pathname, paused: false,
    headersSent: false, createdAt: Date.now(),
  }
  res.setMaxListeners(0)
  state.pendingHttp.set(reqId, pending)
  state.tunnelStats.httpRequests += 1
  const frame = {
    type: 'proxy.http.request',
    reqId,
    target: targetForPath(url.pathname),
    method: req.method,
    path: url.pathname,
    query: url.search.slice(1),
    headers: filterRequestHeaders(req.headers),
    bodyBase64,
    timeoutMs: 30 * 60 * 1000,
  }
  // Browser disconnecting cancels the upstream request.
  res.on('close', () => {
    if (!res.writableEnded && state.pendingHttp.has(reqId)) {
      state.pendingHttp.delete(reqId)
      state.tunnelStats.cancelled += 1
      sendNode(node, { type: 'proxy.http.cancel', reqId })
      recordEvent('proxy.http.client_closed', { reqId, nodeId: node.nodeId, path: url.pathname })
    }
  })
  if (!sendNode(node, frame)) {
    state.pendingHttp.delete(reqId)
    res.writeHead(502)
    res.end('node socket unavailable')
  }
}

function upgradeBrowserWs(req, socket, head) {
  const url = new URL(req.url, 'https://127.0.0.1')
  if (url.pathname === '/node-gateway') {
    nodeWss.handleUpgrade(req, socket, head, ws => nodeWss.emit('connection', ws, req))
    return
  }
  if (url.pathname.startsWith('/__portal/')) {
    socket.destroy()
    return
  }
  if (accessTokenHash !== null && !isAuthorized(req)) {
    recordEvent('portal.auth_rejected', { path: url.pathname, upgrade: true })
    socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n')
    socket.destroy()
    return
  }
  const node = activeNodeForRequest(req)
  if (!node || !node.online || !node.ws) {
    socket.write('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n')
    socket.destroy()
    return
  }
  browserWss.handleUpgrade(req, socket, head, browser => {
    const streamId = makeId('ws')
    const stream = {
      streamId, nodeId: node.nodeId, browser, path: url.pathname, query: url.search.slice(1),
      opened: false, queue: [], createdAt: Date.now(),
    }
    state.browserWsStreams.set(streamId, stream)
    state.tunnelStats.wsStreams += 1
    sendNode(node, {
      type: 'proxy.ws.open',
      streamId,
      target: targetForPath(url.pathname),
      path: url.pathname,
      query: url.search.slice(1),
      headers: filterRequestHeaders(req.headers),
    })
    browser.on('message', (data, isBinary) => {
      const frame = {
        binary: isBinary,
        data: isBinary ? Buffer.from(data).toString('base64') : data.toString('utf8'),
      }
      if (!stream.opened) stream.queue.push(frame)
      else sendNode(node, { type: 'proxy.ws.frame', streamId, ...frame })
    })
    browser.on('close', (code, reason) => {
      state.browserWsStreams.delete(streamId)
      sendNode(node, { type: 'proxy.ws.close', streamId, code, reason: reason?.toString?.() ?? '' })
    })
    browser.on('error', error => {
      recordEvent('proxy.ws.browser_error', { streamId, error: redactText(error?.message ?? String(error)) })
    })
  })
}

const browserWss = new WebSocketServer({ noServer: true, maxPayload: MAX_TUNNEL_PAYLOAD })

function onRequest(req, res) {
  try {
    handlePortalHttp(req, res)
  } catch (error) {
    recordEvent('portal.http_error', { path: req.url, error: redactText(error?.message ?? String(error)) })
    if (!res.headersSent) res.writeHead(500)
    res.end()
  }
}

const server = listenHttp
  ? http.createServer(onRequest)
  : https.createServer({ cert: tls.certPem, key: tls.keyPem }, onRequest)
server.on('upgrade', (req, socket, head) => {
  try {
    upgradeBrowserWs(req, socket, head)
  } catch (error) {
    recordEvent('portal.upgrade_error', { path: req?.url, error: redactText(error?.message ?? String(error)) })
    socket.destroy()
  }
})

server.listen(port, host, () => {
  const scheme = listenHttp ? 'http' : 'https'
  const wsScheme = listenHttp ? 'ws' : 'wss'
  writeFileSync(path.join(runtimeDir, 'portal-runtime.json'), JSON.stringify({
    url: `${scheme}://${host}:${port}`,
    nodeGatewayUrl: `${wsScheme}://${host}:${port}/node-gateway`,
    caCert: tls ? path.resolve(tls.caCert ?? '') : null,
    cert: tls ? path.resolve(tls.serverCert ?? '') : null,
    key: tls ? path.resolve(tls.serverKey ?? '') : null,
    runtimeDir,
    accessProtected: accessTokenHash !== null,
  }, null, 2))
  recordEvent('portal.listening', {
    url: `${scheme}://${host}:${port}`,
    nodeGatewayUrl: `${wsScheme}://${host}:${port}/node-gateway`,
    runtimeDir,
    tls: listenHttp ? 'none-http-behind-proxy' : 'generated-self-signed-ca',
    accessProtected: accessTokenHash !== null,
  })
})

function shutdown() {
  recordEvent('portal.stopping', {})
  for (const pending of state.pendingHttp.values()) {
    try { pending.res.end() } catch { /* ignore */ }
  }
  for (const stream of state.browserWsStreams.values()) {
    try { stream.browser.close(1001, 'portal stopping') } catch { /* ignore */ }
  }
  for (const node of state.nodes.values()) {
    try { node.ws?.close(1001, 'portal stopping') } catch { /* ignore */ }
  }
  server.close()
  setTimeout(() => process.exit(0), 150).unref?.()
}
process.on('SIGINT', shutdown)
process.on('SIGTERM', shutdown)
