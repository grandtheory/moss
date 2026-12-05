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
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl() {
  const requests = []
  const state = { fail: false, allow: true }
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
      if (state.fail) {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end('{"error":"E_INTERNAL"}')
        return
      }
      response.writeHead(200, { 'Content-Type': 'application/json' })
      if (request.url === '/moss/web/turn/authorize') {
        response.end(JSON.stringify(state.allow
          ? { allow: true, turnId: 't_1' }
          : { allow: false, reason: 'E_SESSION_ENDED' }))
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
  const ctx = {
    logger: {
      info: message => logs.push(['info', message]),
      warn: message => logs.push(['warn', message]),
      debug: message => logs.push(['debug', message]),
      error: message => logs.push(['error', message]),
    },
    sessions: { get: id => sessions.get(id) },
    on(event, handler) {
      handlers.set(event, handler)
      return () => handlers.delete(event)
    },
    effect(factory) {
      effects.push(factory)
      return () => {}
    },
  }
  return { ctx, handlers, effects, logs, sessions }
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
  assert.deepEqual(control.requests[1].body, { sessionId: 'session-1' })
  assert.equal(control.requests[1].path, '/moss/web/session/created')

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

test('reports turn end for the root session only', async () => {
  const { control, handlers } = await configured()
  const root = { id: 'session-root', header: {} }

  handlers.get('session/event')({ id: 'session-child', header: { parentSession: 'session-root', origin: 'subagent' } }, {
    type: 'turn/end',
    data: { turn: 1, reason: { kind: 'completed' } },
  })
  handlers.get('session/event')(root, {
    type: 'turn/end',
    data: { turn: 3, reason: { kind: 'completed' } },
  })
  await waitFor(() => control.requests.some(request => request.path === '/moss/web/turn/ended'))
  const ended = control.requests.filter(request => request.path === '/moss/web/turn/ended')
  assert.equal(ended.length, 1)
  assert.deepEqual(ended[0].body, {
    sessionId: 'session-root', turn: 3, status: 'completed',
  })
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
