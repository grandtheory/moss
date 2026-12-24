import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, inject, name } from '../src/moss-tool-guard.mjs'

const servers = []
const originalHome = process.env.HOME

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_WEB_TOOL_GUARD
  delete process.env.MOSS_WORKSPACE_PATH
  delete process.env.MOSS_TOOL_GUARD_TIMEOUT_MS
  if (originalHome === undefined) delete process.env.HOME
  else process.env.HOME = originalHome
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl() {
  const requests = []
  const state = { allow: true }
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      requests.push({
        path: request.url,
        authorization: request.headers.authorization,
        body: body === '' ? undefined : JSON.parse(body),
      })
      response.writeHead(200, { 'Content-Type': 'application/json' })
      if (request.url === '/moss/web/tool/authorize') {
        response.end(JSON.stringify(state.allow
          ? { decision: 'allow', authorizationId: 'auth-1' }
          : { decision: 'deny', reason: 'E_TOOL_NOT_GRANTED' }))
      } else {
        response.end('{"dispatched":true}')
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
  const sessions = new Map()
  const ctx = {
    sessions: { get: id => sessions.get(id) },
    on(event, handler) {
      handlers.set(event, handler)
      return () => handlers.delete(event)
    },
  }
  return { ctx, handlers, sessions }
}

async function configured() {
  const control = await fakeControl()
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  process.env.MOSS_WEB_TOOL_GUARD = 'on'
  process.env.HOME = '/tmp/moss-workspace'
  process.env.MOSS_WORKSPACE_PATH = '/tmp/moss-workspace'
  const fake = fakeContext()
  apply(fake.ctx)
  return { control, ...fake }
}

test('authorizes the root session and marks dispatch', async () => {
  const { control, handlers, sessions } = await configured()
  const root = { id: 'session-root', header: {} }
  const child = { id: 'session-child', header: { parentSession: 'session-root', origin: 'subagent' } }
  sessions.set('session-root', root)
  let nextCalled = false

  const result = await handlers.get('tools/execute')({
    name: 'read',
    arguments: { file_path: '/tmp/workspace/README.md' },
    callId: 'call-1',
    agent: { session: child },
    signal: new AbortController().signal,
  }, async () => {
    nextCalled = true
    return 'ok'
  })

  assert.equal(name, 'moss-tool-guard')
  assert.deepEqual(inject, ['tools', 'sessions'])
  assert.equal(result, 'ok')
  assert.equal(nextCalled, true)
  assert.equal(control.requests.length, 2)
  assert.equal(control.requests[0].path, '/moss/web/tool/authorize')
  assert.equal(control.requests[0].authorization, 'Bearer service-token')
  assert.deepEqual(control.requests[0].body, {
    sessionId: 'session-root',
    toolCallId: 'session-child:call-1',
    tool: 'read',
    path: '/tmp/workspace/README.md',
    argsDigest: control.requests[0].body.argsDigest,
  })
  assert.match(control.requests[0].body.argsDigest, /^sha256:[0-9a-f]{64}$/)
  assert.equal(control.requests[1].path, '/moss/web/tool/dispatched')
  assert.deepEqual(control.requests[1].body, {
    sessionId: 'session-root',
    authorizationId: 'auth-1',
    toolCallId: 'session-child:call-1',
  })
})

test('normalizes ~/ paths to workspace-relative before authorization', async () => {
  const { control, handlers } = await configured()
  const session = { id: 'session-root', header: {} }
  const execute = (tool, args) => handlers.get('tools/execute')({
    name: tool,
    arguments: args,
    callId: 'call-tilde',
    agent: { session },
    signal: new AbortController().signal,
  }, async () => 'ok')

  await execute('read', { file_path: '~/notes/today.md' })
  await execute('write', { file_path: '~' })
  await execute('write', { file_path: '~/' })
  await execute('write', { file_path: '~/../escape.txt' })
  await execute('custom', { path: '~/a.txt' })
  await execute('office_convert', { input: '~/doc.docx' })
  await execute('document_render', { input: '~/report.docx' })
  await execute('visualize', {
    action: 'update',
    path: '/Users/moss/.config/moss/dsh-uat/visualize/sessions/s/card.html',
    title: '流程图',
    old_str: 'a',
    new_str: 'b',
  })

  assert.deepEqual(
    control.requests.filter(request => request.path === '/moss/web/tool/authorize')
      .map(request => request.body.path),
    ['notes/today.md', null, null, '../escape.txt', 'a.txt', 'doc.docx', 'report.docx', null])
})

test('reports no path for ~ when HOME is not the workspace', async () => {
  const { control, handlers } = await configured()
  process.env.HOME = '/home/moss'
  const session = { id: 'session-root', header: {} }

  await handlers.get('tools/execute')({
    name: 'read',
    arguments: { file_path: '~/notes/today.md' },
    callId: 'call-tilde-off',
    agent: { session },
    signal: new AbortController().signal,
  }, async () => 'ok')

  assert.equal(control.requests[0].body.path, null)
})

test('does not call the tool when Control denies', async () => {
  const { control, handlers } = await configured()
  control.state.allow = false
  let nextCalled = false

  await assert.rejects(handlers.get('tools/execute')({
    name: 'bash',
    arguments: { command: 'ls' },
    callId: 'call-2',
    agent: { session: { id: 'session-root', header: {} } },
    signal: new AbortController().signal,
  }, async () => {
    nextCalled = true
    return 'ok'
  }), /E_TOOL_NOT_GRANTED/)

  assert.equal(nextCalled, false)
  assert.equal(control.requests.length, 1)
})

test('only blocks raw delegation when the guard is off', async () => {
  delete process.env.MOSS_WEB_TOOL_GUARD
  const { ctx, handlers } = fakeContext()

  apply(ctx)

  assert.equal(handlers.size, 1)
  let nextCalled = false
  await handlers.get('tools/execute')({
    name: 'read',
    arguments: {},
    agent: { session: { id: 'session-root', header: {} } },
    signal: new AbortController().signal,
  }, async () => {
    nextCalled = true
    return 'ok'
  })
  assert.equal(nextCalled, true)

  for (const tool of ['subagent', 'subagent_fork']) {
    await assert.rejects(handlers.get('tools/execute')({
      name: tool,
      arguments: {},
      agent: { session: { id: 'session-root', header: {} } },
      signal: new AbortController().signal,
    }, async () => 'ok'), error => error.code === 'E_USE_AGENT_SPAWN'
      && error.message.includes('subagent_spawn'))
  }
})
