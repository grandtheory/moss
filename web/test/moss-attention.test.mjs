import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, name } from '../src/moss-attention.mjs'

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_TOOL_GUARD_SESSION_ID
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl(handler) {
  const requests = []
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      const parsed = body === '' ? undefined : JSON.parse(body)
      requests.push({ path: request.url, method: request.method, body: parsed })
      response.setHeader('Content-Type', 'application/json')
      const result = handler?.(request, parsed, requests)
      if (result?.status !== undefined) {
        response.writeHead(result.status, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify(result.body ?? { error: 'E_CONTROL' }))
        return
      }
      response.end(JSON.stringify(result ?? {
        attentionId: 'att_1', producer: parsed?.producer, kind: parsed?.kind,
      }))
    })
  })
  servers.push(server)
  return new Promise(resolve => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ requests, url: `http://127.0.0.1:${server.address().port}` })
    })
  })
}

function fakeContext() {
  const services = new Map()
  const logs = []
  const ctx = {
    provide(serviceName, value) { services.set(serviceName, value) },
    get(serviceName) { return services.get(serviceName) },
    logger: {
      warn(message) { logs.push(message) },
    },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return { ctx, services, logs }
}

async function configured(handler) {
  const control = await fakeControl(handler)
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  process.env.MOSS_TOOL_GUARD_SESSION_ID = 's_runtime'
  const fake = fakeContext()
  apply(fake.ctx)
  return { control, ...fake, service: fake.services.get('mossAttention') }
}

test('provides mossAttention and registers producers', async () => {
  const { service, control } = await configured()
  assert.equal(name, 'moss-attention')
  assert.ok(service)
  await service.register({
    producer: 'acme.review',
    kinds: [{ kind: 'REVIEW', defaultEnabled: true, ttlSeconds: 60 }],
  })
  assert.deepEqual(control.requests[0].body, {
    producer: 'acme.review',
    kinds: [{ kind: 'REVIEW', defaultEnabled: true, ttlSeconds: 60 }],
  })
})

test('forProducer injects producer and runtime session', async () => {
  const { service, control } = await configured()
  const attention = service.forProducer('acme.review')
  const item = await attention.emit({
    kind: 'REVIEW', title: '评审', refs: { taskId: 't_1' },
  })
  assert.equal(item.attentionId, 'att_1')
  assert.deepEqual(control.requests[0].body, {
    schemaVersion: 1,
    kind: 'REVIEW',
    title: '评审',
    producer: 'acme.review',
    refs: { sessionId: 's_runtime', taskId: 't_1' },
  })

  await attention.transition('att_1', 'RESOLVED', 'done')
  assert.equal(control.requests[1].path, '/moss/web/attention/att_1/transition')
  assert.deepEqual(control.requests[1].body, {
    to: 'RESOLVED', by: 'acme.review', reason: 'done',
  })
})

test('withAttention resolves on success and cancels on failure', async () => {
  const { service, control } = await configured()
  const attention = service.forProducer('acme.review')
  const value = await attention.withAttention(
    { kind: 'REVIEW', title: '跑一次' },
    async () => 'result')
  assert.equal(value, 'result')
  assert.deepEqual(control.requests.at(-1).body,
    { to: 'RESOLVED', by: 'acme.review', reason: 'completed' })

  await assert.rejects(attention.withAttention(
    { kind: 'REVIEW', title: '失败' },
    async () => { throw new Error('boom') }), /boom/)
  assert.deepEqual(control.requests.at(-1).body,
    { to: 'CANCELLED', by: 'acme.review', reason: 'failed' })
})

test('withAttention best-effort keeps running when emit fails', async () => {
  const { service, logs } = await configured(() => ({
    status: 403, body: { error: 'E_ATTENTION_POLICY' },
  }))
  const attention = service.forProducer('acme.review')
  const value = await attention.withAttention(
    { kind: 'REVIEW', title: 'x' },
    async () => 'ran')
  assert.equal(value, 'ran')
  assert.ok(logs.some(message => message.includes('emit failed')))

  await assert.rejects(attention.withAttention(
    { kind: 'REVIEW', title: 'x' },
    async () => 'unused',
    { bestEffort: false }), error => error.code === 'E_ATTENTION_POLICY')
})
