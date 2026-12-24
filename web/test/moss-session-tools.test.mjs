import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, inject, name } from '../src/moss-session-tools.mjs'

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

const OVERVIEW = {
  tasks: [{
    taskId: 't_1',
    title: '竞品分析',
    descriptionPreview: '比较三家定价',
    archived: false,
    updatedAt: '2026-12-13T00:00:00Z',
    sessions: [{
      sessionId: 's_worker',
      label: '定价收集',
      status: 'ACTIVE',
      running: false,
      routingState: 'WAITING_INPUT',
      lastAssistantMessage: '还差官方价格页',
      latestResult: {
        summary: '完成两部分',
        openQuestions: ['官方价格页待补'],
        nextSteps: ['补价格页'],
      },
    }],
  }],
}

function fakeControl() {
  const requests = []
  const state = {
    dispatchContext: {
      taskId: 't_1', taskTitle: '竞品分析', sessionId: 's_worker',
      label: '定价收集', status: 'ACTIVE', running: false, archived: false,
    },
    dispatchStatus: 200,
    dispatchCode: 'E_SESSION_NOT_FOUND',
    detail: {
      taskId: 't_1', taskTitle: '竞品分析', archived: false,
      sessionId: 's_worker', label: '定价收集', role: 'WORKER',
      status: 'DORMANT', state: 'DORMANT', resumable: true, dormant: true,
      running: false, lastActiveAt: '2026-12-16T00:00:00Z',
      lastTurn: { status: 'COMPLETED', reason: 'completed', errorCode: null, errorMessage: null, turn: 2 },
      latestResult: null, lastAssistantMessage: '还差官方价格页', attention: [],
    },
    stopStopped: true,
    eventsFails: false,
    assignmentCreated: true,
  }
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      const parsed = body === '' ? undefined : JSON.parse(body)
      requests.push({
        path: request.url,
        method: request.method,
        authorization: request.headers.authorization,
        body: parsed,
      })
      response.setHeader('Content-Type', 'application/json')
      if (request.method === 'POST' && request.url === '/moss/web/assignments') {
        response.end(JSON.stringify({
          assignment: { assignmentId: 'asg_test_1' },
          created: state.assignmentCreated !== false,
        }))
      } else if (request.method === 'POST' && request.url.startsWith('/moss/web/assignments/')) {
        response.end(JSON.stringify({ accepted: true }))
      } else if (request.method === 'GET' && request.url.startsWith('/moss/web/assignments?')) {
        response.end(JSON.stringify({ assignments: [] }))
      } else if (request.method === 'GET' && request.url.startsWith('/moss/web/overview')) {
        response.end(JSON.stringify(OVERVIEW))
      } else if (request.method === 'GET' && /\/detail\?/.test(request.url)) {
        response.end(JSON.stringify(state.detail))
      } else if (request.method === 'GET' && /\/children$/.test(request.url)) {
        response.end(JSON.stringify({ children: [] }))
      } else if (request.method === 'GET' && /\/dispatch-context\?/.test(request.url)) {
        if (state.dispatchStatus !== 200) {
          response.writeHead(state.dispatchStatus, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: state.dispatchCode }))
          return
        }
        response.end(JSON.stringify(state.dispatchContext))
      } else if (request.method === 'POST' && /\/stop$/.test(request.url)) {
        const stopped = parsed !== undefined && typeof parsed.stopped === 'boolean'
          ? parsed.stopped
          : state.stopStopped
        response.end(JSON.stringify(parsed?.clearQueue
          ? { stopped, clearedQueue: parsed.clearedQueue ?? 0 }
          : { stopped }))
      } else if (request.method === 'POST' && request.url === '/moss/web/events') {
        if (state.eventsFails) {
          response.writeHead(500, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_INTERNAL' }))
          return
        }
        response.end('{"accepted":true}')
      } else {
        response.end('{"accepted":true}')
      }
    })
  })
  servers.push(server)
  return new Promise(resolve => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ requests, state, url: `http://127.0.0.1:${server.address().port}` })
    })
  })
}

function fakeContext() {
  const tools = []
  const prompted = []
  const cancelled = []
  const logs = []
  const cancelError = { value: undefined }
  const promptError = { value: undefined }
  const services = new Map()
  const controller = {
    stateValue: { sessionId: 's_worker', active: true, running: true, queue: [] },
    queueRemoved: [],
    async state() { return this.stateValue },
    async updateQueue(request) {
      this.queueRemoved.push(request)
      return { accepted: true }
    },
    async prompt(request, signal) {
      prompted.push({ request, signal })
      if (promptError.value !== undefined) throw promptError.value
      return { accepted: true }
    },
    async cancel(request) {
      if (cancelError.value !== undefined) throw cancelError.value
      cancelled.push(request)
      return { accepted: true }
    },
  }
  services.set('sessionController', controller)
  const ctx = {
    provide(serviceName, value) { services.set(serviceName, value) },
    get(serviceName) { return services.get(serviceName) },
    logger: {
      info: message => logs.push(['info', message]),
      warn: message => logs.push(['warn', message]),
      debug: message => logs.push(['debug', message]),
      error: message => logs.push(['error', message]),
    },
    tools: {
      register(tool) {
        tools.push(tool)
        return () => {}
      },
    },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return { ctx, tools, prompted, cancelled, cancelError, promptError, logs, services, controller }
}

async function configured() {
  const control = await fakeControl()
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  const fake = fakeContext()
  apply(fake.ctx)
  return { control, ...fake }
}

function tool(tools, toolName) {
  const found = tools.find(candidate => candidate.name === toolName)
  assert.ok(found, `missing tool ${toolName}`)
  return found
}

function exec(sessionId = 's_main') {
  return {
    agent: { session: { id: sessionId, header: {} } },
    callId: 'call-1',
    signal: new AbortController().signal,
  }
}

const ARGS = {
  taskId: 't_1',
  sessionId: 's_worker',
  reason: '这条会话的待决问题是官方价格页待补',
  basis: 'STRONG',
  message: '补官方价格页，写进 files/pricing.md',
}

function eventRequests(control) {
  return control.requests.filter(request => request.path === '/moss/web/events')
}

async function waitFor(predicate, label, timeout = 1000) {
  const start = Date.now()
  while (!predicate()) {
    if (Date.now() - start > timeout) {
      assert.fail(`timed out waiting for ${label}`)
    }
    await new Promise(resolve => setTimeout(resolve, 10))
  }
}

test('registers the session tools', async () => {
  const { tools } = await configured()
  assert.equal(name, 'moss-session-tools')
  assert.deepEqual(inject, ['tools', 'sessionController'])
  assert.deepEqual(tools.map(candidate => candidate.name).sort(),
    ['session_continue', 'session_detail', 'session_overview', 'session_stop'])
  assert.deepEqual(tool(tools, 'session_continue').parameters.required,
    ['taskId', 'sessionId', 'reason', 'basis', 'message'])
})

test('session_overview sends the actor and filters to Control', async () => {
  const fake = await configured()
  const result = await tool(fake.tools, 'session_overview').execute(
    { archived: 'all', sessions: 5 }, exec())

  assert.equal(result.tasks[0].taskId, 't_1')
  const request = fake.control.requests[0]
  assert.equal(request.method, 'GET')
  const url = new URL(request.path, 'http://127.0.0.1')
  assert.equal(url.pathname, '/moss/web/overview')
  assert.equal(url.searchParams.get('actorSessionId'), 's_main')
  assert.equal(url.searchParams.get('archived'), 'all')
  assert.equal(url.searchParams.get('sessions'), '5')
  assert.equal(request.authorization, 'Bearer service-token')
})

test('session_overview defaults to no archived or sessions parameters', async () => {
  const fake = await configured()
  await tool(fake.tools, 'session_overview').execute({}, exec())
  const url = new URL(fake.control.requests[0].path, 'http://127.0.0.1')
  assert.equal(url.searchParams.get('archived'), null)
  assert.equal(url.searchParams.get('sessions'), null)
})

test('session_overview rejects an out-of-range sessions value', async () => {
  const fake = await configured()
  for (const sessions of [0, 11, 2.5]) {
    await assert.rejects(
      tool(fake.tools, 'session_overview').execute({ sessions }, exec()),
      error => error.code === 'E_BAD_ARGS')
  }
  assert.equal(fake.control.requests.length, 0)
})

test('session_continue wakes the target and records SESSION_CONTINUED', async () => {
  const fake = await configured()
  const context = exec()
  const result = await tool(fake.tools, 'session_continue').execute(ARGS, context)

  assert.equal(fake.prompted.length, 1)
  const prompt = fake.prompted[0].request
  assert.equal(prompt.sessionId, 's_worker')
  assert.equal(prompt.mode, 'queue')
  assert.equal(typeof prompt.requestId, 'string')
  assert.equal(prompt.content[0].type, 'text')
  assert.equal(prompt.content[0].text,
    '【来自主会话｜关联：这条会话的待决问题是官方价格页待补】\n\n'
    + '补官方价格页，写进 files/pricing.md')
  assert.equal(fake.prompted[0].signal, context.signal)

  const contextRequest = fake.control.requests[0]
  const contextUrl = new URL(contextRequest.path, 'http://127.0.0.1')
  assert.equal(contextUrl.pathname, '/moss/web/session/s_worker/dispatch-context')
  assert.equal(contextUrl.searchParams.get('actorSessionId'), 's_main')
  assert.equal(contextUrl.searchParams.get('taskId'), 't_1')

  await waitFor(() => eventRequests(fake.control).length === 1, 'SESSION_CONTINUED event')
  const events = eventRequests(fake.control)
  assert.equal(events.length, 1)
  assert.equal(events[0].body.sessionId, 's_worker')
  assert.equal(events[0].body.type, 'SESSION_CONTINUED')
  assert.equal(events[0].body.eventId, `evt_dispatch_${prompt.requestId}`)
  assert.equal(events[0].body.payload.source, 'MAIN')
  assert.equal(events[0].body.payload.actorSessionId, 's_main')
  assert.equal(events[0].body.payload.targetTaskId, 't_1')
  assert.equal(events[0].body.payload.targetSessionId, 's_worker')
  assert.equal(events[0].body.payload.requestId, prompt.requestId)
  assert.equal(events[0].body.payload.assignmentId, 'asg_test_1')
  assert.equal(events[0].body.assignmentId, 'asg_test_1')
  assert.equal(events[0].body.source, 'MAIN_ASSIGNMENT')
  assert.equal(typeof events[0].body.messageId, 'string')
  assert.equal(events[0].body.payload.basis, 'STRONG')
  assert.equal(events[0].body.payload.queued, false)
  assert.equal(events[0].body.payload.reason, ARGS.reason)
  assert.equal(events[0].body.payload.messagePreview, ARGS.message)

  assert.deepEqual(result.target, {
    taskId: 't_1', taskTitle: '竞品分析', sessionId: 's_worker', label: '定价收集',
  })
  assert.equal(result.queued, false)
  assert.equal(result.requestId, prompt.requestId)
})

test('session_continue queues a running session only when asked', async () => {
  const fake = await configured()
  fake.control.state.dispatchContext = { ...fake.control.state.dispatchContext, running: true }

  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_SESSION_BUSY')
  assert.equal(fake.prompted.length, 0)
  assert.equal(eventRequests(fake.control).length, 0)

  const result = await tool(fake.tools, 'session_continue').execute(
    { ...ARGS, queued: true }, exec())
  assert.equal(fake.prompted.length, 1)
  assert.equal(result.queued, true)
  await waitFor(() => eventRequests(fake.control).length === 1, 'queued SESSION_CONTINUED event')
  assert.equal(eventRequests(fake.control)[0].body.payload.queued, true)
})

test('session_continue refuses an archived project or ended session', async () => {
  const fake = await configured()
  const base = fake.control.state.dispatchContext
  fake.control.state.dispatchContext = { ...base, archived: true }
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_TASK_ARCHIVED')

  fake.control.state.dispatchContext = { ...base, status: 'ENDED' }
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_SESSION_ENDED')

  assert.equal(fake.prompted.length, 0)
  assert.equal(eventRequests(fake.control).length, 0)
})

test('session_continue surfaces Control ownership errors', async () => {
  const fake = await configured()
  fake.control.state.dispatchStatus = 409
  fake.control.state.dispatchCode = 'E_TASK_SESSION_MISMATCH'
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_TASK_SESSION_MISMATCH'
        && error.statusCode === 409)
  assert.equal(fake.prompted.length, 0)
})

test('session_continue surfaces a non-main-session denial', async () => {
  const fake = await configured()
  fake.control.state.dispatchStatus = 403
  fake.control.state.dispatchCode = 'E_ACCESS_DENIED'
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_ACCESS_DENIED' && error.statusCode === 403)
  assert.equal(fake.prompted.length, 0)
})

test('session_continue reports a failed prompt delivery', async () => {
  const fake = await configured()
  fake.promptError.value = new Error('transport closed')
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_MESSAGE_FAILED')
  assert.equal(eventRequests(fake.control).length, 0)
})

test('session_continue reports an unreachable Control', async () => {
  const fake = await configured()
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1'
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_UNAVAILABLE')
  assert.equal(fake.prompted.length, 0)
})

test('session_continue counts limits in Unicode characters', async () => {
  const fake = await configured()
  const reason = '😀'.repeat(200)
  await tool(fake.tools, 'session_continue').execute(
    { ...ARGS, reason }, exec())
  assert.equal(fake.prompted.length, 1)

  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(
      { ...ARGS, reason: '😀'.repeat(201) }, exec()),
    error => error.code === 'E_BAD_ARGS')
  assert.equal(fake.prompted.length, 1)

  // 4000 个 emoji 是 4000 个 code point，服务端合法；UTF-16 长度会是 8000。
  await tool(fake.tools, 'session_continue').execute(
    { ...ARGS, message: '😀'.repeat(4000) }, exec())
  assert.equal(fake.prompted.length, 2)
})

test('session_continue truncates messagePreview by code point', async () => {
  const fake = await configured()
  const message = '😀'.repeat(201)
  await tool(fake.tools, 'session_continue').execute({ ...ARGS, message }, exec())
  await waitFor(() => eventRequests(fake.control).length === 1, 'SESSION_CONTINUED event')
  const preview = eventRequests(fake.control)[0].body.payload.messagePreview
  assert.equal(preview, '😀'.repeat(200))
  assert.equal(Array.from(preview).length, 200)
})

test('session_continue creates the assignment and dispatches before waking the target', async () => {
  const fake = await configured()
  const controller = fake.services.get('sessionController')
  const originalPrompt = controller.prompt.bind(controller)
  let beforePrompt
  controller.prompt = async (request, signal) => {
    beforePrompt = fake.control.requests.map(entry => ({
      method: entry.method, path: entry.path, body: entry.body,
    }))
    return originalPrompt(request, signal)
  }
  const result = await tool(fake.tools, 'session_continue').execute(ARGS, exec())
  assert.equal(Object.hasOwn(result, 'assignmentId'), false)
  const create = beforePrompt.find(entry =>
    entry.method === 'POST' && entry.path === '/moss/web/assignments')
  assert.ok(create, 'assignment must be created before prompt')
  const prompt = fake.prompted[0].request
  assert.equal(create.body.requestId, prompt.requestId)
  assert.equal(create.body.actorSessionId, 's_main')
  assert.equal(create.body.targetSessionId, 's_worker')
  assert.equal(create.body.mode, 'continue')
  assert.equal(create.body.title, '定价收集')
  const envelope = JSON.parse(prompt.content[1].text)
  assert.equal(envelope.metadata.assignmentId, 'asg_test_1')
  assert.equal(create.body.briefMessageId, envelope.messageId)
  const dispatched = beforePrompt.find(entry =>
    entry.path === '/moss/web/assignments/asg_test_1/delivery'
    && entry.body?.action === 'dispatched')
  assert.ok(dispatched, 'dispatch fact must be written before prompt')
  assert.ok(Date.parse(dispatched.body.leaseExpiresAt) > Date.now())
  assert.equal(beforePrompt.some(entry => entry.body?.action === 'acked'), false)
  await waitFor(() => fake.control.requests.some(entry =>
    entry.path === '/moss/web/assignments/asg_test_1/delivery'
    && entry.body?.action === 'acked'), 'acked delivery fact')
})

test('session_continue does not re-prompt when the assignment already exists', async () => {
  const fake = await configured()
  fake.control.state.assignmentCreated = false
  const result = await tool(fake.tools, 'session_continue').execute(ARGS, exec())
  assert.equal(Object.hasOwn(result, 'assignmentId'), false)
  assert.equal(result.duplicate, true)
  assert.equal(fake.prompted.length, 0)
  assert.equal(fake.control.requests.some(entry =>
    entry.path.startsWith('/moss/web/assignments/asg_test_1/')), false)
  assert.equal(eventRequests(fake.control).length, 0)
})

test('session_continue validates its arguments before calling Control', async () => {
  const fake = await configured()
  const cases = [
    [{ ...ARGS, taskId: '  ' }, 'E_BAD_ARGS'],
    [{ ...ARGS, basis: 'WEAK' }, 'E_BAD_ARGS'],
    [{ ...ARGS, reason: 'x'.repeat(201) }, 'E_BAD_ARGS'],
    [{ ...ARGS, message: 'x'.repeat(4001) }, 'E_BAD_ARGS'],
    [{ ...ARGS, queued: 'yes' }, 'E_BAD_ARGS'],
  ]
  for (const [args, code] of cases) {
    await assert.rejects(
      tool(fake.tools, 'session_continue').execute(args, exec()),
      error => error.code === code)
  }
  assert.equal(fake.control.requests.length, 0)
})

test('session_continue still succeeds when the event write fails', async () => {
  const fake = await configured()
  fake.control.state.eventsFails = true
  const result = await tool(fake.tools, 'session_continue').execute(ARGS, exec())
  assert.equal(result.target.sessionId, 's_worker')
  assert.equal(fake.prompted.length, 1)
  await waitFor(
    () => fake.logs.some(([level]) => level === 'warn'), 'SESSION_CONTINUED warn log')
})

test('session_continue reports a missing stock sessionController', async () => {
  const fake = await configured()
  fake.services.delete('sessionController')
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_NO_SESSION_CONTROLLER')
  assert.equal(eventRequests(fake.control).length, 0)
})

test('session_stop cancels in the Host and records the outcome', async () => {
  const fake = await configured()
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker' }, exec())

  assert.deepEqual(result, { stopped: true })
  assert.deepEqual(fake.cancelled, [{ sessionId: 's_worker' }])
  const contextRequest = fake.control.requests[0]
  const contextUrl = new URL(contextRequest.path, 'http://127.0.0.1')
  assert.equal(contextUrl.pathname, '/moss/web/session/s_worker/dispatch-context')
  assert.equal(contextUrl.searchParams.get('taskId'), 't_1')
  const request = fake.control.requests[1]
  assert.equal(request.method, 'POST')
  assert.equal(request.path, '/moss/web/session/s_worker/stop')
  assert.deepEqual(request.body, {
    actorSessionId: 's_main', taskId: 't_1', stopped: true,
  })
})

test('session_stop records stopped=false when the Host has nothing to cancel', async () => {
  const fake = await configured()
  fake.cancelError.value = Object.assign(new Error('session not attached'),
    { code: 'session/not-found' })
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker' }, exec())

  assert.deepEqual(result, { stopped: false })
  assert.deepEqual(fake.control.requests[1].body, {
    actorSessionId: 's_main', taskId: 't_1', stopped: false,
  })
})

test('session_stop does not cancel an ended session or an archived project', async () => {
  const fake = await configured()
  fake.control.state.dispatchContext = {
    ...fake.control.state.dispatchContext, status: 'ENDED',
  }
  const ended = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker' }, exec())
  assert.deepEqual(ended, { stopped: false })
  assert.equal(fake.cancelled.length, 0)

  fake.control.state.dispatchContext = {
    ...fake.control.state.dispatchContext, status: 'ACTIVE', archived: true,
  }
  await assert.rejects(
    tool(fake.tools, 'session_stop').execute(
      { taskId: 't_1', sessionId: 's_worker' }, exec()),
    error => error.code === 'E_TASK_ARCHIVED')
  assert.equal(fake.cancelled.length, 0)
})

test('session_stop validates its arguments before calling Control', async () => {
  const fake = await configured()
  for (const args of [{}, { taskId: 't_1' }, { sessionId: 's_worker' }]) {
    await assert.rejects(
      tool(fake.tools, 'session_stop').execute(args, exec()),
      error => error.code === 'E_BAD_ARGS')
  }
  assert.equal(fake.control.requests.length, 0)
})

test('tools refuse to run without an actor session', async () => {
  const fake = await configured()
  await assert.rejects(
    tool(fake.tools, 'session_overview').execute({}, exec('')),
    error => error.code === 'E_NO_SESSION')
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec('')),
    error => error.code === 'E_NO_SESSION')
  await assert.rejects(
    tool(fake.tools, 'session_stop').execute(
      { taskId: 't_1', sessionId: 's_worker' }, exec('')),
    error => error.code === 'E_NO_SESSION')
  assert.equal(fake.control.requests.length, 0)
})

test('tools refuse a non-loopback Control URL', async () => {
  const fake = await configured()
  process.env.MOSS_WEB_CONTROL_URL = 'http://10.0.0.5:1'
  await assert.rejects(
    tool(fake.tools, 'session_overview').execute({}, exec()),
    error => error.code === 'E_CONFIG')
})

test('session_continue registers main dispatch provenance and cancels on failure', async () => {
  const fake = await configured()
  const calls = []
  fake.services.set('mossMainDispatch', {
    register(entry) {
      calls.push(['register', entry])
      return true
    },
    cancel(sessionId, requestId) {
      calls.push(['cancel', sessionId, requestId])
      return true
    },
  })
  const prompt = fake.services.get('sessionController').prompt
  fake.services.get('sessionController').prompt = async (request, signal) => {
    calls.push(['prompt', request.requestId])
    return prompt(request, signal)
  }

  await tool(fake.tools, 'session_continue').execute(ARGS, exec())
  assert.deepEqual(calls.map(call => call[0]), ['register', 'prompt'])
  const entry = calls[0][1]
  assert.equal(entry.sessionId, 's_worker')
  assert.equal(entry.requestId, fake.prompted[0].request.requestId)
  assert.equal(entry.assignmentId, 'asg_test_1')
  assert.match(entry.messageId, /^msg_/)
  assert.equal(entry.mainSessionId, 's_main')
  assert.equal(entry.tool, 'session_continue')
  assert.equal(entry.taskId, 't_1')
  assert.equal(entry.taskTitle, '竞品分析')
  assert.equal(entry.label, '定价收集')
  assert.equal(entry.reason, ARGS.reason)
  assert.equal(entry.basis, 'STRONG')

  const failing = await configured()
  const cancels = []
  failing.services.set('mossMainDispatch', {
    register() {
      return true
    },
    cancel(sessionId, requestId) {
      cancels.push({ sessionId, requestId })
      return true
    },
  })
  failing.promptError.value = new Error('prompt failed')
  await assert.rejects(
    tool(failing.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_MESSAGE_FAILED')
  assert.equal(cancels.length, 1)
  assert.equal(cancels[0].sessionId, 's_worker')
  assert.equal(cancels[0].requestId, failing.prompted[0].request.requestId)
  assert.ok(failing.control.requests.some(entry =>
    entry.path === '/moss/web/assignments/asg_test_1/delivery'
    && entry.body?.action === 'failed'
    && entry.body?.failureCode === 'delivery-failed'))
  assert.ok(failing.control.requests.some(entry =>
    entry.path === '/moss/web/assignments/asg_test_1/cancel'
    && entry.body?.reason === 'delivery-failed'))

  const missing = await configured()
  await tool(missing.tools, 'session_continue').execute(ARGS, exec())
  assert.equal(missing.prompted.length, 1)
  assert.ok(missing.logs.some(([level, message]) =>
    level === 'warn' && message.includes('mossMainDispatch missing')))
})


function capturesSubagents(fake, rows) {
  fake.subagentCalls = []
  fake.services.set('subagents', {
    async listDescendants(sessionId, signal) {
      fake.subagentCalls.push({ sessionId, signal })
      if (rows instanceof Error) throw rows
      return rows
    },
  })
}

test('session_detail merges read-only subagents and tolerates catalog failures', async () => {
  const fake = await configured()
  capturesSubagents(fake, [
    {
      kind: 'child', id: 'c_1', name: 'reader', label: '读资料', parentId: 's_worker',
      depth: 1, activity: 'running', hasChildren: true, path: 'a/b',
    },
    { kind: 'diagnostic', id: 'd_1', parentId: 's_worker', depth: 2, reason: 'missing' },
  ])
  const result = await tool(fake.tools, 'session_detail').execute(
    { sessionId: 's_worker' }, exec())
  assert.equal(result.state, 'DORMANT')
  assert.equal(result.latestResult, null)
  assert.deepEqual(result.subagents, [{
    id: 'c_1', name: 'reader', label: '读资料', parentId: 's_worker',
    depth: 1, activity: 'running', hasChildren: true, control: 'READ_ONLY', path: 'a/b',
  }])
  assert.deepEqual(result.subagentsWarnings, [{
    id: 'd_1', reason: 'missing', parentId: 's_worker', depth: 2,
  }])
  assert.equal(fake.subagentCalls.length, 1)
  assert.equal(fake.subagentCalls[0].sessionId, 's_worker')
  const request = fake.control.requests[0]
  assert.equal(request.path,
    '/moss/web/session/s_worker/detail?actorSessionId=s_main')

  const failing = await configured()
  capturesSubagents(failing, new Error('catalog offline'))
  const degraded = await tool(failing.tools, 'session_detail').execute(
    { sessionId: 's_worker' }, exec())
  assert.deepEqual(degraded.subagents, [])
  assert.equal(degraded.subagentsUnavailable, true)
  assert.ok(failing.logs.some(([level]) => level === 'warn'))
})

test('session_overview passes state and taskId filters', async () => {
  const fake = await configured()
  await tool(fake.tools, 'session_overview').execute(
    { state: 'NEEDS', taskId: 't_1' }, exec())
  const url = new URL(fake.control.requests[0].path, 'http://127.0.0.1')
  assert.equal(url.searchParams.get('state'), 'NEEDS')
  assert.equal(url.searchParams.get('taskId'), 't_1')
  await assert.rejects(
    tool(fake.tools, 'session_overview').execute({ state: 'BROKEN' }, exec()),
    error => error.code === 'E_BAD_ARGS')
})

test('session_continue accepts DORMANT and maps missing history to unresumable', async () => {
  const dormant = await configured()
  dormant.control.state.dispatchContext = {
    ...dormant.control.state.dispatchContext, status: 'DORMANT', resumable: true, dormant: true,
  }
  const result = await tool(dormant.tools, 'session_continue').execute(ARGS, exec())
  assert.equal(result.target.sessionId, 's_worker')
  assert.equal(dormant.prompted.length, 1)

  const missing = await configured()
  missing.promptError.value = Object.assign(new Error('session not found'), {
    code: 'session/not-found',
  })
  await assert.rejects(
    tool(missing.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_SESSION_ENDED')
  const unresumable = missing.control.requests.find(request =>
    request.method === 'POST' && request.path.endsWith('/unresumable'))
  assert.ok(unresumable)
  assert.deepEqual(unresumable.body, {
    actorSessionId: 's_main', taskId: 't_1', reason: 'history-unavailable',
  })
})

test('session_continue does not mark a prompt-admission disposal race unresumable', async () => {
  const fake = await configured()
  fake.promptError.value = Object.assign(
    new Error('session "s_worker" was disposed during prompt admission'),
    { code: 'session/not-found' })
  await assert.rejects(
    tool(fake.tools, 'session_continue').execute(ARGS, exec()),
    error => error.code === 'E_MESSAGE_FAILED')
  assert.equal(fake.control.requests.some(request =>
    request.method === 'POST' && request.path.endsWith('/unresumable')), false)
})

test('session_stop clearQueue removes queued and steering items before cancelling', async () => {
  const fake = await configured()
  const calls = []
  fake.controller.stateValue = {
    sessionId: 's_worker',
    active: true,
    running: true,
    queue: [
      { id: 'q1', placement: 'queued', rpcId: 'r1' },
      { id: 'q2', placement: 'steering' },
      { id: 'q3', placement: 'context' },
    ],
  }
  const cancel = fake.controller.cancel
  fake.controller.cancel = async request => {
    calls.push(['cancel'])
    return cancel(request)
  }
  fake.controller.updateQueue = async request => {
    calls.push(['remove', request.itemId])
    return { accepted: true }
  }
  const cancels = []
  fake.services.set('mossMainDispatch', {
    register() { return true },
    cancel(sessionId, requestId) { cancels.push({ sessionId, requestId }); return true },
  })
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker', clearQueue: true }, exec())
  assert.deepEqual(result, { stopped: true, clearedQueue: 2 })
  assert.deepEqual(calls, [['remove', 'q1'], ['remove', 'q2'], ['cancel']])
  assert.deepEqual(cancels, [{ sessionId: 's_worker', requestId: 'r1' }])
  const stopRequest = fake.control.requests.find(request =>
    request.method === 'POST' && request.path.endsWith('/stop'))
  assert.deepEqual(stopRequest.body, {
    actorSessionId: 's_main', taskId: 't_1', stopped: true,
    clearQueue: true, clearedQueue: 2, clearedRequestIds: ['r1'],
  })
})

test('session_stop clearQueue on an idle live session clears the queue without claiming a stop', async () => {
  const fake = await configured()
  fake.controller.stateValue = {
    sessionId: 's_worker', active: true, running: false,
    queue: [{ id: 'q1', placement: 'queued', rpcId: 'r1' }],
  }
  const removed = []
  fake.controller.updateQueue = async request => {
    removed.push(request.itemId)
    return { accepted: true }
  }
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker', clearQueue: true }, exec())
  assert.deepEqual(result, { stopped: false, clearedQueue: 1 })
  assert.deepEqual(removed, ['q1'])
  assert.equal(fake.cancelled.length, 0)
})

test('session_stop clearQueue falls back to inbox for dormant sessions', async () => {
  const fake = await configured()
  fake.controller.stateValue = { sessionId: 's_worker', active: false, queue: null }
  fake.controller.cancel = async () => {
    throw Object.assign(new Error('session not attached'), { code: 'session/not-found' })
  }
  let disposed = 0
  let observeOptions
  fake.services.set('sessionQuery', {
    async observeSession(sessionId, options) {
      observeOptions = { sessionId, options }
      return {
        projections: {
          values: {
            inbox: {
              'next-turn': [
                { id: 'userA', source: { kind: 'user' } },
                { id: 'contextB', source: { kind: 'context' } },
              ],
              'next-step': [
                { id: 'userC', source: { kind: 'user', rpcId: 'rC' } },
              ],
            },
          },
        },
        dispose() { disposed += 1 },
      }
    },
  })
  const removed = []
  fake.controller.updateQueue = async request => {
    removed.push(request.itemId)
    return { accepted: true }
  }
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker', clearQueue: true }, exec())
  assert.deepEqual(result, { stopped: false, clearedQueue: 2 })
  assert.deepEqual(removed, ['userA', 'userC'])
  assert.equal(disposed, 1)
  assert.equal(observeOptions.options.projectionMode, 'all')
})


test('session_stop rejects clearing when the queue cannot be read', async () => {
  const fake = await configured()
  fake.controller.stateValue = { sessionId: 's_worker', active: false, queue: null }
  await assert.rejects(
    tool(fake.tools, 'session_stop').execute(
      { taskId: 't_1', sessionId: 's_worker', clearQueue: true }, exec()),
    error => error.code === 'E_QUEUE_UNAVAILABLE')
  assert.equal(fake.control.requests.some(request =>
    request.method === 'POST' && request.path.endsWith('/stop')), false)
  assert.equal(fake.cancelled.length, 0)
})

test('session_stop ignores missing queue items and continues past remove failures', async () => {
  const fake = await configured()
  fake.controller.stateValue = {
    sessionId: 's_worker', active: true, running: true,
    queue: [
      { id: 'q_gone', placement: 'queued' },
      { id: 'q_fail', placement: 'queued' },
    ],
  }
  fake.controller.updateQueue = async request => {
    if (request.itemId === 'q_gone') {
      throw Object.assign(new Error('queue item no longer pending'),
        { code: 'session/queue-item-not-found' })
    }
    throw new Error('update failed')
  }
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker', clearQueue: true }, exec())
  assert.deepEqual(result, { stopped: true, clearedQueue: 0 })
  assert.equal(fake.cancelled.length, 1)
  assert.ok(fake.logs.some(([level, message]) =>
    level === 'warn' && message.includes('q_fail')))
})

test('session_stop without clearQueue does not touch queue state', async () => {
  const fake = await configured()
  let stateCalls = 0
  let observeCalls = 0
  fake.controller.state = async () => { stateCalls += 1; return fake.controller.stateValue }
  fake.services.set('sessionQuery', {
    async observeSession() { observeCalls += 1; return {} },
  })
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker' }, exec())
  assert.deepEqual(result, { stopped: true })
  assert.equal(stateCalls, 0)
  assert.equal(observeCalls, 0)
  const stop = fake.control.requests.find(request => request.path.endsWith('/stop'))
  assert.deepEqual(stop.body, { actorSessionId: 's_main', taskId: 't_1', stopped: true })
})

test('session_stop on an ended session never reads or clears the queue', async () => {
  const fake = await configured()
  fake.control.state.dispatchContext = {
    ...fake.control.state.dispatchContext, status: 'ENDED', resumable: false,
  }
  let touched = 0
  fake.controller.state = async () => { touched += 1; return { queue: [] } }
  fake.controller.updateQueue = async () => { touched += 1; return {} }
  const result = await tool(fake.tools, 'session_stop').execute(
    { taskId: 't_1', sessionId: 's_worker', clearQueue: true }, exec())
  assert.deepEqual(result, { stopped: false, clearedQueue: 0 })
  assert.equal(touched, 0)
  assert.equal(fake.cancelled.length, 0)
})
