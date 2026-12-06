import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { mkdtempSync, readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { fileURLToPath, pathToFileURL } from 'node:url'
import path from 'node:path'

const PLUGIN = path.resolve(
  fileURLToPath(new URL('../../main/resources/dsh/moss-tool-guard.mjs', import.meta.url)),
)
const originalHome = process.env.HOME

async function startServer({ authorize, dispatched }) {
  const state = { lastAuthorize: null, lastDispatched: null }
  const server = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    const body = JSON.parse(Buffer.concat(chunks).toString('utf8'))
    if (request.url === '/moss/tools/authorize') {
      state.lastAuthorize = body
      const result = await authorize(body)
      response.writeHead(result.status ?? 200, { 'Content-Type': 'application/json' })
      response.end(result.raw ?? JSON.stringify(result.body ?? result))
      return
    }
    if (request.url === '/moss/tools/dispatched') {
      state.lastDispatched = body
      const result = await dispatched(body)
      response.writeHead(result.status ?? 200, { 'Content-Type': 'application/json' })
      response.end(result.raw ?? JSON.stringify(result.body ?? result))
      return
    }
    response.writeHead(404)
    response.end()
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const { port } = server.address()
  return {
    base: `http://127.0.0.1:${port}`,
    state,
    close: () => new Promise((resolve) => server.close(resolve)),
  }
}

function execution(overrides = {}) {
  return {
    name: 'read',
    callId: 'call_1',
    agent: { id: 's_a' },
    arguments: { file_path: 'a.txt' },
    signal: new AbortController().signal,
    ...overrides,
  }
}

async function load(base, timeoutMs = 500) {
  process.env.MOSS_TOOL_GUARD_URL = base
  process.env.MOSS_TOOL_GUARD_TOKEN = 'tok_test'
  process.env.MOSS_TOOL_GUARD_SESSION_ID = 's_a'
  process.env.MOSS_TOOL_GUARD_TIMEOUT_MS = String(timeoutMs)
  process.env.HOME = '/tmp/moss-workspace'
  process.env.MOSS_WORKSPACE_PATH = '/tmp/moss-workspace'
  const module = await import(
    pathToFileURL(PLUGIN).href + '?v=' + Date.now() + Math.random()
  )
  const listeners = {}
  module.apply({ on: (event, listener) => { listeners[event] = listener } })
  return listeners['tools/execute']
}

function cleanup() {
  delete process.env.MOSS_TOOL_GUARD_URL
  delete process.env.MOSS_TOOL_GUARD_TOKEN
  delete process.env.MOSS_TOOL_GUARD_SESSION_ID
  delete process.env.MOSS_TOOL_GUARD_TIMEOUT_MS
  delete process.env.MOSS_TOOL_GUARD_READY_FILE
  delete process.env.MOSS_WORKSPACE_PATH
  if (originalHome === undefined) delete process.env.HOME
  else process.env.HOME = originalHome
}

test('allow authorizes then dispatches before next', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    let next = 0
    const result = await run(execution(), async () => { next += 1; return 'ok' })
    assert.equal(result, 'ok')
    assert.equal(next, 1)
    assert.equal(server.state.lastAuthorize.sessionId, 's_a')
    assert.equal(server.state.lastAuthorize.toolCallId, 'call_1')
    assert.equal(server.state.lastAuthorize.tool, 'read')
    assert.equal(server.state.lastAuthorize.path, 'a.txt')
    assert.match(server.state.lastAuthorize.argsDigest, /^sha256:[0-9a-f]{64}$/)
    assert.deepEqual(server.state.lastDispatched, {
      authorizationId: 'ta_1',
      toolCallId: 'call_1',
    })
  } finally {
    cleanup()
    await server.close()
  }
})

test('successful apply writes the readiness marker with the root session', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  const ready = path.join(mkdtempSync(path.join(tmpdir(), 'moss-guard-')), 'ready')
  process.env.MOSS_TOOL_GUARD_READY_FILE = ready
  try {
    await load(server.base)
    assert.equal(readFileSync(ready, 'utf8'), 's_a')
  } finally {
    cleanup()
    await server.close()
  }
})

test('deny never calls next', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'deny', reason: 'E_TOOL_NOT_GRANTED' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    let next = 0
    await assert.rejects(
      run(execution(), async () => { next += 1 }),
      (error) => error.code === 'E_TOOL_NOT_GRANTED',
    )
    assert.equal(next, 0)
  } finally {
    cleanup()
    await server.close()
  }
})

test('ask is denied because approvals are off', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'ask', authorizationId: 'ta_1', approvalId: 'ap_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    let next = 0
    await assert.rejects(
      run(execution(), async () => { next += 1 }),
      (error) => error.code === 'E_APPROVAL_NOT_ENABLED',
    )
    assert.equal(next, 0)
  } finally {
    cleanup()
    await server.close()
  }
})

test('transport and dispatch failures never call next', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ status: 409, body: { decision: 'deny', reason: 'E_ALREADY_DISPATCHED' } }),
  })
  try {
    const run = await load(server.base)
    let next = 0
    await assert.rejects(
      run(execution(), async () => { next += 1 }),
      (error) => error.code === 'E_HTTP',
    )
    assert.equal(next, 0)
  } finally {
    cleanup()
    await server.close()
  }
})

test('timeout fails closed', async () => {
  const server = await startServer({
    authorize: async () => {
      await new Promise((resolve) => setTimeout(resolve, 200))
      return { decision: 'allow', authorizationId: 'ta_1' }
    },
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base, 50)
    let next = 0
    await assert.rejects(
      run(execution(), async () => { next += 1 }),
      (error) => error.code === 'E_UNAVAILABLE',
    )
    assert.equal(next, 0)
  } finally {
    cleanup()
    await server.close()
  }
})

test('child agent calls use root session with a prefixed call id', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    await run(execution({ agent: { id: 's_child' }, callId: 'call_2' }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.sessionId, 's_a')
    assert.equal(server.state.lastAuthorize.toolCallId, 's_child:call_2')
    assert.equal(server.state.lastDispatched.toolCallId, 's_child:call_2')
  } finally {
    cleanup()
    await server.close()
  }
})

test('office input is reported as path', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    await run(execution({ name: 'office_convert', arguments: { input: 'x.docx' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, 'x.docx')
  } finally {
    cleanup()
    await server.close()
  }
})

test('invalid authorize JSON and network errors fail closed', async () => {
  const server = await startServer({
    authorize: () => ({ raw: 'not-json' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    let next = 0
    await assert.rejects(
      run(execution(), async () => { next += 1 }),
      (error) => error.code === 'E_BAD_RESPONSE',
    )
    assert.equal(next, 0)
  } finally {
    cleanup()
    await server.close()
  }

  const unreachable = await load('http://127.0.0.1:1')
  let next = 0
  await assert.rejects(
    unreachable(execution(), async () => { next += 1 }),
    (error) => error.code === 'E_UNAVAILABLE',
  )
  assert.equal(next, 0)
})

test('generic path and stable digest are reported', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    await run(execution({ name: 'custom', arguments: { path: 'p/q.txt' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, 'p/q.txt')

    await run(execution({ callId: 'call_2', arguments: { b: 1, a: 2 } }), async () => 'ok')
    const first = server.state.lastAuthorize.argsDigest
    await run(execution({ callId: 'call_3', arguments: { a: 2, b: 1 } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.argsDigest, first)
  } finally {
    cleanup()
    await server.close()
  }
})

test('normalizes ~/ to workspace-relative paths', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    await run(execution({ arguments: { file_path: '~/notes/a.md' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, 'notes/a.md')

    await run(execution({ arguments: { file_path: '~' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, null)

    await run(execution({ arguments: { file_path: '~/' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, null)

    await run(execution({ arguments: { file_path: '~/../escape.txt' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, '../escape.txt')

    await run(execution({ name: 'custom', arguments: { path: '~/b.txt' } }), async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, 'b.txt')

    await run(execution({ name: 'document_render', arguments: { input: '~/c.docx' } }),
      async () => 'ok')
    assert.equal(server.state.lastAuthorize.path, 'c.docx')
  } finally {
    cleanup()
    await server.close()
  }
})

test('non-object arguments and missing call id fail before authorization', async () => {
  const server = await startServer({
    authorize: () => ({ decision: 'allow', authorizationId: 'ta_1' }),
    dispatched: () => ({ dispatched: true }),
  })
  try {
    const run = await load(server.base)
    let next = 0
    await assert.rejects(
      run(execution({ arguments: [] }), async () => { next += 1 }),
      (error) => error.code === 'E_BAD_ARGS',
    )
    await assert.rejects(
      run(execution({ callId: undefined }), async () => { next += 1 }),
      (error) => error.code === 'E_CALL_ID',
    )
    assert.equal(next, 0)
    assert.equal(server.state.lastAuthorize, null)
  } finally {
    cleanup()
    await server.close()
  }
})

test('missing or non-loopback URL fails plugin load', async () => {
  try {
    cleanup()
    const module = await import(
      pathToFileURL(PLUGIN).href + '?v=' + Date.now() + Math.random()
    )
    assert.throws(() => module.apply({ on: () => {} }), (error) => error.code === 'E_CONFIG')

    process.env.MOSS_TOOL_GUARD_URL = 'http://example.com:1234'
    process.env.MOSS_TOOL_GUARD_TOKEN = 'tok'
    process.env.MOSS_TOOL_GUARD_SESSION_ID = 's_a'
    const exposed = await import(
      pathToFileURL(PLUGIN).href + '?v=' + Date.now() + Math.random()
    )
    assert.throws(() => exposed.apply({ on: () => {} }), (error) => error.code === 'E_CONFIG')
  } finally {
    cleanup()
  }
})
