import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, name } from '../src/moss-runtime-plugin.mjs'

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_RUNTIME_ID
  delete process.env.MOSS_WEB_PROFILE
  delete process.env.MOSS_WORKSPACE_PATH
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => {
    server.closeAllConnections?.()
    server.close(resolve)
  })))
})

function fakeControl() {
  const requests = []
  const state = {
    fail: false, allow: true, adoptStatus: 200, tasks: [], failPaths: new Set(),
  }
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      requests.push({
        path: request.url,
        method: request.method,
        authorization: request.headers.authorization,
        body: body === '' ? undefined : JSON.parse(body),
      })
      if (state.fail || state.failPaths.has(request.url)) {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end('{"error":"E_INTERNAL"}')
        return
      }
      if (request.url === '/moss/web/session/adopted') {
        const status = state.adoptStatus
        response.writeHead(status, { 'Content-Type': 'application/json' })
        response.end(status === 200
          ? '{"accepted":true}' : '{"error":"E_SESSION_UNASSIGNED"}')
        return
      }
      response.writeHead(200, { 'Content-Type': 'application/json' })
      if (request.url === '/moss/web/turn/authorize') {
        response.end(JSON.stringify(state.allow
          ? { allow: true, turnId: 't_1' }
          : { allow: false, reason: 'E_SESSION_ENDED' }))
      } else if (request.method === 'GET' && request.url === '/moss/web/tasks') {
        response.end(JSON.stringify({ tasks: state.tasks }))
      } else if (request.url === '/moss/web/tasks/t_1') {
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', relativePath: 'tasks/t_1',
          instructions: '先列来源',
        }))
      } else if (request.url === '/moss/web/preferences') {
        response.end(JSON.stringify({
          responseStyle: 'STANDARD', language: 'ZH', formatting: 'MINIMAL',
          instructions: null, commonPrompt: null, mainPrompt: null,
          workerPrompt: null, subagentPrompt: null, updatedAt: null,
        }))
      } else {
        response.end('{"accepted":true}')
      }
    })
  })
  servers.push(server)
  return new Promise(resolve => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ server, requests, state, url: `http://127.0.0.1:${server.address().port}` })
    })
  })
}

function fakeContext() {
  const handlers = new Map()
  const effects = []
  const logs = []
  const sessions = new Map()
  const agents = new Map()
  const contributions = []
  const services = {}
  const ctx = {
    typert: {
      register(contribution) {
        contributions.push(contribution)
        return () => {}
      },
    },
    provide(serviceName, value) {
      services[serviceName] = value
      return () => {}
    },
    get(serviceName) {
      return services[serviceName]
    },
    logger: {
      info: message => logs.push(['info', message]),
      warn: message => logs.push(['warn', message]),
      debug: message => logs.push(['debug', message]),
      error: message => logs.push(['error', message]),
    },
    sessions: { get: id => sessions.get(id) },
    agents: { get: id => agents.get(id) },
    workspaceRegistry: {
      async create(path) {
        return { id: `w_${path}` }
      },
    },
    on(event, handler) {
      handlers.set(event, handler)
      return () => handlers.delete(event)
    },
    effect(factory) {
      effects.push(factory)
      return () => {}
    },
  }
  return { ctx, handlers, effects, logs, sessions, agents, contributions, services }
}

async function waitFor(predicate, timeout = 2000) {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    if (predicate()) return
    await new Promise(resolve => setTimeout(resolve, 10))
  }
  throw new Error('condition not reached')
}

async function configured(fakeControlOptions) {
  const control = await fakeControl(fakeControlOptions)
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  process.env.MOSS_RUNTIME_ID = 'runtime-test'
  process.env.MOSS_WEB_PROFILE = 'moss-web'
  const fake = fakeContext()
  apply(fake.ctx)
  await waitFor(() => control.requests.length === 1)
  return { control, ...fake }
}

test('reports the Host ready and stopped to the fixed Control', async () => {
  const { control, handlers, effects } = await configured()

  assert.deepEqual(control.requests[0], {
    path: '/moss/web/runtime/ready',
    method: 'POST',
    authorization: 'Bearer service-token',
    body: { runtimeId: 'runtime-test', pid: process.pid, profile: 'moss-web' },
  })
  assert.equal(name, 'moss-runtime-plugin')
  assert.deepEqual([...handlers.keys()].sort(), [
    'agent/pre-step', 'agent/status', 'session/created', 'session/disposed', 'session/event',
  ])

  assert.equal(effects.length, 1)
  const cleanup = effects[0]()
  cleanup()
  await waitFor(() => control.requests.length === 2)

  assert.equal(control.requests[1].path, '/moss/web/runtime/stopped')
  assert.deepEqual(control.requests[1].body, {
    runtimeId: 'runtime-test', pid: process.pid, profile: 'moss-web',
  })
})

test('adopts and disposes root DSH sessions only', async () => {
  const { control, handlers } = await configured()

  handlers.get('session/created')({ id: 'session-1', header: {} })
  await waitFor(() => control.requests.length === 2)
  assert.deepEqual(control.requests[1].body, {
    sessionId: 'session-1', parentSessionId: null, origin: null,
  })
  assert.equal(control.requests[1].path, '/moss/web/session/adopted')

  handlers.get('session/created')({ id: 'session-child', header: { parentSession: 'session-1', origin: 'subagent' } })
  handlers.get('session/disposed')({ id: 'session-child', header: { parentSession: 'session-1', origin: 'subagent' } })
  await new Promise(resolve => setTimeout(resolve, 50))
  assert.equal(control.requests.length, 2)

  handlers.get('session/disposed')({ id: 'session-1', header: {} })
  await waitFor(() => control.requests.length === 3)
  assert.deepEqual(control.requests[2].body, { sessionId: 'session-1' })
  assert.equal(control.requests[2].path, '/moss/web/session/disposed')
})

test('authorizes the root session before entering a step', async () => {
  const { control, handlers } = await configured()
  const root = { id: 'session-root', header: {} }
  const decision = { kind: 'enter', messages: [] }

  const result = await handlers.get('agent/pre-step')(
    { agent: { session: root }, turn: 2 }, async () => decision)

  assert.equal(result, decision)
  const authorize = control.requests.find(request => request.path === '/moss/web/turn/authorize')
  assert.deepEqual(authorize.body, { sessionId: 'session-root', turn: 2 })
})

test('authorizes side conversations and ordinary forks as roots', async () => {
  const { control, handlers } = await configured()
  const side = { id: 'session-side', header: { parentSession: 'session-source', origin: 'side' } }
  const fork = { id: 'session-fork', header: { parentSession: 'session-source' } }
  const decision = { kind: 'enter', messages: [] }

  await handlers.get('agent/pre-step')({ agent: { session: side }, turn: 4 }, async () => decision)
  await handlers.get('agent/pre-step')({ agent: { session: fork }, turn: 5 }, async () => decision)

  const authorized = control.requests
    .filter(request => request.path === '/moss/web/turn/authorize')
    .map(request => request.body)
  assert.deepEqual(authorized, [
    { sessionId: 'session-side', turn: 4 },
    { sessionId: 'session-fork', turn: 5 },
  ])
})

test('does not report subagent sessions to Control', async () => {
  const { control, handlers } = await configured()
  handlers.get('session/created')({
    id: 'session-sub', header: { parentSession: 'session-root', origin: 'subagent' },
  })
  await new Promise(resolve => setTimeout(resolve, 80))
  assert.equal(control.requests.some(request =>
    request.path === '/moss/web/session/adopted'
    && request.body?.sessionId === 'session-sub'), false)
})

test('rejects a step when Control leaves the root unassigned', async () => {
  const { control, handlers } = await configured()
  control.state.adoptStatus = 409
  const session = {
    id: 'session-pending',
    header: { parentSession: 'session-root', origin: 'side' },
  }

  const result = await handlers.get('agent/pre-step')(
    { agent: { session }, turn: 1 }, async () => ({ kind: 'enter', messages: [] }))

  assert.deepEqual(result, { kind: 'reject' })
  const adopted = control.requests.filter(request =>
    request.path === '/moss/web/session/adopted'
    && request.body?.sessionId === 'session-pending')
  assert.equal(adopted.length, 1)
  assert.deepEqual(adopted[0].body, {
    sessionId: 'session-pending',
    parentSessionId: 'session-root',
    origin: 'side',
  })
})

test('lets child sessions inherit the root authorization', async () => {
  const { control, handlers } = await configured()
  const child = { id: 'session-child', header: { parentSession: 'session-root', origin: 'subagent' } }
  const decision = { kind: 'enter', messages: [] }

  const result = await handlers.get('agent/pre-step')(
    { agent: { session: child }, turn: 1 }, async () => decision)

  assert.equal(result, decision)
  assert.equal(control.requests.some(request => request.path === '/moss/web/turn/authorize'), false)
})

test('rejects the step when the Control denies or is unreachable', async () => {
  const { control, handlers } = await configured()

  control.state.allow = false
  const denied = await handlers.get('agent/pre-step')(
    { agent: { session: { id: 'session-1', header: {} } }, turn: 1 },
    async () => ({ kind: 'enter', messages: [] }))
  assert.deepEqual(denied, { kind: 'reject' })

  control.state.fail = true
  const unreachable = await handlers.get('agent/pre-step')(
    { agent: { session: { id: 'session-1', header: {} } }, turn: 2 },
    async () => ({ kind: 'enter', messages: [] }))
  assert.deepEqual(unreachable, { kind: 'reject' })
})

test('reports turn events for root and worker, but only audits the root turn', async () => {
  const { control, handlers } = await configured()
  const root = { id: 'session-root', header: {} }
  const child = {
    id: 'session-child',
    header: { parentSession: 'session-root', origin: 'subagent' },
  }
  const occurred = Date.parse('2026-12-07T00:00:00Z')

  handlers.get('session/event')(child, {
    type: 'turn/start', seq: 1, time: occurred, data: { turn: 1 },
  })
  handlers.get('session/event')(child, {
    type: 'assistant/message',
    seq: 2,
    data: { message: { content: [{ type: 'text', text: '定价结果：三家' }] } },
  })
  handlers.get('session/event')(child, {
    type: 'turn/end', seq: 3, time: occurred,
    data: { turn: 1, reason: { kind: 'completed' } },
  })
  handlers.get('session/event')(root, {
    type: 'turn/end', seq: 4, data: { turn: 3, reason: { kind: 'completed' } },
  })
  await waitFor(() => {
    const events = control.requests.filter(request => request.path === '/moss/web/events')
    return events.length === 3
      && control.requests.some(request => request.path === '/moss/web/turn/ended')
  })

  const events = control.requests.filter(request => request.path === '/moss/web/events')
  assert.deepEqual(events.map(request => [request.body.sessionId, request.body.type]).sort(), [
    ['session-child', 'TURN_ENDED'],
    ['session-child', 'TURN_STARTED'],
    ['session-root', 'TURN_ENDED'],
  ])
  const workerEnd = events.find(request =>
    request.body.sessionId === 'session-child' && request.body.type === 'TURN_ENDED')
  assert.deepEqual(workerEnd.body, {
    sessionId: 'session-child',
    type: 'TURN_ENDED',
    eventId: 'session-child_3',
    occurredAt: '2026-12-07T00:00:00.000Z',
    payload: {
      turn: 1,
      reason: { kind: 'completed' },
      lastAssistantMessage: '定价结果：三家',
    },
  })

  const ended = control.requests.filter(request => request.path === '/moss/web/turn/ended')
  assert.equal(ended.length, 1)
  assert.deepEqual(ended[0].body, {
    sessionId: 'session-root', turn: 3, status: 'completed',
  })
})

test('registers the mossWorkbench Remote namespace', async () => {
  const { control, contributions, services } = await configured()

  assert.equal(contributions.length, 1)
  assert.equal(contributions[0].package, '@moss/workbench-client')
  assert.equal(contributions[0].face, 'host')
  assert.deepEqual(contributions[0].model,
    { services: [], events: [], objects: [] })
  assert.deepEqual(
    contributions[0].invocations.map(invocation => invocation.method).sort(),
    ['createTask', 'discardTaskSession', 'getPreferences', 'getPromptDefaults',
      'getResultPack', 'getSessionProject', 'getTask', 'getWorkbench', 'linkSessionBranch',
      'linkTaskSession', 'resolveAttention', 'savePreferences', 'updateTask'])
  assert.ok(contributions[0].invocations.every(invocation =>
    invocation.service === 'mossWorkbench'
    && invocation.namespace === 'mossWorkbench'
    && invocation.result.mode === 'strict'))

  const service = services.mossWorkbench
  assert.equal(service.typertRemote.service, service)
  assert.equal(service.typertRemote.serviceKey, 'mossWorkbench')
  assert.equal(service.typertRemote.namespace, 'mossWorkbench')

  const workbench = await service.getWorkbench()
  assert.deepEqual(workbench,
    { mainSessionId: null, tasks: [], attention: [], errors: {} })
  assert.deepEqual(
    control.requests.slice(-3).map(request => request.path).sort(),
    ['/moss/web/attention', '/moss/web/session/main', '/moss/web/tasks'])
})

test('reports per-section errors and marks detail failures', async () => {
  const { control, services } = await configured()
  control.state.tasks = [{ taskId: 't_1', title: '竞品分析' }]
  control.state.failPaths = new Set([
    '/moss/web/attention', '/moss/web/tasks/t_1',
  ])

  const workbench = await services.mossWorkbench.getWorkbench()
  assert.equal(workbench.errors.attention, true)
  assert.equal(workbench.tasks.length, 1)
  assert.equal(workbench.tasks[0].detailError, true)
  assert.deepEqual(workbench.tasks[0].sessions, [])
  assert.equal('instructions' in workbench.tasks[0], false)
})

test('project detail fills fields omitted from the task list', async () => {
  const { control, services } = await configured()
  control.state.tasks = [{ taskId: 't_1', title: '竞品分析' }]

  const workbench = await services.mossWorkbench.getWorkbench()
  assert.equal(workbench.tasks[0].instructions, '先列来源')
})

test('resolves a task cwd', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/workspace'
  const { services } = await configured()

  const task = await services.mossWorkbench.getTask({ taskId: 't_1' })
  assert.equal(task.cwd, '/workspace/tasks/t_1')
  assert.equal(task.workspaceId, 'w_/workspace/tasks/t_1')
})

test('links and discards project sessions through Control', async () => {
  const { control, services } = await configured()

  await services.mossWorkbench.linkTaskSession({
    taskId: 't_1', sessionId: 's_1', cwd: '/workspace/tasks/t_1',
  })
  await services.mossWorkbench.discardTaskSession({ sessionId: 's_1' })

  const [link, discard] = control.requests.slice(-2)
  assert.deepEqual(link, {
    path: '/moss/web/task/session',
    method: 'POST',
    authorization: 'Bearer service-token',
    body: { taskId: 't_1', sessionId: 's_1', cwd: '/workspace/tasks/t_1' },
  })
  assert.deepEqual(discard, {
    path: '/moss/web/task/session/discard',
    method: 'POST',
    authorization: 'Bearer service-token',
    body: { sessionId: 's_1' },
  })
})

test('reads a session project and links a branch through Control', async () => {
  const { control, services } = await configured()

  await services.mossWorkbench.getSessionProject({ sessionId: 's_source' })
  await services.mossWorkbench.linkSessionBranch({
    sourceSessionId: 's_source', childSessionId: 's_child',
  })

  const [project, branch] = control.requests.slice(-2)
  assert.deepEqual(project, {
    path: '/moss/web/session/s_source/project',
    method: 'GET',
    authorization: 'Bearer service-token',
    body: undefined,
  })
  assert.deepEqual(branch, {
    path: '/moss/web/session/branch',
    method: 'POST',
    authorization: 'Bearer service-token',
    body: { sourceSessionId: 's_source', childSessionId: 's_child' },
  })
})

test('reads and saves preferences and writes the Host cache', async () => {
  const { control, services } = await configured()
  const received = []
  services.mossPromptData = {
    setPreferences(value) {
      received.push(value)
    },
    defaults: () => ({ common: '公共默认' }),
  }

  const current = await services.mossWorkbench.getPreferences()
  assert.equal(current.responseStyle, 'STANDARD')
  assert.deepEqual(await services.mossWorkbench.getPromptDefaults(), { common: '公共默认' })

  const saved = await services.mossWorkbench.savePreferences({
    responseStyle: 'DETAILED', language: 'EN',
  })
  assert.equal(saved.responseStyle, 'STANDARD')
  assert.equal(received.length, 1)
  assert.equal(received[0].responseStyle, 'STANDARD')

  const [read, write] = control.requests.slice(-2)
  assert.equal(read.path, '/moss/web/preferences')
  assert.equal(read.method, 'GET')
  assert.deepEqual(write, {
    path: '/moss/web/preferences',
    method: 'PUT',
    authorization: 'Bearer service-token',
    body: { responseStyle: 'DETAILED', language: 'EN' },
  })
})

test('a failed preference save leaves the Host cache untouched', async () => {
  const { control, services } = await configured()
  const received = []
  services.mossPromptData = {
    setPreferences(value) {
      received.push(value)
    },
  }
  control.state.fail = true

  await assert.rejects(services.mossWorkbench.savePreferences({
    responseStyle: 'DETAILED', language: 'EN',
  }))
  assert.equal(received.length, 0)
})

test('fails closed when Control is not configured', async () => {
  const { ctx, handlers, effects } = fakeContext()

  apply(ctx)

  assert.equal(effects.length, 0)
  assert.ok(handlers.has('agent/pre-step'))
  const result = await handlers.get('agent/pre-step')(
    { agent: { session: { id: 'session-1', header: {} } }, turn: 1 },
    async () => ({ kind: 'enter', messages: [] }))
  assert.deepEqual(result, { kind: 'reject' })
})

// ---------------------------------------------------------------------------
// 停止后插话接续
// ---------------------------------------------------------------------------

function userMessage(id, text = id) {
  return { id, content: [{ type: 'text', text }], source: { kind: 'user' } }
}

function contextMessage(id) {
  return { id, content: [{ type: 'text', text: id }], source: { kind: 'runtime-context' } }
}

// DSH 在 Session.append 的发布窗口内同步派发 session/event；窗口内再 append
// 会抛 "session append cannot reenter"。fake inbox 用这个标志复现约束。
const publishing = { value: false }

function assertAppendAllowed() {
  if (publishing.value) {
    throw new Error('session append cannot reenter while another append is being published')
  }
}

function fakeAgent(id, {
  nextStep = [],
  nextTurn = [],
  failFollowup = false,
  failFollowupAfterQueue = false,
  failAppend = false,
  claimOnFollowup = false,
} = {}) {
  const removed = []
  const followed = []
  const claimed = []
  const agent = {
    id,
    inbox: {
      nextStep,
      nextTurn,
      remove(messageId) {
        assertAppendAllowed()
        const index = nextStep.findIndex(message => message.id === messageId)
        if (index < 0) return false
        removed.push(nextStep.splice(index, 1)[0])
        return true
      },
      append(target, message) {
        assertAppendAllowed()
        if (failAppend) throw new Error('append failed')
        if (target === 'next-step') nextStep.push(message)
        else nextTurn.push(message)
      },
    },
    followup(message) {
      assertAppendAllowed()
      // idle 状态下 driver 会同步 claim 全部 next-step；用来锁住多插话的顺序。
      if (claimOnFollowup) claimed.push(...nextStep.splice(0))
      if (failFollowup) throw new Error('followup failed')
      followed.push(message)
      nextTurn.push(message)
      if (failFollowupAfterQueue) throw new Error('followup failed after queue')
    },
  }
  return { agent, nextStep, nextTurn, removed, followed, claimed }
}

/** 模拟 DSH 的发布窗口：handler 同步执行期间禁止 append，随后让 microtask 跑完。 */
async function emit(handlers, session, event) {
  publishing.value = true
  try {
    handlers.get('session/event')(session, event)
  } finally {
    publishing.value = false
  }
  await new Promise(resolve => setTimeout(resolve, 0))
}

function ending(reason) {
  return { type: 'turn/end', data: { turn: 1, reason } }
}

const USER_STOP = { kind: 'aborted', reason: { kind: 'user' } }

test('resumes a pending user steering after a user stop', async () => {
  const { handlers, agents, logs } = await configured()
  const steer = userMessage('steer-1', 'steer text')
  const fake = fakeAgent('s1', { nextStep: [steer] })
  agents.set('s1', fake.agent)

  await emit(handlers, { id: 's1', header: {} }, ending(USER_STOP))

  assert.deepEqual(fake.removed.map(message => message.id), ['steer-1'])
  assert.deepEqual(fake.followed.map(message => message.id), ['steer-1'])
  assert.equal(fake.followed[0], steer)
  assert.deepEqual(fake.followed[0].content, steer.content)
  assert.deepEqual(fake.followed[0].source, steer.source)
  assert.equal(fake.nextStep.length, 0)
  assert.deepEqual(fake.nextTurn.map(message => message.id), ['steer-1'])
  assert.equal(logs.filter(([level]) => level === 'warn').length, 0)
})

test('does not start a turn after a user stop without user steering', async () => {
  const { handlers, agents } = await configured()
  const fake = fakeAgent('s2')
  agents.set('s2', fake.agent)

  await emit(handlers, { id: 's2', header: {} }, ending(USER_STOP))

  assert.equal(fake.removed.length, 0)
  assert.equal(fake.followed.length, 0)
})

test('leaves non-user context pending after a user stop', async () => {
  const { handlers, agents } = await configured()
  const fake = fakeAgent('s3', { nextStep: [contextMessage('ctx-1')] })
  agents.set('s3', fake.agent)

  await emit(handlers, { id: 's3', header: {} }, ending(USER_STOP))

  assert.equal(fake.removed.length, 0)
  assert.equal(fake.followed.length, 0)
  assert.deepEqual(fake.nextStep.map(message => message.id), ['ctx-1'])
})

test('resumes multiple user steerings in order', async () => {
  const { handlers, agents } = await configured()
  const fake = fakeAgent('s4', {
    nextStep: [userMessage('u1'), userMessage('u2')],
  })
  agents.set('s4', fake.agent)

  await emit(handlers, { id: 's4', header: {} }, ending(USER_STOP))

  assert.deepEqual(fake.removed.map(message => message.id), ['u1', 'u2'])
  assert.deepEqual(fake.followed.map(message => message.id), ['u1', 'u2'])
})

test('ignores non-user turn endings', async () => {
  const { handlers, agents } = await configured()
  const reasons = [
    { kind: 'completed' },
    { kind: 'blocked' },
    { kind: 'error', error: { message: 'boom', code: 'UNKNOWN' } },
    { kind: 'max-tokens' },
    { kind: 'interrupted' },
    { kind: 'forked' },
    { kind: 'aborted', reason: { kind: 'parent' } },
    { kind: 'aborted', reason: { kind: 'disposed' } },
    { kind: 'aborted', reason: { kind: 'hook', reason: 'blocked' } },
    { kind: 'aborted', reason: { kind: 'legacy' } },
  ]
  for (const [index, reason] of reasons.entries()) {
    const fake = fakeAgent(`s5-${index}`, { nextStep: [userMessage(`u5-${index}`)] })
    agents.set(`s5-${index}`, fake.agent)
    await emit(handlers, { id: `s5-${index}`, header: {} }, ending(reason))
    assert.equal(fake.followed.length, 0)
    assert.deepEqual(fake.nextStep.map(message => message.id), [`u5-${index}`])
  }
})

test('does not touch steering on unrelated session events', async () => {
  const { handlers, agents } = await configured()
  const fake = fakeAgent('s7', { nextStep: [userMessage('u7')] })
  agents.set('s7', fake.agent)
  const session = { id: 's7', header: {} }

  await emit(handlers, session, { type: 'turn/start', data: { turn: 1 } })
  await emit(handlers, session, {
    type: 'assistant/message',
    data: { message: { content: [{ type: 'text', text: 'working' }] } },
  })
  await emit(handlers, session, ending({ kind: 'completed' }))

  assert.equal(fake.removed.length, 0)
  assert.equal(fake.followed.length, 0)
})

test('appends resumed steering after older queued messages', async () => {
  const { handlers, agents } = await configured()
  const old = userMessage('old')
  const steer = userMessage('steer')
  const fake = fakeAgent('s8', { nextStep: [steer], nextTurn: [old] })
  agents.set('s8', fake.agent)

  await emit(handlers, { id: 's8', header: {} }, ending(USER_STOP))

  assert.deepEqual(fake.nextTurn.map(message => message.id), ['old', 'steer'])
  assert.deepEqual(fake.followed.map(message => message.id), ['steer'])
})

test('restores a steering message when followup fails', async () => {
  const { handlers, agents, logs } = await configured()
  const fake = fakeAgent('s10', {
    nextStep: [userMessage('u10')],
    failFollowup: true,
  })
  agents.set('s10', fake.agent)

  await emit(handlers, { id: 's10', header: {} }, ending(USER_STOP))

  assert.equal(fake.followed.length, 0)
  assert.deepEqual(fake.nextStep.map(message => message.id), ['u10'])
  assert.ok(logs.some(([level, message]) => level === 'warn' && message.includes('resume steering u10')))
})

test('keeps a queued steering when followup fails after queueing', async () => {
  const { handlers, agents, logs } = await configured()
  const fake = fakeAgent('s10b', {
    nextStep: [userMessage('u10b')],
    failFollowupAfterQueue: true,
  })
  agents.set('s10b', fake.agent)

  await emit(handlers, { id: 's10b', header: {} }, ending(USER_STOP))

  assert.deepEqual(fake.nextTurn.map(message => message.id), ['u10b'])
  assert.equal(fake.nextStep.length, 0)
  assert.ok(logs.some(([level, message]) => level === 'warn' && message.includes('steering u10b queued without wake')))
})

test('reports a restore failure when followup and append both fail', async () => {
  const { handlers, agents, logs } = await configured()
  const fake = fakeAgent('s10c', {
    nextStep: [userMessage('u10c')],
    failFollowup: true,
    failAppend: true,
  })
  agents.set('s10c', fake.agent)

  await emit(handlers, { id: 's10c', header: {} }, ending(USER_STOP))

  assert.equal(fake.followed.length, 0)
  assert.ok(logs.some(([level, message]) => level === 'warn' && message.includes('restore steering u10c failed')))
})

test('keeps multiple steerings in order when followup starts a turn synchronously', async () => {
  const { handlers, agents } = await configured()
  const fake = fakeAgent('s13', {
    nextStep: [userMessage('u13a'), userMessage('u13b')],
    claimOnFollowup: true,
  })
  agents.set('s13', fake.agent)

  await emit(handlers, { id: 's13', header: {} }, ending(USER_STOP))

  assert.deepEqual(fake.claimed, [])
  assert.deepEqual(fake.followed.map(message => message.id), ['u13a', 'u13b'])
  assert.deepEqual(fake.nextTurn.map(message => message.id), ['u13a', 'u13b'])
})

test('ignores a stop for an agent that is no longer live', async () => {
  const { handlers } = await configured()

  await emit(handlers, { id: 's11', header: {} }, ending(USER_STOP))
})

test('does not resume steering for a subagent session', async () => {
  const { handlers, agents } = await configured()
  const fake = fakeAgent('s12', { nextStep: [userMessage('u12')] })
  agents.set('s12', fake.agent)

  await emit(handlers, { id: 's12', header: { origin: 'subagent' } }, ending(USER_STOP))

  assert.equal(fake.removed.length, 0)
  assert.equal(fake.followed.length, 0)
})
