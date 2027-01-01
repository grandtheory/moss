#!/usr/bin/env node
// Staging network verification for the S1 spike:
// Portal harness on staging (behind nginx, access-token protected) +
// Node Agent + stock DSH Host on the local Mac + local headless Chrome.
//
// Prerequisites:
// - portal-gateway.mjs is running on staging behind HTTPS with --listen-http
//   and an access token (S1_PORTAL_ACCESS_TOKEN);
// - local files .runtime/staging/access-token and pairing-code are populated
//   by the operator/runbook; never commit them;
// - DEEPSEEK_API_KEY is available in this local environment for stock DSH.
//
// This script writes sanitized evidence to evidence/staging/.

import { execFileSync, spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, writeFileSync } from 'node:fs'
import net from 'node:net'
import path from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import WebSocket from 'ws'

import { launchChrome } from './lib/browser.mjs'
import { hashToken, redactText } from './lib/common.mjs'
import { NodeLedger } from './lib/ledger.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const env = process.env
const portalUrl = (env.S1_STAGING_URL ?? 'https://s1-spike.staging.skillmasterai.com').replace(/\/+$/, '')
const nodeGatewayUrl = env.S1_STAGING_NODE_URL ?? portalUrl.replace(/^https:/, 'wss:') + '/node-gateway'
const runtimeDir = path.resolve(env.S1_STAGING_RUNTIME_DIR ?? path.join(here, '.runtime', 'staging-node'))
const evidenceDir = path.resolve(env.S1_STAGING_EVIDENCE_DIR ?? path.join(here, 'evidence', 'staging'))
const accessTokenFile = path.resolve(env.S1_STAGING_ACCESS_TOKEN_FILE ?? path.join(here, '.runtime', 'staging', 'access-token'))
const pairingCodeFile = path.resolve(env.S1_STAGING_PAIRING_CODE_FILE ?? path.join(here, '.runtime', 'staging', 'pairing-code'))
const nodeName = env.S1_STAGING_NODE_NAME ?? 'local-mac-staging'
const skipBrowser = env.S1_STAGING_SKIP_BROWSER === '1'
process.env.NODE_TLS_REJECT_UNAUTHORIZED = env.S1_STAGING_INSECURE_TLS === '1' ? '0' : (process.env.NODE_TLS_REJECT_UNAUTHORIZED ?? '1')

const token = readFileSync(accessTokenFile, 'utf8').trim()
if (token.length < 16) throw new Error('access token is missing or too short')
const pairingCode = readFileSync(pairingCodeFile, 'utf8').trim()
const accessCookieValue = hashToken(token)

mkdirSync(runtimeDir, { recursive: true })
mkdirSync(evidenceDir, { recursive: true })
const projectRoot = path.join(runtimeDir, 'project')
mkdirSync(projectRoot, { recursive: true })

const checks = []
const notes = {}
const processes = []
let chrome
let nodeProc
let nodeLog
let nodeRuntime
let nodeId
let sessionId
let bridgeUrl
let fixtureUrl

function record(name, ok, details = {}) {
  checks.push({ name, ok: Boolean(ok), ...details })
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name} ${JSON.stringify(details)}`)
}

async function waitUntil(fn, timeoutMs, label, intervalMs = 150) {
  const deadline = Date.now() + timeoutMs
  let lastError
  while (Date.now() < deadline) {
    try {
      const value = await fn()
      if (value) return value
    } catch (error) {
      lastError = error
    }
    await delay(intervalMs)
  }
  throw new Error(`timeout waiting for ${label}${lastError ? `: ${lastError.message}` : ''}`)
}

async function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer()
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address()
      server.close(() => resolve(port))
    })
    server.on('error', reject)
  })
}

function spawnLogged(name, command, args, envVars = {}) {
  const logFile = path.join(runtimeDir, `${name}.log`)
  const fd = openSync(logFile, 'w')
  const child = spawn(command, args, {
    cwd: here,
    env: { ...process.env, ...envVars },
    stdio: ['ignore', fd, fd],
  })
  closeSync(fd)
  processes.push(child)
  return { child, logFile }
}

async function portalFetch(pathname, options = {}) {
  const { auth = true, ...rest } = options
  const response = await fetch(`${portalUrl}${pathname}`, {
    ...rest,
    headers: {
      ...(auth ? { authorization: `Bearer ${token}` } : {}),
      ...(rest.body === undefined ? {} : { 'content-type': 'application/json' }),
      ...(rest.headers ?? {}),
    },
  })
  const text = await response.text()
  let body
  try { body = text === '' ? undefined : JSON.parse(text) } catch { body = text }
  return { status: response.status, body }
}

async function getState() {
  const { status, body } = await portalFetch('/__portal/api/state')
  if (status !== 200) throw new Error(`state HTTP ${status}`)
  return body
}

function readLogEvents(logFile) {
  if (!existsSync(logFile)) return []
  return readFileSync(logFile, 'utf8')
    .split('\n')
    .filter(Boolean)
    .flatMap(line => {
      try { return [JSON.parse(line)] } catch { return [] }
    })
}

function findLogField(logFile, event, field) {
  return readLogEvents(logFile).find(item => item.event === event && item[field])?.[field]
}

async function bridgeStatus(url) {
  const response = await fetch(`${url}/moss/web/bridge/status`)
  if (!response.ok) throw new Error(`bridge status HTTP ${response.status}`)
  return response.json()
}

async function dispatch(text, extra = {}) {
  const response = await portalFetch('/__portal/api/dispatch', {
    method: 'POST',
    body: JSON.stringify({ nodeId, text, ...extra }),
  })
  if (response.status !== 202) throw new Error(`dispatch failed: ${response.status} ${JSON.stringify(response.body)}`)
  return response.body
}

async function waitAssignment(assignmentId, expected = 'reported', timeoutMs = 120000) {
  return waitUntil(async () => {
    const state = await getState()
    const assignment = state.assignments.find(item => item.assignmentId === assignmentId)
    if (assignment && assignment.status === expected) return assignment
    return undefined
  }, timeoutMs, `assignment ${assignmentId} -> ${expected}`, 300)
}

function sha256(buffer) {
  return createHash('sha256').update(buffer).digest('hex')
}

async function streamFetch(url, headers = {}) {
  const started = Date.now()
  const response = await fetch(url, { headers })
  const chunks = []
  const arrivals = []
  const reader = response.body.getReader()
  while (true) {
    const { value, done } = await reader.read()
    if (done) break
    chunks.push(Buffer.from(value))
    arrivals.push(Date.now() - started)
  }
  const buffer = Buffer.concat(chunks)
  return {
    status: response.status,
    bytes: buffer.length,
    hash: sha256(buffer),
    chunkCount: chunks.length,
    firstChunkMs: arrivals[0] ?? null,
    lastChunkMs: arrivals[arrivals.length - 1] ?? null,
    totalMs: Date.now() - started,
    text: (response.headers.get('content-type') ?? '').includes('text/event-stream')
      ? buffer.toString('utf8') : undefined,
  }
}

function wsRoundTrip(url, payloads, expectedCount, headers = {}, timeoutMs = 30000) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, {
      headers,
      rejectUnauthorized: env.S1_STAGING_INSECURE_TLS !== '1',
      maxPayload: 64 * 1024 * 1024,
    })
    const started = Date.now()
    const timer = setTimeout(() => {
      reject(new Error(`ws timeout ${url}`))
      ws.terminate()
    }, timeoutMs)
    const received = []
    let ready = false
    ws.on('open', () => { /* fixture sends ready JSON first */ })
    ws.on('message', (data, isBinary) => {
      if (!ready) {
        try {
          const parsed = JSON.parse(data.toString('utf8'))
          if (parsed?.type === 'fixture.ws.ready') {
            ready = true
            for (const item of payloads) ws.send(item.data, { binary: item.binary === true })
            return
          }
        } catch { /* fall through */ }
      }
      received.push({ bytes: data.length, isBinary, elapsedMs: Date.now() - started })
      if (received.length >= expectedCount) {
        clearTimeout(timer)
        ws.close()
        resolve(received)
      }
    })
    ws.on('error', error => {
      clearTimeout(timer)
      reject(error)
    })
  })
}

async function bodyText(client) {
  return client.evaluate('document.body.innerText')
}

async function pressEnter(client) {
  for (const type of ['keyDown', 'keyUp']) {
    await client.send('Input.dispatchKeyEvent', {
      type, key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13,
    })
  }
}

async function waitUiShell(client, label) {
  await waitUntil(async () => {
    const text = await bodyText(client)
    return text.includes('继续') || text.includes('新会话') || text.includes('未分组')
      || text.includes('探索未至之境') || text.includes('DeepSeek Harness')
  }, 30000, label, 250)
}

async function dismissOnboarding(client, timeoutMs = 45000) {
  // Over the WAN the first paint can show the overlay before React has hydrated
  // and attached the click handler; wait for hydration, then require the
  // overlay to stay gone before returning.
  await delay(3000)
  let cleanSince = null
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const text = await bodyText(client)
    const present = text.includes('继续') || text.includes('预览版说明')
    if (!present) {
      if (cleanSince !== null && Date.now() - cleanSince >= 2000) return
      if (cleanSince === null) cleanSince = Date.now()
      await delay(300)
      continue
    }
    cleanSince = null
    const result = await client.clickVisibleText('继续').catch(() => ({ clicked: false }))
    if (!result?.clicked) {
      await client.evaluate(`(() => {
        const els = [...document.querySelectorAll('button, [role="button"], *')]
          .filter(el => {
            const r = el.getBoundingClientRect()
            return r.width > 0 && r.height > 0 && (el.textContent ?? '').trim() === '继续'
          })
          .sort((a, b) => a.children.length - b.children.length)
        if (els[0]) { els[0].scrollIntoView(); els[0].click() }
      })()`).catch(() => {})
    }
    await delay(700)
  }
  throw new Error(`onboarding overlay did not dismiss; body=${(await bodyText(client)).slice(0, 600)}`)
}

async function ensureSidebarSession(client, timeoutMs = 15000) {
  const sessionSelector = '[role="treeitem"][data-row-key^="session:"]'
  const workspaceSelector = '[role="treeitem"][data-row-key="workspace:"]'
  const deadline = Date.now() + timeoutMs
  let lastClick = 0
  while (Date.now() < deadline) {
    const rows = await client.evaluate(`[...document.querySelectorAll(${JSON.stringify(sessionSelector)})]
      .filter(el => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0 }).length`)
    if (rows > 0) return rows
    if (Date.now() - lastClick > 1200) {
      await client.clickSelectorCenter(workspaceSelector)
      lastClick = Date.now()
      await delay(700)
    }
    await delay(250)
  }
  throw new Error(`sidebar session row not found; body=${(await bodyText(client)).slice(0, 1000)}`)
}

async function openSessionUntilReady(client, isReady, timeoutMs = 30000) {
  const sessionSelector = '[role="treeitem"][data-row-key^="session:"]'
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const text = await bodyText(client)
    if (isReady(text)) return
    await client.clickSelectorCenter(sessionSelector)
    await delay(500)
  }
  throw new Error(`session did not open; body=${(await bodyText(client)).slice(0, 1200)}`)
}

function redactEvidenceText(text) {
  return text
    .replace(new RegExp(token.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'g'), '[access-token-redacted]')
    .replace(new RegExp(pairingCode.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'g'), '[pairing-redacted]')
    .replace(/nt_[A-Za-z0-9._~+/-]+/g, 'nt_[redacted]')
    .replace(/token=[^\s"&]+/gi, 'token=[redacted]')
    .replace(/Bearer\s+[A-Za-z0-9._~+/-]+=*/gi, 'Bearer [redacted]')
    .replace(/PAIR-[A-Z0-9]+/g, 'PAIR-[redacted]')
}

async function main() {
  // ---- Staging endpoint & access gate ----
  const health = await portalFetch('/__portal/health', { auth: false })
  record('staging.https_health', health.status === 200 && health.body?.ok === true, {
    portalUrl, status: health.status, service: health.body?.service,
  })
  const unauthState = await portalFetch('/__portal/api/state', { auth: false })
  const unauthRoot = await portalFetch('/', { auth: false })
  record('staging.access_gate', unauthState.status === 401 && unauthRoot.status === 401, {
    unauthStateStatus: unauthState.status, unauthRootStatus: unauthRoot.status,
  })

  // ---- Local Node Agent connects outbound WSS to staging Portal ----
  nodeRuntime = path.join(runtimeDir, 'node')
  nodeLog = path.join(runtimeDir, 'node-agent.log')
  const pairStart = Date.now()
  nodeProc = spawnLogged('node-agent-raw', process.execPath, [
    'node-agent.mjs',
    '--portal-url', nodeGatewayUrl,
    '--runtime-dir', nodeRuntime,
    '--project-root', projectRoot,
    '--node-name', nodeName,
    '--log-file', nodeLog,
  ], { S1_PAIRING_CODE: pairingCode })
  const state = await waitUntil(async () => {
    const s = await getState()
    const node = s.nodes.find(item => item.nodeName === nodeName)
    return node && node.online && node.lastHeartbeatStats?.hostReady ? s : undefined
  }, 90000, 'staging node online + hostReady', 250)
  const nodeInfo = state.nodes.find(item => item.nodeName === nodeName)
  nodeId = nodeInfo.nodeId
  const pairElapsedMs = Date.now() - pairStart
  const pairedAt = readLogEvents(nodeLog).find(e => e.event === 'node.paired')?.ts
  record('staging.wss_pair_and_heartbeat', nodeInfo.online && Boolean(nodeInfo.heartbeatCount), {
    nodeId,
    nodeGatewayUrl,
    pairElapsedMs,
    pairedAt,
    allowedRoots: nodeInfo.allowedRoots,
    heartbeatCount: nodeInfo.heartbeatCount,
    version: nodeInfo.version,
  })
  bridgeUrl = findLogField(nodeLog, 'bridge.listening', 'base')
  fixtureUrl = findLogField(nodeLog, 'fixture.listening', 'base')
  record('local.stock_dsh_loopback', Boolean(findLogField(nodeLog, 'host.ready', 'cookieExchanged')), {
    hostReady: true,
    bridgeUrl,
    fixtureUrl,
    dshCommand: findLogField(nodeLog, 'node.starting', 'dshCommand'),
  })

  // ---- Prompt through staging Portal -> local DSH -> report ----
  const dispatchStarted = Date.now()
  const firstDispatch = await dispatch('Reply with exactly: S1_STAGING_TURN_OK')
  const assignment = await waitAssignment(firstDispatch.assignmentId)
  const dispatchElapsedMs = Date.now() - dispatchStarted
  sessionId = assignment.sessionId
  record('staging.prompt_turn_events', assignment.status === 'reported'
    && assignment.report?.kind === 'ready'
    && String(assignment.report?.summary ?? '').includes('S1_STAGING_TURN_OK')
    && assignment.turns.some(t => t.type === 'turn/start')
    && assignment.turns.some(t => t.type === 'turn/end'), {
    assignmentId: assignment.assignmentId,
    commandId: assignment.commandId,
    sessionId,
    dispatchElapsedMs,
    status: assignment.status,
    report: assignment.report,
    turns: assignment.turns,
  })

  // ---- Duplicate command idempotence ----
  const beforeDup = await bridgeStatus(bridgeUrl)
  const stateBeforeDup = await getState()
  const dupBefore = stateBeforeDup.events.filter(e => e.type === 'assignment.accepted' && e.duplicate === true).length
  await portalFetch('/__portal/api/dispatch', {
    method: 'POST',
    body: JSON.stringify({
      nodeId, text: 'Reply with exactly: S1_STAGING_TURN_OK',
      commandId: firstDispatch.commandId, assignmentId: firstDispatch.assignmentId,
      requestId: firstDispatch.requestId, messageId: firstDispatch.messageId,
      leaseId: firstDispatch.leaseId,
    }),
  })
  await waitUntil(async () => {
    const s = await getState()
    return s.events.filter(e => e.type === 'assignment.accepted' && e.duplicate === true).length > dupBefore
  }, 15000, 'staging duplicate accepted event', 100)
  await delay(800)
  const afterDup = await bridgeStatus(bridgeUrl)
  const stateAfterDup = await getState()
  const assignmentAfterDup = stateAfterDup.assignments.find(a => a.assignmentId === assignment.assignmentId)
  record('staging.duplicate_idempotent', afterDup.stats.commands === beforeDup.stats.commands
    && afterDup.stats.events === beforeDup.stats.events
    && assignmentAfterDup.turns.length === assignment.turns.length
    && stateAfterDup.events.some(e => e.type === 'assignment.accepted' && e.duplicate === true), {
    commandsBefore: beforeDup.stats.commands, commandsAfter: afterDup.stats.commands,
    eventsBefore: beforeDup.stats.events, eventsAfter: afterDup.stats.events,
    turnsBefore: assignment.turns.length, turnsAfter: assignmentAfterDup.turns.length,
    duplicateAccepted: true,
  })

  // ---- Disconnect/reconnect probe across the real network ----
  const reconnectStart = Date.now()
  const probesBefore = (await getState()).probes.length
  await portalFetch('/__portal/api/disconnect-node', { method: 'POST', body: JSON.stringify({ nodeId }) })
  const probeState = await waitUntil(async () => {
    const s = await getState()
    const fresh = s.probes.slice(probesBefore).find(p => p.answeredAt)
    const node = s.nodes.find(n => n.nodeId === nodeId)
    return fresh && node?.online ? { state: s, probe: fresh } : undefined
  }, 30000, 'staging reconnect probe', 150)
  const probeEntry = probeState.probe.result?.find(item => item.assignmentId === assignment.assignmentId)
  record('staging.reconnect_probe', Boolean(probeEntry) && probeEntry.state === 'reported'
    && probeEntry.executed === true, {
    probeId: probeState.probe.probeId,
    reconnectElapsedMs: Date.now() - reconnectStart,
    nodeOnlineAfterReconnect: probeState.state.nodes.find(n => n.nodeId === nodeId)?.online,
    reconnected: probeState.state.events.some(e => e.type === 'node.reconnected' && e.nodeId === nodeId),
    entries: probeState.probe.result,
  })

  // ---- Tunnel HTTP / SSE / large / WS through the real network ----
  const authHeaders = { authorization: `Bearer ${token}` }
  const sse = await streamFetch(`${portalUrl}/__s1/sse?count=3&intervalMs=150`, authHeaders)
  const sseEvents = (sse.text?.match(/event: tick/g) ?? []).length
  record('staging.sse_streaming', sse.status === 200 && sseEvents === 3
    && sse.lastChunkMs - sse.firstChunkMs >= 200, {
    status: sse.status, events: sseEvents, chunkCount: sse.chunkCount,
    firstChunkMs: sse.firstChunkMs, lastChunkMs: sse.lastChunkMs, totalMs: sse.totalMs,
  })
  const large = await streamFetch(`${portalUrl}/__s1/large?bytes=2097152`, authHeaders)
  const directLarge = await fetch(`${fixtureUrl}/__s1/large?bytes=2097152`).then(r => r.arrayBuffer())
  const directHash = sha256(Buffer.from(directLarge))
  record('staging.large_response', large.status === 200 && large.bytes === 2097152
    && large.hash === directHash, {
    status: large.status, bytes: large.bytes, chunks: large.chunkCount,
    sha256: large.hash, directSha256: directHash, totalMs: large.totalMs,
  })
  const wsEcho = await wsRoundTrip(`${portalUrl.replace(/^https:/, 'wss:')}/__s1/ws`, [
    { data: 'hello-staging-tunnel', binary: false },
    { data: Buffer.alloc(300000, 7), binary: true },
  ], 2, authHeaders)
  record('staging.ws_text_and_large_binary', wsEcho.length === 2
    && wsEcho[0].isBinary === false && wsEcho[0].bytes === Buffer.byteLength('hello-staging-tunnel')
    && wsEcho[1].isBinary === true && wsEcho[1].bytes === 300000, { frames: wsEcho })
  const wsLarge = await wsRoundTrip(`${portalUrl.replace(/^https:/, 'wss:')}/__s1/ws-large?bytes=1048576`,
    [{ data: 'go', binary: false }], 1, authHeaders)
  record('staging.ws_large_binary', wsLarge.length === 1 && wsLarge[0].isBinary === true
    && wsLarge[0].bytes === 1048576, { frames: wsLarge })
  const stateAfterTunnel = await getState()
  const nodeBridgeAfterTunnel = await bridgeStatus(bridgeUrl)
  record('staging.tunnel_stats', stateAfterTunnel.tunnelStats.httpChunks > 0
    && stateAfterTunnel.tunnelStats.wsFrames > 0, {
    portalTunnelStats: stateAfterTunnel.tunnelStats,
    nodeTunnelStats: nodeBridgeAfterTunnel.tunnelStats,
    backpressureObserved: stateAfterTunnel.tunnelStats.maxNodeBufferedAmount > 0
      || nodeBridgeAfterTunnel.tunnelStats.maxBufferedAmount > 0,
  })

  // ---- Browser over staging HTTPS through nginx -> Portal -> local DSH ----
  if (!skipBrowser) {
    const debugPort = await freePort()
    chrome = await launchChrome({
      debugPort,
      userDataDir: path.join(runtimeDir, `chrome-${Date.now()}`),
      logFile: path.join(runtimeDir, 'chrome.log'),
    })
    await chrome.client.setCookie({
      url: portalUrl,
      name: 'moss_s1_access',
      value: accessCookieValue,
      httpOnly: true,
      secure: true,
      sameSite: 'Lax',
    })
    const browserStart = Date.now()
    await chrome.client.navigate(portalUrl, 2000)
    const shellStart = Date.now()
    await waitUiShell(chrome.client, 'staging DSH UI shell booted')
    const shellMs = Date.now() - shellStart
    const onboardingStart = Date.now()
    await dismissOnboarding(chrome.client)
    const onboardingMs = Date.now() - onboardingStart
    const sidebarStart = Date.now()
    await ensureSidebarSession(chrome.client)
    const sidebarMs = Date.now() - sidebarStart
    const openStart = Date.now()
    await openSessionUntilReady(chrome.client,
      text => /Reply with exactly: S1[\s_]*STAGING[\s_]*TURN[\s_]*OK/.test(text) && text.includes('已完成'))
    const openSessionMs = Date.now() - openStart
    const browserLoadMs = Date.now() - browserStart
    await chrome.client.screenshot(path.join(evidenceDir, 'browser-session-staging.png'))
    const sessionText = await chrome.client.evaluate('document.body.innerText.slice(0, 1800)')
    record('staging.browser_open_session', /S1[\s_]*STAGING[\s_]*TURN[\s_]*OK/.test(sessionText)
      && sessionText.includes('已完成'), {
      portalUrl,
      browserLoadMs,
      stageMs: { shellMs, onboardingMs, sidebarMs, openSessionMs },
      screenshot: 'evidence/staging/browser-session-staging.png',
      textSnippet: sessionText.slice(0, 600),
    })

    const uiStart = Date.now()
    await chrome.client.typeAndSend('Reply with exactly: S1_STAGING_UI_OK')
    await delay(700)
    const composerAfterEnter = await chrome.client.evaluate(`(() => {
      const editor = document.querySelector('[role="textbox"][contenteditable="true"]')
        ?? document.querySelector('textarea')
      return editor?.innerText ?? editor?.value ?? ''
    })()`)
    if (composerAfterEnter.includes('S1_STAGING_UI_OK')) await pressEnter(chrome.client)
    await waitUntil(async () => {
      const text = await bodyText(chrome.client)
      return (text.match(/S1_STAGING_UI_OK/g) ?? []).length >= 2
    }, 90000, 'staging UI-sent prompt response', 300)
    await chrome.client.screenshot(path.join(evidenceDir, 'browser-ui-staging.png'))
    const uiText = await chrome.client.evaluate('document.body.innerText.slice(0, 2400)')
    const consoleErrors = chrome.client.console.filter(entry => entry.type === 'error')
    const logErrors = chrome.client.logs.filter(entry => entry.level === 'error')
    record('staging.browser_ui_interaction', (uiText.match(/S1_STAGING_UI_OK/g) ?? []).length >= 2
      && consoleErrors.length === 0 && logErrors.length === 0, {
      uiElapsedMs: Date.now() - uiStart,
      screenshot: 'evidence/staging/browser-ui-staging.png',
      textSnippet: uiText.slice(-1000),
      consoleErrors,
      logErrors,
    })
  } else {
    notes.browser = 'skipped by S1_STAGING_SKIP_BROWSER=1'
  }

  // ---- Allowed-root rejection ----
  const rejected = await portalFetch('/__portal/api/dispatch', {
    method: 'POST',
    body: JSON.stringify({ nodeId, text: 'should be rejected', projectRoot: '/etc' }),
  })
  if (rejected.status === 202) {
    const rejectedState = await waitUntil(async () => {
      const s = await getState()
      const item = s.assignments.find(a => a.assignmentId === rejected.body.assignmentId)
      return item && item.status === 'rejected' ? item : undefined
    }, 15000, 'staging allowed-root rejection', 100)
    record('staging.allowed_root_reject', rejectedState.rejected?.code === 'E_OUTSIDE_ALLOWED_ROOT', {
      assignmentId: rejectedState.assignmentId, rejected: rejectedState.rejected,
    })
  } else {
    record('staging.allowed_root_reject', false, { status: rejected.status, body: rejected.body })
  }

  // ---- Sanitized snapshots and local listener proof ----
  const finalState = await getState()
  writeFileSync(path.join(evidenceDir, 'portal-state.json'), JSON.stringify(finalState, null, 2))
  const ledgerState = await bridgeStatus(bridgeUrl).catch(() => null)
  notes.bridgeStatus = ledgerState
  try {
    const pids = new Set([nodeProc.child.pid])
    const children = execFileSync('pgrep', ['-P', String(nodeProc.child.pid)], { encoding: 'utf8' })
      .trim().split(/\s+/).filter(Boolean).map(Number)
    for (const pid of children) pids.add(pid)
    const lsof = execFileSync('lsof', [
      '-nP', '-a', '-p', [...pids].join(','), '-iTCP', '-sTCP:LISTEN',
    ], { encoding: 'utf8' })
    const sanitized = redactEvidenceText(lsof)
    writeFileSync(path.join(evidenceDir, 'listening-sockets-local.txt'), sanitized)
    const dataLines = sanitized.split('\n').filter(line => line.trim() !== '').slice(1)
    const bad = dataLines.filter(line => !/127\.0\.0\.1:\d+|\[::1\]:\d+/.test(line)
      || /\s(?:\*|0\.0\.0\.0|\[::\]):\d+/.test(line))
    record('local.loopback_only_listeners', dataLines.length > 0 && bad.length === 0, {
      pids: [...pids], listeningLines: dataLines.length, nonLoopbackLines: bad.slice(0, 5),
    })
  } catch (error) {
    record('local.loopback_only_listeners', false, { error: redactText(error.message) })
  }
}

async function runWithCleanup() {
  try {
    await main()
  } catch (error) {
    record('staging.unexpected_error', false, { error: redactText(error?.stack ?? error?.message ?? String(error)) })
  } finally {
    try { chrome?.client?.close() } catch { /* ignore */ }
    try { chrome?.child?.kill('SIGTERM') } catch { /* ignore */ }
    try { nodeProc?.child.kill('SIGTERM') } catch { /* ignore */ }
    await delay(1200)
    try { nodeProc?.child.kill('SIGKILL') } catch { /* ignore */ }

    const ledgers = {}
    if (nodeRuntime) {
      const dbPath = path.join(nodeRuntime, 'node-ledger.sqlite')
      if (existsSync(dbPath)) {
        try {
          const ledger = new NodeLedger(dbPath)
          ledgers.node = ledger.exportForEvidence()
          ledger.close()
        } catch (error) {
          ledgers.node = { error: redactText(error.message) }
        }
      }
    }
    writeFileSync(path.join(evidenceDir, 'node-ledger.json'), JSON.stringify(ledgers, null, 2))
    if (nodeLog && existsSync(nodeLog)) {
      writeFileSync(path.join(evidenceDir, 'node-agent.jsonl'), redactEvidenceText(readFileSync(nodeLog, 'utf8')))
    }
    const report = {
      mode: 'staging-network-verification',
      ts: new Date().toISOString(),
      portalUrl,
      nodeGatewayUrl,
      nodeId,
      sessionId,
      checks,
      notes,
      passed: checks.every(item => item.ok),
      failures: checks.filter(item => !item.ok).map(item => item.name),
    }
    writeFileSync(path.join(evidenceDir, 'report.json'), JSON.stringify(report, null, 2))
    writeFileSync(path.join(runtimeDir, 'report.json'), JSON.stringify(report, null, 2))
    console.log(JSON.stringify({ passed: report.passed, failures: report.failures, checks: checks.length }, null, 2))
    process.exit(report.passed ? 0 : 1)
  }
}

runWithCleanup()
