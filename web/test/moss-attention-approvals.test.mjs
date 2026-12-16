import assert from 'node:assert/strict'
import { test } from 'node:test'

import { apply, inject, name } from '../src/moss-attention-approvals.mjs'

function fakeContext({ emitFails = false, bridge } = {}) {
  const handlers = new Map()
  const options = new Map()
  const registered = []
  const emitted = []
  const transitions = []
  const services = new Map()
  if (bridge !== undefined) services.set('mossPendingInteractions', bridge)
  services.set('mossAttention', {
    async register(request) { registered.push(request) },
    forProducer(producer) {
      return {
        producer,
        async emit(envelope) {
          if (emitFails) throw new Error('control down')
          emitted.push(envelope)
          return { attentionId: 'att_1' }
        },
        async transition(attentionId, state, reason) {
          transitions.push({ attentionId, state, reason })
        },
      }
    },
  })
  const ctx = {
    get(serviceName) { return services.get(serviceName) },
    on(event, handler, listenerOptions) {
      handlers.set(event, handler)
      options.set(event, listenerOptions)
    },
    logger: { warn() {} },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return { ctx, handlers, options, registered, emitted, transitions }
}

function flush() {
  return new Promise(resolve => setImmediate(resolve))
}

function request(overrides = {}) {
  return {
    toolName: 'bash',
    reason: '需要写入工作区外的文件',
    callId: 'call-1',
    agent: { session: { id: 's_1' } },
    ...overrides,
  }
}

test('registers TOOL_APPROVAL and mirrors a native approval', async () => {
  const { ctx, handlers, options, registered, emitted, transitions } = fakeContext()
  apply(ctx)
  assert.equal(name, 'moss-attention-approvals')
  assert.deepEqual(inject, ['mossAttention'])
  assert.deepEqual(registered[0], {
    producer: 'moss.tools',
    kinds: [{ kind: 'TOOL_APPROVAL', defaultEnabled: true, ttlSeconds: null }],
  })
  assert.deepEqual(options.get('approval/request'), { prepend: true })

  const handler = handlers.get('approval/request')
  const outcome = await handler(request(), async () => 'allowed-once')
  await flush()
  assert.equal(outcome, 'allowed-once')
  const envelope = emitted[0]
  assert.match(envelope.payload.interactionId, /^int_a_[0-9a-f-]+$/)
  assert.deepEqual({ ...envelope, payload: undefined }, {
    kind: 'TOOL_APPROVAL',
    title: '审批：bash',
    body: '需要写入工作区外的文件',
    refs: { sessionId: 's_1' },
    actions: [{ id: 'open', label: '去审批', target: 'session' }],
    dismissible: false,
    dedupeKey: 'approval:s_1:call-1',
    payload: undefined,
  })
  assert.deepEqual(envelope.payload, {
    interactionId: envelope.payload.interactionId,
    tool: 'approval',
    toolName: 'bash',
    callId: 'call-1',
    reason: '需要写入工作区外的文件',
  })
  assert.deepEqual(transitions[0], {
    attentionId: 'att_1', state: 'RESOLVED', reason: 'allowed-once',
  })
})

for (const outcomeName of ['rejected', 'cancelled', 'unavailable']) {
  test(`cancels the item when the native approval is ${outcomeName}`, async () => {
    const { ctx, handlers, transitions } = fakeContext()
    apply(ctx)
    const outcome = await handlers.get('approval/request')(
      request({ toolName: 'write' }), async () => outcomeName)
    await flush()
    assert.equal(outcome, outcomeName)
    assert.equal(transitions[0].state, 'CANCELLED')
    assert.equal(transitions[0].reason, outcomeName)
  })
}

test('does not mirror session_spawn; moss-task-tools owns that approval', async () => {
  const { ctx, handlers, emitted } = fakeContext()
  apply(ctx)
  let called = 0
  const outcome = await handlers.get('approval/request')(
    request({ toolName: 'session_spawn' }), async () => { called++; return 'allowed-once' })
  assert.equal(outcome, 'allowed-once')
  assert.equal(called, 1)
  assert.equal(emitted.length, 0)
})

test('does not mirror attention_decide; the decision itself carries a native confirm', async () => {
  const { ctx, handlers, emitted } = fakeContext()
  apply(ctx)
  let called = 0
  const outcome = await handlers.get('approval/request')(
    request({ toolName: 'attention_decide' }), async () => { called++; return 'allowed-once' })
  assert.equal(outcome, 'allowed-once')
  assert.equal(called, 1)
  assert.equal(emitted.length, 0)
})

test('keeps the native approval working when attention emit fails', async () => {
  const { ctx, handlers, emitted, transitions } = fakeContext({ emitFails: true })
  apply(ctx)
  let called = 0
  const outcome = await handlers.get('approval/request')(
    request(), async () => { called++; return 'rejected' })
  assert.equal(outcome, 'rejected')
  assert.equal(called, 1)
  assert.equal(emitted.length, 0)
  assert.equal(transitions.length, 0)
})

test('cancels the item when the native approval throws', async () => {
  const { ctx, handlers, transitions } = fakeContext()
  apply(ctx)
  await assert.rejects(
    handlers.get('approval/request')(request(), async () => { throw new Error('native failed') }),
    /native failed/,
  )
  await flush()
  assert.equal(transitions[0].state, 'CANCELLED')
  assert.equal(transitions[0].reason, 'approval-error')
})

test('does not create an item for a request already aborted', async () => {
  const { ctx, handlers, emitted } = fakeContext()
  apply(ctx)
  let called = 0
  const outcome = await handlers.get('approval/request')(
    request({ signal: { aborted: true } }),
    async () => { called++; return 'cancelled' })
  assert.equal(outcome, 'cancelled')
  assert.equal(called, 1)
  assert.equal(emitted.length, 0)
})

test('treats an abort during the native approval as cancelled', async () => {
  const { ctx, handlers, transitions } = fakeContext()
  apply(ctx)
  const req = request({ signal: { aborted: false } })
  const outcome = await handlers.get('approval/request')(req, async () => {
    req.signal.aborted = true
    return 'allowed-once'
  })
  await flush()
  assert.equal(outcome, 'cancelled')
  assert.equal(transitions[0].state, 'CANCELLED')
  assert.equal(transitions[0].reason, 'cancelled')
})

test('includes the session in the dedupe key when callId repeats', async () => {
  const { ctx, handlers, emitted } = fakeContext()
  apply(ctx)
  const handler = handlers.get('approval/request')
  await handler(request({ agent: { session: { id: 's_1' } } }), async () => 'rejected')
  await handler(request({ agent: { session: { id: 's_2' } } }), async () => 'rejected')
  await flush()
  assert.equal(emitted[0].dedupeKey, 'approval:s_1:call-1')
  assert.equal(emitted[1].dedupeKey, 'approval:s_2:call-1')
})


test('registers pending approvals and forwards approval decisions', async () => {
  const opened = []
  const completions = []
  const decide = Promise.withResolvers()
  const bridge = {
    openApproval(spec) {
      opened.push(spec)
      return {
        interactionId: spec.interactionId,
        decide: decide.promise,
        complete(result) { completions.push(result) },
      }
    },
  }
  const { ctx, handlers, emitted, transitions } = fakeContext({ bridge })
  apply(ctx)
  const pending = handlers.get('approval/request')(
    request(), () => new Promise(() => {}))
  await flush()
  assert.equal(opened.length, 1)
  assert.equal(opened[0].sessionId, 's_1')
  assert.equal(opened[0].toolName, 'bash')
  assert.equal(opened[0].callId, 'call-1')
  assert.match(opened[0].interactionId, /^int_a_/)
  assert.equal(emitted[0].payload.interactionId, opened[0].interactionId)
  assert.equal(emitted[0].payload.tool, 'approval')
  assert.equal(emitted[0].payload.toolName, 'bash')

  decide.resolve({ kind: 'decision', outcome: 'allowed-once' })
  assert.equal(await pending, 'allowed-once')
  assert.deepEqual(transitions[0], {
    attentionId: 'att_1', state: 'RESOLVED', reason: 'allowed-once',
  })
  assert.deepEqual(completions, [{ completed: true, outcome: 'external' }])
})

test('native approval wins the race and closes the pending approval handle', async () => {
  const opened = []
  const completions = []
  const bridge = {
    openApproval(spec) {
      opened.push(spec)
      return {
        interactionId: spec.interactionId,
        decide: new Promise(() => {}),
        complete(result) { completions.push(result) },
      }
    },
  }
  const { ctx, handlers, transitions } = fakeContext({ bridge })
  apply(ctx)
  const outcome = await handlers.get('approval/request')(
    request({ toolName: 'write' }), async () => 'rejected')
  assert.equal(outcome, 'rejected')
  assert.deepEqual(completions, [{ completed: true, outcome: 'native' }])
  assert.deepEqual(transitions[0], {
    attentionId: 'att_1', state: 'CANCELLED', reason: 'rejected',
  })
})

test('skipped approvals never register with the pending bridge', async () => {
  const opened = []
  const bridge = {
    openApproval(spec) {
      opened.push(spec)
      return { decide: new Promise(() => {}), complete() {} }
    },
  }
  for (const toolName of ['session_spawn', 'attention_decide']) {
    const { ctx, handlers } = fakeContext({ bridge })
    apply(ctx)
    const outcome = await handlers.get('approval/request')(
      request({ toolName }), async () => 'allowed-once')
    assert.equal(outcome, 'allowed-once')
  }
  assert.equal(opened.length, 0)
})
