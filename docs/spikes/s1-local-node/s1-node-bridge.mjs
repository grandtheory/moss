// S1 spike Host-side plugin (copied into the throwaway DSH profile only).
//
// This is NOT a modification of stock DSH or of Moss's existing web/src
// plugins. It uses public DSH plugin APIs (sessionController + session/event)
// to let the loopback Node Bridge ask the local stock Host to create/prompt a
// session and receive turn events. All traffic to the bridge is 127.0.0.1.

import { setTimeout as delay } from 'node:timers/promises'

export const name = 's1-node-bridge'
export const inject = ['sessionController']

const BRIDGE_URL = (process.env.S1_NODE_BRIDGE_URL ?? '').replace(/\/+$/, '')
const PROJECT_ROOT = process.env.S1_PROJECT_ROOT ?? process.cwd()
const POLL_WAIT_MS = 1500
const POST_TIMEOUT_MS = 3000

function assistantText(message) {
  const content = message?.content
  if (!Array.isArray(content)) return undefined
  const text = content
    .filter(block => block?.type === 'text' && typeof block.text === 'string')
    .map(block => block.text)
    .join('\n')
    .trim()
  if (text === '') return undefined
  return text.length > 1000 ? `${text.slice(0, 1000)}…` : text
}

function log(ctx, message) {
  try { ctx.logger?.info?.(`s1-node-bridge: ${message}`) } catch { /* best effort */ }
}

function warn(ctx, message) {
  try { ctx.logger?.warn?.(`s1-node-bridge: ${message}`) } catch { /* best effort */ }
}

async function post(ctx, path, body) {
  const response = await fetch(`${BRIDGE_URL}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(POST_TIMEOUT_MS),
  })
  if (!response.ok) {
    throw new Error(`${path}: HTTP ${response.status}`)
  }
  return response.json().catch(() => ({}))
}

export function apply(ctx) {
  if (BRIDGE_URL === '') {
    warn(ctx, 'S1_NODE_BRIDGE_URL is not configured; bridge plugin idle')
    return
  }
  const controller = typeof ctx.get === 'function'
    ? ctx.get('sessionController') : ctx.sessionController
  if (controller === undefined || typeof controller.prompt !== 'function') {
    warn(ctx, 'sessionController unavailable; bridge plugin idle')
    return
  }

  let stopped = false
  let pollTimer
  let promptCalls = 0
  const activeBySession = new Map()
  const lastAssistant = new Map()
  let eventChain = Promise.resolve()

  function queueEvent(ctxInfo, session, event, extra = {}) {
    const payload = {
      sessionId: session.id,
      event: {
        type: event.type,
        ...(event.seq === undefined ? {} : { seq: event.seq }),
        ...(event.time === undefined ? {} : { time: event.time }),
        ...(event.data === undefined ? {} : { data: event.data }),
      },
      assignmentId: ctxInfo?.assignmentId ?? null,
      requestId: ctxInfo?.requestId ?? null,
      messageId: ctxInfo?.messageId ?? null,
      commandId: ctxInfo?.commandId ?? null,
      ...extra,
    }
    // The ledger owns ordering; keep one POST chain so turn/start cannot
    // arrive after turn/end because of parallel fetch calls.
    eventChain = eventChain
      .then(() => post(ctx, '/moss/web/bridge/events', payload))
      .catch(error => warn(ctx, `event ${session.id}/${event.type} failed: ${error.message ?? error}`))
  }

  ctx.on('session/event', (session, event) => {
    if (stopped) return
    if (event?.type === 'assistant/message') {
      const text = assistantText(event.data?.message)
      if (text !== undefined) lastAssistant.set(session.id, text)
      return
    }
    if (event?.type !== 'turn/start' && event?.type !== 'turn/end') return
    const ctxInfo = activeBySession.get(session.id)
    if (ctxInfo === undefined) return
    if (event.type === 'turn/end') {
      const lastAssistantMessage = lastAssistant.get(session.id)
      lastAssistant.delete(session.id)
      activeBySession.delete(session.id)
      queueEvent(ctxInfo, session, event, {
        lastAssistantMessage,
        ...(event.data?.reason?.kind === undefined ? {} : { reasonKind: event.data.reason.kind }),
      })
      return
    }
    queueEvent(ctxInfo, session, event)
  })

  async function handleCommand(command) {
    let sessionId = command.sessionId ?? undefined
    try {
      if (sessionId === undefined || sessionId === null || sessionId === '') {
        const created = await controller.create({ cwd: command.projectRoot || PROJECT_ROOT })
        sessionId = created?.sessionId
        if (typeof sessionId !== 'string' || sessionId === '') {
          throw new Error('sessionController.create returned no sessionId')
        }
      }
      activeBySession.set(sessionId, {
        assignmentId: command.assignmentId,
        requestId: command.requestId,
        messageId: command.messageId,
        commandId: command.commandId,
      })
      promptCalls += 1
      // controller.prompt(request, signal) dereferences the signal; supply a
      // local AbortSignal just like the stock tools do.
      const result = await controller.prompt({
        sessionId,
        requestId: command.requestId,
        mode: 'queue',
        content: [{ type: 'text', text: command.text }],
      }, new AbortController().signal)
      await post(ctx, '/moss/web/bridge/command-result', {
        commandId: command.commandId,
        assignmentId: command.assignmentId,
        requestId: command.requestId,
        messageId: command.messageId,
        ok: true,
        sessionId,
        accepted: result?.accepted === true,
        promptCalls,
      }).catch(error => warn(ctx, `command-result failed: ${error.message ?? error}`))
      log(ctx, `prompt accepted command=${command.commandId} session=${sessionId}`)
    } catch (error) {
      if (sessionId !== undefined && sessionId !== null) activeBySession.delete(sessionId)
      await post(ctx, '/moss/web/bridge/command-result', {
        commandId: command.commandId,
        assignmentId: command.assignmentId,
        requestId: command.requestId,
        messageId: command.messageId,
        ok: false,
        sessionId: sessionId ?? null,
        promptCalls,
        error: error instanceof Error ? error.message : String(error),
      }).catch(() => {})
      warn(ctx, `command ${command.commandId} failed: ${error instanceof Error ? error.message : error}`)
    }
  }

  async function pollOnce() {
    if (stopped) return
    let status = 0
    try {
      const response = await fetch(
        `${BRIDGE_URL}/moss/web/bridge/commands/next?waitMs=${POLL_WAIT_MS}`,
        { signal: AbortSignal.timeout(POLL_WAIT_MS + 2000) },
      )
      status = response.status
      if (status === 200) {
        const command = await response.json()
        await handleCommand(command)
        return
      }
      if (status !== 204 && status !== 404) {
        warn(ctx, `bridge poll returned HTTP ${status}`)
        await delay(500)
      }
    } catch (error) {
      if (!stopped) {
        warn(ctx, `bridge poll failed: ${error instanceof Error ? error.message : error}`)
        await delay(500)
      }
    }
  }

  async function loop() {
    while (!stopped) {
      await pollOnce()
      if (stopped) break
      await delay(20)
    }
  }

  // Report readiness once so the Node Agent knows the plugin activated.
  void post(ctx, '/moss/web/bridge/ready', {
    pid: process.pid,
    projectRoot: PROJECT_ROOT,
  }).catch(error => warn(ctx, `ready post failed: ${error.message ?? error}`))

  ctx.effect(() => {
    void loop()
    return () => {
      stopped = true
      if (pollTimer !== undefined) clearTimeout(pollTimer)
    }
  })
  log(ctx, `loopback bridge polling ${BRIDGE_URL}`)
}
