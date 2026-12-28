import assert from 'node:assert/strict'
import { test } from 'node:test'

import { apply, inject, name } from '../src/moss-attention-hooks.mjs'

function fakeContext(bridge) {
  const handlers = new Map()
  const options = new Map()
  const registered = []
  const envelopes = []
  const services = new Map()
  if (bridge !== undefined) services.set('mossPendingInteractions', bridge)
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
  return { ctx, handlers, options, registered, envelopes, services }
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
  const envelope = envelopes[0]
  assert.match(envelope.payload.interactionId, /^int_q_[0-9a-f-]+$/)
  assert.deepEqual({ ...envelope, payload: undefined }, {
    kind: 'ASK_QUESTION',
    title: '选哪家？',
    body: undefined,
    refs: { sessionId: 's_1' },
    actions: [{ id: 'open', label: '去回答', target: 'session' }],
    dismissible: true,
    dedupeKey: 'ask:s_1:call-1',
    payload: undefined,
  })
  assert.deepEqual(envelope.payload, {
    interactionId: envelope.payload.interactionId,
    tool: 'ask_user_question',
    callId: 'call-1',
    questions: [{ id: 'question', question: '选哪家？' }],
  })
})

test('payload keeps an explicit null callId when the tool call has none', async () => {
  const { ctx, handlers, envelopes } = fakeContext()
  apply(ctx)
  const result = await handlers.get('tools/execute')({
    name: 'ask_user_question',
    arguments: { questions: [{ id: 'q1', question: '继续吗？' }] },
    agent: { session: { id: 's_1' } },
  }, async () => 'ok')
  assert.equal(result, 'ok')
  assert.equal(envelopes[0].payload.callId, null)
  assert.deepEqual(envelopes[0].payload.questions, [{ id: 'q1', question: '继续吗？' }])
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


test('registers the user-questions waterfall ahead of the native answerer', () => {
  const { ctx, options } = fakeContext()
  apply(ctx)
  assert.deepEqual(options.get('user-questions/request'), { prepend: true })
})

test('registers pending questions and forwards structured question payload', async () => {
  const opened = []
  const closed = []
  const bridge = {
    openQuestion(spec) {
      opened.push(spec)
      return { interactionId: spec.interactionId, decide: new Promise(() => {}) }
    },
    close(id, result) { closed.push({ id, result }) },
  }
  const { ctx, handlers, envelopes } = fakeContext(bridge)
  apply(ctx)
  const exec = {
    name: 'ask_user_question',
    arguments: {
      questions: [{
        id: 'q1', question: '选哪家？', header: '供应商', multi_select: true,
        detail: '需要对比报价与交期',
        options: [{ label: 'A', description: '第一' }, { label: 'B' }],
        intent: { kind: 'approval', approve: '允许', reject: '拒绝' },
      }],
    },
    callId: 'call-9',
    agent: { session: { id: 's_1' } },
  }
  const result = await handlers.get('tools/execute')(exec, async () => 'native')
  assert.equal(result, 'native')
  assert.equal(opened.length, 1)
  assert.equal(opened[0].sessionId, 's_1')
  assert.equal(opened[0].callId, 'call-9')
  assert.match(opened[0].interactionId, /^int_q_/)
  assert.deepEqual(opened[0].questions, [{
    id: 'q1', question: '选哪家？', header: '供应商', multiSelect: true,
    detail: '需要对比报价与交期',
    options: [{ label: 'A', description: '第一' }, { label: 'B' }],
    intent: { kind: 'approval', approve: '允许', reject: '拒绝' },
  }])
  assert.equal(envelopes[0].payload.interactionId, opened[0].interactionId)
  assert.equal(envelopes[0].payload.questions[0].intent.kind, 'approval')
  assert.equal(closed.length, 1)
  assert.equal(closed[0].result.completed, true)
})

test('external answer and native answer race first-wins on the question waterfall', async () => {
  const decisions = []
  const completions = []
  const handle = {
    interactionId: 'int_q_1',
    questions: [{ id: 'q1', question: '选哪家？' }],
    decide: new Promise(resolve => decisions.push(resolve)),
    complete(result) { completions.push(result) },
  }
  const { ctx, handlers } = fakeContext({ claimQuestion: () => handle })
  apply(ctx)
  const request = { agent: { session: { id: 's_1' } }, questions: handle.questions }
  const pending = handlers.get('user-questions/request')(request, () => new Promise(() => {}))
  decisions[0]({ kind: 'answer', answer: { answers: [{ id: 'q1', selected: ['A'] }] } })
  assert.deepEqual(await pending, { answers: [{ id: 'q1', selected: ['A'] }] })
  assert.deepEqual(completions[0], { completed: true, outcome: 'external' })

  const nativeCompletions = []
  const nativeHandle = {
    interactionId: 'int_q_2',
    questions: handle.questions,
    decide: new Promise(() => {}),
    complete(result) { nativeCompletions.push(result) },
  }
  const native = fakeContext({ claimQuestion: () => nativeHandle })
  apply(native.ctx)
  const resolved = await native.handlers.get('user-questions/request')(
    request, async () => 'native')
  assert.equal(resolved, 'native')
  assert.deepEqual(nativeCompletions[0], { completed: true, outcome: 'native' })
})

test('external approval decision maps to question intent option labels', async () => {
  const decisions = []
  const handle = {
    interactionId: 'int_q_3',
    questions: [{
      id: 'q1', intent: { kind: 'approval', approve: '允许', reject: '拒绝' },
    }],
    decide: new Promise(resolve => decisions.push(resolve)),
    complete() {},
  }
  const { ctx, handlers } = fakeContext({ claimQuestion: () => handle })
  apply(ctx)
  const request = { agent: { session: { id: 's_1' } }, questions: handle.questions }
  const approved = handlers.get('user-questions/request')(request, () => new Promise(() => {}))
  decisions[0]({ kind: 'decision', outcome: 'allowed-once' })
  assert.deepEqual(await approved, { answers: [{ id: 'q1', selected: ['允许'] }] })

  const decisions2 = []
  const handle2 = { ...handle, decide: new Promise(resolve => decisions2.push(resolve)) }
  const second = fakeContext({ claimQuestion: () => handle2 })
  apply(second.ctx)
  const rejected = second.handlers.get('user-questions/request')(
    request, () => new Promise(() => {}))
  decisions2[0]({ kind: 'decision', outcome: 'rejected' })
  assert.deepEqual(await rejected, { answers: [{ id: 'q1', selected: ['拒绝'] }] })
})

test('question waterfall passes through when no pending handle exists', async () => {
  const { ctx, handlers } = fakeContext({ claimQuestion: () => undefined })
  apply(ctx)
  let called = 0
  const result = await handlers.get('user-questions/request')(
    { agent: { session: { id: 's_1' } } },
    async () => { called += 1; return 'native' })
  assert.equal(result, 'native')
  assert.equal(called, 1)
})

test('blocks ask_user_question while a pending confirmation card exists', async () => {
  const previousFetch = globalThis.fetch
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const calls = []
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:19090'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'test-token'
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), init })
    return {
      ok: true,
      async json() {
        return {
          proposals: [{
            status: 'pending',
            expiresAt: new Date(Date.now() + 60_000).toISOString(),
          }],
        }
      },
    }
  }
  try {
    const { ctx, handlers, envelopes } = fakeContext()
    apply(ctx)
    let called = 0
    await assert.rejects(
      handlers.get('tools/execute')({
        name: 'ask_user_question',
        arguments: { question: '确认创建项目？' },
        callId: 'call-confirm',
        agent: { session: { id: 's_main' } },
      }, async () => { called += 1; return 'native' }),
      error => error.code === 'E_CONFIRMATION_PENDING'
        && /ask_user_question/.test(error.message))
    assert.equal(called, 0)
    assert.equal(envelopes.length, 0)
    assert.equal(calls.length, 1)
    assert.equal(calls[0].url,
      'http://127.0.0.1:19090/moss/web/confirmations?mainSessionId=s_main&status=pending')
    assert.equal(calls[0].init.headers.Authorization, 'Bearer test-token')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('ask_user_question is allowed when confirmation is absent, expired or control unavailable', async () => {
  const previousFetch = globalThis.fetch
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:19090'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'test-token'
  try {
    for (const response of [
      async () => ({
        ok: true,
        async json() {
          return {
            proposals: [{ status: 'pending', expiresAt: '2000-01-01T00:00:00Z' }],
          }
        },
      }),
      async () => ({ ok: true, async json() { return { proposals: [] } } }),
      async () => { throw new Error('control unavailable') },
    ]) {
      globalThis.fetch = response
      const { ctx, handlers, envelopes } = fakeContext()
      apply(ctx)
      let called = 0
      const result = await handlers.get('tools/execute')({
        name: 'ask_user_question',
        arguments: { question: '需要补充什么信息？' },
        callId: 'call-ask',
        agent: { session: { id: 's_main' } },
      }, async () => { called += 1; return 'native' })
      assert.equal(result, 'native')
      assert.equal(called, 1)
      assert.equal(envelopes.length, 1)
    }
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})
