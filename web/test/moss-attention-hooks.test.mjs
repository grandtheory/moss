import assert from 'node:assert/strict'
import { test } from 'node:test'

import { apply, inject, name } from '../src/moss-attention-hooks.mjs'

function fakeContext() {
  const handlers = new Map()
  const registered = []
  const envelopes = []
  const services = new Map()
  services.set('mossAttention', {
    async register(request) { registered.push(request) },
    forProducer(producer) {
      return {
        producer,
        async withAttention(envelope, run) {
          envelopes.push(envelope)
          return run()
        },
      }
    },
  })
  const ctx = {
    get(serviceName) { return services.get(serviceName) },
    on(event, handler) { handlers.set(event, handler) },
    logger: { warn() {} },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return { ctx, handlers, registered, envelopes }
}

test('registers the native-tool producer and maps ask_user_question', async () => {
  const { ctx, handlers, registered, envelopes } = fakeContext()
  apply(ctx)
  assert.equal(name, 'moss-attention-hooks')
  assert.deepEqual(inject, ['tools', 'mossAttention'])
  assert.deepEqual(registered[0], {
    producer: 'moss.tools',
    kinds: [{ kind: 'ASK_QUESTION', defaultEnabled: true, ttlSeconds: null }],
  })

  const handler = handlers.get('tools/execute')
  const exec = {
    name: 'ask_user_question',
    arguments: { question: '选哪家？' },
    callId: 'call-1',
    agent: { session: { id: 's_1' } },
  }
  let called = 0
  const result = await handler(exec, async () => { called++; return 'answer' })
  assert.equal(result, 'answer')
  assert.equal(called, 1)
  assert.deepEqual(envelopes[0], {
    kind: 'ASK_QUESTION',
    title: '选哪家？',
    body: undefined,
    refs: { sessionId: 's_1' },
    actions: [{ id: 'open', label: '去回答', target: 'session' }],
    dismissible: true,
    dedupeKey: 'ask:s_1:call-1',
  })
})

test('passes other tools straight through', async () => {
  const { ctx, handlers, envelopes } = fakeContext()
  apply(ctx)
  const handler = handlers.get('tools/execute')
  let called = 0
  await handler({ name: 'read', arguments: {} }, async () => { called++ })
  assert.equal(called, 1)
  assert.equal(envelopes.length, 0)
})
