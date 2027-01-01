#!/usr/bin/env node
// End-to-end S1 spike run: Portal Node Gateway + two local Node Agents +
// stock DSH Hosts + real Chrome. Writes sanitized evidence under evidence/.

import { execFileSync, spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, writeFileSync } from 'node:fs'
import net from 'node:net'
import path from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import WebSocket from 'ws'

import { launchChrome } from './lib/browser.mjs'
import { redactText } from './lib/common.mjs'
import { NodeLedger } from './lib/ledger.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const runId = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14)
const runtimeDir = path.join(here, '.runtime', `e2e-${runId}`)
const evidenceDir = path.join(here, 'evidence')
mkdirSync(runtimeDir, { recursive: true })
mkdirSync(evidenceDir, { recursive: true })
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0'

const checks = []
const notes = {}
const processes = []
let chrome
let portalUrl
let portalPort
let nodeAId
let nodeBId
let sessionAId
let sessionBId
let nodeARuntime
let nodeBRuntime
let nodeABridgeUrl
let nodeAFixtureUrl
let nodeBBridgeUrl

function record(name, ok, details = {}) {
  checks.push({ name, ok: Boolean(ok), ...details })
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name} ${JSON.stringify(details)}`)
}

async function waitUntil(fn, timeoutMs, label, intervalMs = 100) {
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
  }, 20000, label, 250)
}

async function dismissOnboarding(client) {
  for (let attempt = 0; attempt < 6; attempt += 1) {
    const text = await bodyText(client)
    if (!text.includes('继续')) return
    await client.clickVisibleText('继续')
    await delay(700)
  }
}

async function ensureSidebarSession(client, timeoutMs = 10000) {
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

async function openSessionUntilReady(client, isReady, timeoutMs = 20000) {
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

function spawnLogged(name, command, args, env = {}) {
  const logFile = path.join(runtimeDir, `${name}.log`)
  const fd = openSync(logFile, 'w')
  const child = spawn(command, args, {
    cwd: here,
    env: { ...process.env, ...env },
    stdio: ['ignore', fd, fd],
  })
  closeSync(fd)
  processes.push(child)
  return { child, logFile }
}

async function portalFetch(pathname, options = {}) {
  const response = await fetch(`https://127.0.0.1:${portalPort}${pathname}`, {
    ...options,
    headers: {
      ...(options.body === undefined ? {} : { 'content-type': 'application/json' }),
      ...(options.headers ?? {}),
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
  const row = readLogEvents(logFile).find(item => item.event === event && item[field])
  return row?.[field]
}

async function bridgeStatus(url) {
  const response = await fetch(`${url}/moss/web/bridge/status`)
  if (!response.ok) throw new Error(`bridge status HTTP ${response.status}`)
  return response.json()
}

async function dispatch(nodeId, text, extra = {}) {
  const response = await portalFetch('/__portal/api/dispatch', {
    method: 'POST',
    body: JSON.stringify({ nodeId, text, ...extra }),
  })
  if (response.status !== 202) throw new Error(`dispatch failed: ${response.status} ${JSON.stringify(response.body)}`)
  return response.body
}

async function waitAssignment(assignmentId, expected = 'reported', timeoutMs = 90000) {
  return waitUntil(async () => {
    const state = await getState()
    const assignment = state.assignments.find(item => item.assignmentId === assignmentId)
    if (assignment && assignment.status === expected) return assignment
    return undefined
  }, timeoutMs, `assignment ${assignmentId} -> ${expected}`, 250)
}

async function sha256(buffer) {
  return createHash('sha256').update(buffer).digest('hex')
}

async function streamFetch(url, label) {
  const started = Date.now()
  const response = await fetch(url)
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
    hash: await sha256(buffer),
    chunkCount: chunks.length,
    firstChunkMs: arrivals[0] ?? null,
    lastChunkMs: arrivals[arrivals.length - 1] ?? null,
    totalMs: Date.now() - started,
    text: (response.headers.get('content-type') ?? '').includes('text/event-stream')
      ? buffer.toString('utf8') : undefined,
    label,
  }
}

function wsRoundTrip(url, payloads, expectedCount, timeoutMs = 20000) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { rejectUnauthorized: false, maxPayload: 64 * 1024 * 1024 })
    const timer = setTimeout(() => {
      reject(new Error(`ws timeout ${url}`))
      ws.terminate()
    }, timeoutMs)
    const received = []
    let ready = false
    ws.on('open', () => {
      // fixture sends a ready JSON text frame first; send after it arrives
    })
    ws.on('message', (data, isBinary) => {
      if (!ready) {
        try {
          const parsed = JSON.parse(data.toString('utf8'))
          if (parsed?.type === 'fixture.ws.ready') {
            ready = true
            for (const item of payloads) {
              ws.send(item.data, { binary: item.binary === true })
            }
            return
          }
        } catch { /* fall through */ }
      }
      received.push({ bytes: data.length, isBinary })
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

async function main() {
  const portalPairing = `S1-E2E-${runId.slice(-6)}`
  portalPort = await freePort()
  const portalGatewayUrl = `wss://127.0.0.1:${portalPort}/node-gateway`
  portalUrl = `https://127.0.0.1:${portalPort}`
  const portalRuntime = path.join(runtimeDir, 'portal')
  const portalLog = path.join(runtimeDir, 'portal-gateway.log')
  portalProc = spawnLogged('portal-raw', process.execPath, [
    'portal-gateway.mjs', '--port', String(portalPort),
    '--runtime-dir', portalRuntime, '--pairing-code', portalPairing,
    '--log-file', portalLog,
  ])
  await waitUntil(async () => {
    try {
      const res = await portalFetch('/__portal/health')
      return res.status === 200 && res.body?.ok
    } catch { return false }
  }, 10000, 'portal health')
  const tlsCa = path.join(portalRuntime, 'tls', 'ca-cert.pem')
  record('portal.wss.gateway_ready', true, { portalUrl, portalGatewayUrl, tls: 'self-signed-ca' })

  // ---- Node A: pair, start stock DSH Host, dispatch, duplicate, probe ----
  nodeARuntime = path.join(runtimeDir, 'node-a')
  const projectA = path.join(runtimeDir, 'project-a')
  mkdirSync(projectA, { recursive: true })
  const nodeALog = path.join(runtimeDir, 'node-a.log')
  nodeAProc = spawnLogged('node-a-raw', process.execPath, [
    'node-agent.mjs',
    '--portal-url', portalGatewayUrl,
    '--runtime-dir', nodeARuntime,
    '--project-root', projectA,
    '--node-name', 'local-a',
    '--pairing-code', portalPairing,
    '--tls-ca', tlsCa,
    '--log-file', nodeALog,
  ])
  const stateA = await waitUntil(async () => {
    const state = await getState()
    const node = state.nodes.find(item => item.nodeName === 'local-a')
    return node && node.online && node.lastHeartbeatStats?.hostReady ? state : undefined
  }, 60000, 'node A online + hostReady', 250)
  nodeAId = stateA.nodes.find(node => node.nodeName === 'local-a').nodeId
  record('node.pair_and_hello', stateA.nodes.some(n => n.nodeId === nodeAId && n.online), {
    nodeId: nodeAId, allowedRoots: stateA.nodes.find(n => n.nodeId === nodeAId).allowedRoots,
    heartbeatCount: stateA.nodes.find(n => n.nodeId === nodeAId).heartbeatCount,
  })
  nodeABridgeUrl = findLogField(nodeALog, 'bridge.listening', 'base')
  nodeAFixtureUrl = findLogField(nodeALog, 'fixture.listening', 'base')
  record('node.stock_dsh_loopback', Boolean(findLogField(nodeALog, 'host.ready', 'cookieExchanged')), {
    hostReady: true, bridge: nodeABridgeUrl, fixture: nodeAFixtureUrl,
    dshCommand: findLogField(nodeALog, 'node.starting', 'dshCommand'),
  })

  const firstDispatch = await dispatch(nodeAId, 'Reply with exactly: S1_TURN_OK')
  const assignmentA = await waitAssignment(firstDispatch.assignmentId)
  sessionAId = assignmentA.sessionId
  record('prompt.tunnel_to_dsh_turn_events', assignmentA.status === 'reported'
    && assignmentA.report?.kind === 'ready'
    && String(assignmentA.report?.summary ?? '').includes('S1_TURN_OK')
    && assignmentA.turns.some(t => t.type === 'turn/start')
    && assignmentA.turns.some(t => t.type === 'turn/end'), {
    assignmentId: assignmentA.assignmentId, commandId: assignmentA.commandId,
    sessionId: assignmentA.sessionId, report: assignmentA.report,
    turns: assignmentA.turns,
  })

  const beforeDup = await bridgeStatus(nodeABridgeUrl)
  const stateBeforeDup = await getState()
  const dupEventsBefore = stateBeforeDup.events.filter(e => e.type === 'assignment.accepted' && e.duplicate === true).length
  await portalFetch('/__portal/api/dispatch', {
    method: 'POST',
    body: JSON.stringify({
      nodeId: nodeAId, text: 'Reply with exactly: S1_TURN_OK',
      commandId: firstDispatch.commandId, assignmentId: firstDispatch.assignmentId,
      requestId: firstDispatch.requestId, messageId: firstDispatch.messageId,
      leaseId: firstDispatch.leaseId,
    }),
  })
  await waitUntil(async () => {
    const state = await getState()
    return state.events.filter(e => e.type === 'assignment.accepted' && e.duplicate === true).length > dupEventsBefore
  }, 10000, 'duplicate accepted event', 100)
  await delay(800)
  const afterDup = await bridgeStatus(nodeABridgeUrl)
  const stateAfterDup = await getState()
  const assignmentAfterDup = stateAfterDup.assignments.find(a => a.assignmentId === assignmentA.assignmentId)
  record('duplicate.command_idempotent', afterDup.stats.commands === beforeDup.stats.commands
    && afterDup.stats.events === beforeDup.stats.events
    && assignmentAfterDup.turns.length === assignmentA.turns.length
    && stateAfterDup.events.some(e => e.type === 'assignment.accepted' && e.duplicate === true), {
    commandsBefore: beforeDup.stats.commands, commandsAfter: afterDup.stats.commands,
    eventsBefore: beforeDup.stats.events, eventsAfter: afterDup.stats.events,
    turnsBefore: assignmentA.turns.length, turnsAfter: assignmentAfterDup.turns.length,
    duplicateAccepted: true,
  })

  const probesBefore = (await getState()).probes.length
  await portalFetch('/__portal/api/disconnect-node', {
    method: 'POST', body: JSON.stringify({ nodeId: nodeAId }),
  })
  const probeState = await waitUntil(async () => {
    const state = await getState()
    const fresh = state.probes.slice(probesBefore).find(p => p.answeredAt)
    const node = state.nodes.find(n => n.nodeId === nodeAId)
    return fresh && node?.online ? { state, probe: fresh } : undefined
  }, 20000, 'reconnect probe', 150)
  const probeEntry = probeState.probe.result?.find(item => item.assignmentId === assignmentA.assignmentId)
  record('reconnect.probe', Boolean(probeEntry) && probeEntry.state === 'reported' && probeEntry.executed === true, {
    probeId: probeState.probe.probeId, entries: probeState.probe.result,
    nodeOnlineAfterReconnect: probeState.state.nodes.find(n => n.nodeId === nodeAId)?.online,
    reconnected: probeState.state.events.some(e => e.type === 'node.reconnected' && e.nodeId === nodeAId),
  })

  // ---- Tunnel HTTP / SSE / large / WS ----
  const sse = await streamFetch(`https://127.0.0.1:${portalPort}/__s1/sse?count=3&intervalMs=150`, 'sse')
  const sseEvents = (sse.text?.match(/event: tick/g) ?? []).length
  record('tunnel.http.sse_streaming', sse.status === 200 && sseEvents === 3
    && sse.lastChunkMs - sse.firstChunkMs >= 200, {
    status: sse.status, events: sseEvents, chunkCount: sse.chunkCount,
    firstChunkMs: sse.firstChunkMs, lastChunkMs: sse.lastChunkMs, totalMs: sse.totalMs,
  })
  const large = await streamFetch(`https://127.0.0.1:${portalPort}/__s1/large?bytes=2097152`, 'large')
  const directLarge = await fetch(`${nodeAFixtureUrl}/__s1/large?bytes=2097152`).then(r => r.arrayBuffer())
  const directLargeHash = await sha256(Buffer.from(directLarge))
  record('tunnel.http.large_response', large.status === 200 && large.bytes === 2097152
    && large.hash === directLargeHash, {
    status: large.status, bytes: large.bytes, chunks: large.chunkCount,
    sha256: large.hash, directSha256: directLargeHash, totalMs: large.totalMs,
  })
  const wsEcho = await wsRoundTrip(`wss://127.0.0.1:${portalPort}/__s1/ws`, [
    { data: 'hello-through-tunnel', binary: false },
    { data: Buffer.alloc(300000, 7), binary: true },
  ], 2)
  record('tunnel.ws.text_and_large_binary', wsEcho.length === 2
    && wsEcho[0].isBinary === false && wsEcho[0].bytes === 20
    && wsEcho[1].isBinary === true && wsEcho[1].bytes === 300000, { frames: wsEcho })
  const wsLarge = await wsRoundTrip(`wss://127.0.0.1:${portalPort}/__s1/ws-large?bytes=1048576`,
    [{ data: 'go', binary: false }], 1)
  record('tunnel.ws.large_binary', wsLarge.length === 1 && wsLarge[0].isBinary === true
    && wsLarge[0].bytes === 1048576, { frames: wsLarge })
  const stateAfterTunnel = await getState()
  const nodeBridgeAfterTunnel = await bridgeStatus(nodeABridgeUrl)
  record('tunnel.stats_recorded', stateAfterTunnel.tunnelStats.wsFrames > 0
    && stateAfterTunnel.tunnelStats.httpChunks > 0, {
    portalTunnelStats: stateAfterTunnel.tunnelStats,
    nodeTunnelStats: nodeBridgeAfterTunnel.tunnelStats,
    backpressureObserved: stateAfterTunnel.tunnelStats.maxNodeBufferedAmount > 0
      || nodeBridgeAfterTunnel.tunnelStats.maxBufferedAmount > 0,
  })

  // ---- Node B for multi-host switching ----
  const pairingB = await portalFetch('/__portal/api/pairing', { method: 'POST', body: '{}' })
  if (pairingB.status !== 201) throw new Error('pairing B failed')
  const pairingBData = JSON.parse(readFileSync(pairingB.body.pairingCodeFile, 'utf8'))
  nodeBRuntime = path.join(runtimeDir, 'node-b')
  const projectB = path.join(runtimeDir, 'project-b')
  mkdirSync(projectB, { recursive: true })
  const nodeBLog = path.join(runtimeDir, 'node-b.log')
  nodeBProc = spawnLogged('node-b-raw', process.execPath, [
    'node-agent.mjs',
    '--portal-url', portalGatewayUrl,
    '--runtime-dir', nodeBRuntime,
    '--project-root', projectB,
    '--node-name', 'local-b',
    '--pairing-code', pairingBData.pairingCode,
    '--tls-ca', tlsCa,
    '--log-file', nodeBLog,
  ])
  const stateB = await waitUntil(async () => {
    const state = await getState()
    const node = state.nodes.find(item => item.nodeName === 'local-b')
    return node && node.online && node.lastHeartbeatStats?.hostReady ? state : undefined
  }, 60000, 'node B online + hostReady', 250)
  nodeBId = stateB.nodes.find(node => node.nodeName === 'local-b').nodeId
  nodeBBridgeUrl = findLogField(nodeBLog, 'bridge.listening', 'base')
  const dispatchB = await dispatch(nodeBId, 'Reply with exactly: S1_NODE_B_OK')
  const assignmentB = await waitAssignment(dispatchB.assignmentId)
  sessionBId = assignmentB.sessionId
  record('node_b.paired_and_reported', assignmentB.status === 'reported'
    && assignmentB.report?.kind === 'ready'
    && String(assignmentB.report?.summary ?? '').includes('S1_NODE_B_OK'), {
    nodeBId, assignmentId: assignmentB.assignmentId, sessionBId,
    report: assignmentB.report,
  })

  // ---- Browser: open local session through Portal, interact, then switch node ----
  const debugPort = await freePort()
  chrome = await launchChrome({
    debugPort,
    userDataDir: path.join(runtimeDir, 'chrome'),
    logFile: path.join(runtimeDir, 'chrome.log'),
  })
  await chrome.client.navigate(portalUrl, 5000)
  await waitUiShell(chrome.client, 'DSH UI loaded through Portal')
  await dismissOnboarding(chrome.client)
  await ensureSidebarSession(chrome.client)
  await openSessionUntilReady(chrome.client,
    text => /Reply with exactly: S1[\s_]*TURN[\s_]*OK/.test(text) && text.includes('已完成'))
  await chrome.client.screenshot(path.join(evidenceDir, 'browser-session-a.png'))
  const sessionAText = await chrome.client.evaluate('document.body.innerText.slice(0, 1600)')
  const localBeforeSwitch = await chrome.client.evaluate('JSON.stringify(Object.fromEntries(Object.entries(localStorage)))')
  record('browser.open_local_session_via_portal', /S1[\s_]*TURN[\s_]*OK/.test(sessionAText)
    && sessionAText.includes('已完成'), {
    screenshot: 'evidence/browser-session-a.png', textSnippet: sessionAText.slice(0, 500),
  })

  await chrome.client.typeAndSend('Reply with exactly: S1_UI_OK')
  await delay(700)
  const composerAfterEnter = await chrome.client.evaluate(`(() => {
    const editor = document.querySelector('[role="textbox"][contenteditable="true"]')
      ?? document.querySelector('textarea')
    return editor?.innerText ?? editor?.value ?? ''
  })()`)
  if (composerAfterEnter.includes('S1_UI_OK')) {
    await pressEnter(chrome.client)
  }
  await waitUntil(async () => {
    const text = await bodyText(chrome.client)
    return (text.match(/S1_UI_OK/g) ?? []).length >= 2
  }, 60000, 'UI-sent prompt response', 300)
  await chrome.client.screenshot(path.join(evidenceDir, 'browser-ui-interaction.png'))
  const uiText = await chrome.client.evaluate('document.body.innerText.slice(0, 2200)')
  record('browser.ui_interaction', (uiText.match(/S1_UI_OK/g) ?? []).length >= 2, {
    screenshot: 'evidence/browser-ui-interaction.png', textSnippet: uiText.slice(-900),
  })

  await chrome.client.navigate(
    `${portalUrl}/__portal/select-node?nodeId=${encodeURIComponent(nodeBId)}&next=/`, 5000)
  // Wait for the stock DSH shell to boot under Host B. An onboarding overlay
  // ("继续") may be shown before the sidebar renders.
  await waitUiShell(chrome.client, 'node B UI shell booted')
  await chrome.client.screenshot(path.join(evidenceDir, 'browser-switch-node-b-initial.png'))
  await dismissOnboarding(chrome.client)
  const afterSwitchInitialText = await chrome.client.evaluate('document.body.innerText.slice(0, 1400)')
  const localAfterSwitch = await chrome.client.evaluate('JSON.stringify(Object.fromEntries(Object.entries(localStorage)))')
  await ensureSidebarSession(chrome.client)
  const nodeBMarker = /S1[\s_]*NODE[\s_]*B[\s_]*OK/i
  await openSessionUntilReady(chrome.client,
    text => /Reply with exactly: S1[\s_]*NODE[\s_]*B[\s_]*OK/.test(text) && text.includes('已完成'))
  await chrome.client.screenshot(path.join(evidenceDir, 'browser-switch-node-b.png'))
  const switchedText = await chrome.client.evaluate('document.body.innerText.slice(0, 1600)')
  const localAfterOpenB = await chrome.client.evaluate('JSON.stringify(Object.fromEntries(Object.entries(localStorage)))')
  const consoleErrors = chrome.client.console.filter(entry => entry.type === 'error')
  const logErrors = chrome.client.logs.filter(entry => entry.level === 'error')
  const parsedLocalBefore = JSON.parse(localBeforeSwitch)
  const parsedLocalAfter = JSON.parse(localAfterSwitch)
  const parsedLocalAfterOpenB = JSON.parse(localAfterOpenB)
  const currentBefore = String(parsedLocalBefore['dsh.sessions.current'] ?? '')
  const currentAfterSwitch = String(parsedLocalAfter['dsh.sessions.current'] ?? '')
  const currentAfterOpenB = String(parsedLocalAfterOpenB['dsh.sessions.current'] ?? '')
  notes.multiHost = {
    observation: 'Host B loads under the same Portal origin; after the onboarding overlay is dismissed, '
      + 'the stock DSH shell still holds origin-scoped localStorage state from Host A '
      + '(dsh.sessions.current), so it does not auto-open a Host B session; the session list renders and '
      + 'manually selecting Host B\'s session works and updates localStorage. No console errors.',
    sessionAId, sessionBId,
    localStorageBefore: {
      current: currentBefore, keys: Object.keys(parsedLocalBefore),
    },
    localStorageAfterInitialSwitch: {
      current: currentAfterSwitch, keys: Object.keys(parsedLocalAfter),
    },
    localStorageAfterOpenB: {
      current: currentAfterOpenB, keys: Object.keys(parsedLocalAfterOpenB),
    },
    initialTextSnippet: afterSwitchInitialText.slice(0, 600),
    afterOpenBSnippet: switchedText.slice(0, 600),
    consoleErrors, logErrors,
  }
  record('browser.multi_host_switch_behavior', nodeBMarker.test(switchedText)
    && switchedText.includes('已完成') && consoleErrors.length === 0 && logErrors.length === 0, {
    sameOrigin: `${portalUrl}`,
    sessionStateLeakedAcrossHosts: currentAfterSwitch.includes(sessionAId)
      && !currentAfterSwitch.includes(sessionBId),
    localStorageCurrentBefore: currentBefore,
    localStorageCurrentAfterSwitch: currentAfterSwitch,
    localStorageCurrentAfterOpenB: currentAfterOpenB,
    note: 'same-origin localStorage is shared; Host B does not auto-open; manual click opens Host B session',
  })

  // ---- Allowed-root rejection smoke ----
  const rejected = await portalFetch('/__portal/api/dispatch', {
    method: 'POST',
    body: JSON.stringify({ nodeId: nodeAId, text: 'should be rejected', projectRoot: '/etc' }),
  })
  if (rejected.status === 202) {
    const rejectedState = await waitUntil(async () => {
      const state = await getState()
      const assignment = state.assignments.find(a => a.assignmentId === rejected.body.assignmentId)
      return assignment && assignment.status === 'rejected' ? assignment : undefined
    }, 10000, 'allowed-root rejection', 100)
    record('security.allowed_root_reject', rejectedState.status === 'rejected'
      && rejectedState.rejected?.code === 'E_OUTSIDE_ALLOWED_ROOT', {
      assignmentId: rejectedState.assignmentId, rejected: rejectedState.rejected,
    })
  } else {
    record('security.allowed_root_reject', false, { status: rejected.status, body: rejected.body })
  }

  // ---- Evidence snapshots while running ----
  const finalState = await getState()
  writeFileSync(path.join(evidenceDir, 'portal-state.json'), JSON.stringify(finalState, null, 2))
  const ledgerStateA = await bridgeStatus(nodeABridgeUrl).catch(() => null)
  const ledgerStateB = await bridgeStatus(nodeBBridgeUrl).catch(() => null)
  notes.bridgeStatus = { nodeA: ledgerStateA, nodeB: ledgerStateB }

  // Listening sockets evidence (loopback-only check).
  try {
    const pids = new Set()
    for (const child of [portalProc.child, nodeAProc.child, nodeBProc?.child].filter(Boolean)) {
      pids.add(child.pid)
      try {
        const children = execFileSync('pgrep', ['-P', String(child.pid)], { encoding: 'utf8' })
          .trim().split(/\s+/).filter(Boolean).map(Number)
        for (const pid of children) pids.add(pid)
      } catch { /* no children */ }
    }
    const lsof = execFileSync('lsof', [
      '-nP', '-a', '-p', [...pids].join(','), '-iTCP', '-sTCP:LISTEN',
    ], { encoding: 'utf8' })
    const sanitized = lsof.replace(/token=[^\s&]+/g, 'token=[redacted]')
    writeFileSync(path.join(evidenceDir, 'listening-sockets.txt'), sanitized)
    const dataLines = sanitized.split('\n').filter(line => line.trim() !== '').slice(1)
    const bad = dataLines.filter(line => !/127\.0\.0\.1:\d+|\[::1\]:\d+/.test(line)
      || /\s(?:\*|0\.0\.0\.0|\[::\]):\d+/.test(line))
    record('security.loopback_only_listeners', dataLines.length > 0 && bad.length === 0, {
      pids: [...pids],
      listeningLines: dataLines.length,
      nonLoopbackLines: bad.slice(0, 5),
    })
  } catch (error) {
    record('security.loopback_only_listeners', false, { error: redactText(error.message) })
  }
}

let nodeAProc
let nodeBProc
let portalProc

async function runWithCleanup() {
  // Re-declare process handles from main's lexical scope by assigning globals
  // via the spawnLogged return values is handled inside main through closures
  // below; this wrapper only owns cleanup of all spawned children.
  try {
    await main()
  } catch (error) {
    record('e2e.unexpected_error', false, { error: redactText(error?.stack ?? error?.message ?? String(error)) })
  } finally {
    try { chrome?.client?.close() } catch { /* ignore */ }
    try { chrome?.child?.kill('SIGTERM') } catch { /* ignore */ }
    for (const child of processes) {
      try { child.kill('SIGTERM') } catch { /* ignore */ }
    }
    await delay(1200)
    for (const child of processes) {
      try { child.kill('SIGKILL') } catch { /* ignore */ }
    }

    // Export sanitized ledgers after Node Agents have released SQLite.
    const ledgers = {}
    for (const [label, dir] of [['nodeA', nodeARuntime], ['nodeB', nodeBRuntime]]) {
      if (!dir) continue
      const dbPath = path.join(dir, 'node-ledger.sqlite')
      if (!existsSync(dbPath)) continue
      try {
        const ledger = new NodeLedger(dbPath)
        ledgers[label] = ledger.exportForEvidence()
        ledger.close()
      } catch (error) {
        ledgers[label] = { error: redactText(error.message) }
      }
    }
    writeFileSync(path.join(evidenceDir, 'node-ledgers.json'), JSON.stringify(ledgers, null, 2))

    // Copy logs (already redacted by the producers) and build protocol samples.
    for (const [name, file] of [
      ['portal-gateway.jsonl', path.join(runtimeDir, 'portal-gateway.log')],
      ['node-a.jsonl', path.join(runtimeDir, 'node-a.log')],
      ['node-b.jsonl', path.join(runtimeDir, 'node-b.log')],
    ]) {
      if (existsSync(file)) {
        const text = readFileSync(file, 'utf8')
        writeFileSync(path.join(evidenceDir, name), redactEvidenceText(text))
      }
    }
    const ledgerA = ledgers.nodeA?.commands?.[0]
    const protocolSamples = {
      envelopeV1: ledgerA ? {
        schema: ledgerA.envelopeSchema,
        kind: ledgerA.envelopeKind,
        metadata: ledgerA.envelopeMetadata,
      } : undefined,
      command: ledgerA ? {
        commandId: ledgerA.commandId, assignmentId: ledgerA.assignmentId,
        requestId: ledgerA.requestId, messageId: ledgerA.messageId,
        leaseId: ledgerA.leaseId, nodeId: ledgerA.nodeId, state: ledgerA.state,
      } : undefined,
      events: ledgers.nodeA?.events?.map(event => ({
        eventId: event.eventId, wireType: event.wireType,
        assignmentId: event.assignmentId, sessionId: event.sessionId,
        frameType: event.frame?.type, kind: event.frame?.kind,
        event: event.frame?.event?.type, reasonKind: event.frame?.event?.reasonKind,
        ackedAt: event.ackedAt,
      })),
      probe: ledgers.nodeA?.probes?.[0],
    }
    writeFileSync(path.join(evidenceDir, 'protocol-samples.json'), JSON.stringify(protocolSamples, null, 2))

    const report = {
      runId,
      platform: { platform: process.platform, arch: process.arch, node: process.version, dsh: '0.2.3-alpha.2' },
      portalUrl,
      nodeAId, nodeBId, sessionAId, sessionBId,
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

function redactEvidenceText(text) {
  return text
    .replace(/token=[^\s"&]+/gi, 'token=[redacted]')
    .replace(/nt_[A-Za-z0-9._~+/-]+/g, 'nt_[redacted]')
    .replace(/PAIR-[A-Z0-9]+/g, 'PAIR-[redacted]')
}

runWithCleanup()
