import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, inject, name } from '../src/moss-pending-interactions.mjs'

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl() {
  const requests = []
  const state = {
    attention: new Map(),
    eventsFails: false,
  }
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      const parsed = body === '' ? undefined : JSON.parse(body)
      requests.push({
        method: request.method,
        path: request.url,
        body: parsed,
        authorization: request.headers.authorization,
      })
      response.setHeader('Content-Type', 'application/json')
      const match = /^\/moss\/web\/attention\/([^/?]+)\?/.exec(request.url)
      if (request.method === 'GET' && match !== null) {
        const id = decodeURIComponent(match[1])
        const item = state.attention.get(id)
        if (item === undefined) {
          response.writeHead(404, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_ATTENTION_NOT_FOUND' }))
          return
        }
        response.end(JSON.stringify(item))
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/events') {
        if (state.eventsFails) {
          response.writeHead(500, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_INTERNAL' }))
          return
        }
        response.end('{"accepted":true}')
        return
      }
      response.end('{"accepted":true}')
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
  const approvals = []
  const logs = []
  const approvalResult = { value: 'allowed-once', error: undefined }
  const services = new Map()
  const ctx = {
    provide(serviceName, value) { services.set(serviceName, value) },
    get(serviceName) { return services.get(serviceName) },
    logger: {
      info: message => logs.push(['info', message]),
      warn: message => logs.push(['warn', message]),
      debug() {},
      error: message => logs.push(['error', message]),
    },
    tools: {
      register(tool) {
        tools.push(tool)
        return () => {}
      },
    },
    approval: {
      async request(request, signal) {
        approvals.push({ request, signal })
        if (approvalResult.error !== undefined) throw approvalResult.error
        return approvalResult.value
      },
    },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return { ctx, tools, approvals, approvalResult, logs, services }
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

function deferred() {
  return Promise.withResolvers()
}

test('registers the pending service and attention tools', async () => {
  const fake = await configured()
  assert.equal(name, 'moss-pending-interactions')
  assert.deepEqual(inject, ['tools', 'approval'])
  assert.deepEqual(fake.tools.map(candidate => candidate.name).sort(),
    ['attention_answer', 'attention_decide'])
  const bridge = fake.ctx.get('mossPendingInteractions')
  assert.ok(bridge)
  assert.equal(typeof bridge.openQuestion, 'function')
  assert.equal(typeof bridge.openApproval, 'function')
  assert.equal(typeof bridge.resolve, 'function')
})

test('bridge resolves questions and approvals only while open', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const question = bridge.openQuestion({
    interactionId: 'int_q_1', sessionId: 's_worker', callId: 'c1',
  })
  const claimed = bridge.claimQuestion('s_worker')
  assert.equal(claimed.interactionId, 'int_q_1')
  assert.equal(bridge.claimQuestion('s_worker'), undefined)
  const decisionPromise = claimed.decide
  const resolution = bridge.resolve('int_q_1', {
    kind: 'answer', answer: { answers: [{ id: 'q1', selected: ['A'] }] },
  })
  claimed.complete({ completed: true })
  assert.deepEqual(await resolution, { accepted: true, completed: true })
  assert.deepEqual(await decisionPromise, {
    kind: 'answer', answer: { answers: [{ id: 'q1', selected: ['A'] }] },
  })
  assert.deepEqual(await bridge.resolve('int_q_1', {
    kind: 'answer', answer: { answers: [] },
  }), { accepted: false, code: 'E_INTERACTION_CLOSED' })
  assert.deepEqual(await bridge.resolve('missing', {
    kind: 'answer', answer: { answers: [] },
  }), { accepted: false, code: 'E_INTERACTION_NOT_FOUND' })
  assert.equal(question.interactionId, 'int_q_1')

  const approval = bridge.openApproval({
    interactionId: 'int_a_1', sessionId: 's_worker', toolName: 'bash',
    callId: 'c2', reason: 'write',
  })
  approval.decide.then(() => approval.complete({ completed: true }))
  assert.deepEqual(await bridge.resolve('int_a_1', {
    kind: 'decision', outcome: 'rejected',
  }), { accepted: true, completed: true })
  assert.deepEqual(await approval.decide, { kind: 'decision', outcome: 'rejected' })
  assert.deepEqual(await bridge.resolve('int_a_1', {
    kind: 'decision', outcome: 'allowed-once',
  }), { accepted: false, code: 'E_INTERACTION_CLOSED' })
  assert.deepEqual(await bridge.resolve('int_a_1', {
    kind: 'decision', outcome: 'nope',
  }), { accepted: false, code: 'E_INTERACTION_CLOSED' })
})

test('bridge rejects malformed payloads', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  bridge.openQuestion({ interactionId: 'int_q_bad', sessionId: 's_worker' })
  assert.deepEqual(await bridge.resolve('int_q_bad', {
    kind: 'answer', answer: { answers: 'nope' },
  }), { accepted: false, code: 'E_BAD_ARGS' })
  bridge.openApproval({ interactionId: 'int_a_bad', sessionId: 's_worker', toolName: 'bash' })
  assert.deepEqual(await bridge.resolve('int_a_bad', {
    kind: 'decision', outcome: 'cancelled',
  }), { accepted: false, code: 'E_BAD_ARGS' })
  bridge.closeAll('test')
  assert.deepEqual(await bridge.resolve('int_q_bad', {
    kind: 'answer', answer: { answers: [] },
  }), { accepted: false, code: 'E_INTERACTION_CLOSED' })
})

test('attention_answer routes structured answers to the pending question', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const handle = bridge.openQuestion({
    interactionId: 'int_q_route', sessionId: 's_worker', callId: 'c1',
  })
  handle.claim = () => handle
  bridge.claimQuestion('s_worker')
  fake.control.state.attention.set('att_1', {
    attentionId: 'att_1',
    kind: 'ASK_QUESTION',
    state: 'OPEN',
    title: '选哪家？',
    refs: { sessionId: 's_worker' },
    payload: {
      interactionId: 'int_q_route',
      tool: 'ask_user_question',
      questions: [{ id: 'q1', question: '选哪家？' }],
    },
  })
  handle.decide.then(() => handle.complete({ completed: true }))
  const pending = tool(fake.tools, 'attention_answer').execute({
    attentionId: 'att_1',
    answers: [{ id: 'q1', selected: ['A'], custom: '备注' }],
  }, exec())
  const decision = await handle.decide
  assert.deepEqual(decision, {
    kind: 'answer',
    answer: { answers: [{ id: 'q1', selected: ['A'], custom: '备注' }] },
  })
  const result = await pending
  assert.deepEqual(result, {
    attentionId: 'att_1', routed: true, interactionId: 'int_q_route',
  })
  const request = fake.control.requests[0]
  assert.equal(request.method, 'GET')
  assert.equal(request.path, '/moss/web/attention/att_1?actorSessionId=s_main')
  const event = fake.control.requests.find(candidate =>
    candidate.method === 'POST' && candidate.path === '/moss/web/events')
  assert.equal(event.body.sessionId, 's_main')
  assert.equal(event.body.type, 'ATTENTION_ROUTED')
  assert.match(event.body.eventId, /^evt_attention_route_att_1_/)
  assert.deepEqual(event.body.payload, {
    source: 'MAIN',
    actorSessionId: 's_main',
    attentionId: 'att_1',
    interactionId: 'int_q_route',
    targetSessionId: 's_worker',
    route: 'answer',
    questionCount: 1,
  })
})

test('attention_answer refuses approval kinds with the confirmation error', async () => {
  const fake = await configured()
  fake.control.state.attention.set('att_tool_approval', {
    attentionId: 'att_tool_approval',
    kind: 'TOOL_APPROVAL',
    state: 'OPEN',
    refs: { sessionId: 's_worker' },
    payload: { interactionId: 'int_a_x', tool: 'approval' },
  })
  await assert.rejects(
    tool(fake.tools, 'attention_answer').execute({
      attentionId: 'att_tool_approval', answers: [{ id: 'q1', selected: ['批准'] }],
    }, exec()),
    error => error.code === 'E_APPROVAL_REQUIRES_CONFIRMATION')
  const bridge = fake.ctx.get('mossPendingInteractions')
  const question = bridge.openQuestion({
    interactionId: 'int_q_approval_bridge', sessionId: 's_worker',
    questions: [{ id: 'q1', intent: { kind: 'approval', approve: '批准', reject: '拒绝' } }],
  })
  assert.deepEqual(await bridge.resolve('int_q_approval_bridge', {
    kind: 'answer', answer: { answers: [{ id: 'q1', selected: ['批准'] }] },
  }), { accepted: false, code: 'E_APPROVAL_REQUIRES_CONFIRMATION' })
  bridge.close(question.interactionId)
})

test('bridge rejects external resolution when the native interaction wins first', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const question = bridge.openQuestion({
    interactionId: 'int_q_native_race', sessionId: 's_worker',
  })
  const claimed = bridge.claimQuestion('s_worker')
  const resolution = bridge.resolve('int_q_native_race', {
    kind: 'answer', answer: { answers: [{ id: 'q', selected: ['A'] }] },
  })
  claimed.complete({ completed: true, outcome: 'native' })
  assert.deepEqual(await resolution, { accepted: false, code: 'E_INTERACTION_CLOSED' })
  assert.equal(question.interactionId, 'int_q_native_race')
})

test('attention_answer refuses approval-intent questions and closed interactions', async () => {
  const fake = await configured()
  fake.control.state.attention.set('att_approval_q', {
    attentionId: 'att_approval_q',
    kind: 'ASK_QUESTION',
    state: 'OPEN',
    refs: { sessionId: 's_worker' },
    payload: {
      interactionId: 'int_q_approval',
      questions: [{ id: 'q1', intent: { kind: 'approval' } }],
    },
  })
  await assert.rejects(
    tool(fake.tools, 'attention_answer').execute({
      attentionId: 'att_approval_q', answers: [{ id: 'q1', selected: ['批准'] }],
    }, exec()),
    error => error.code === 'E_APPROVAL_REQUIRES_CONFIRMATION')

  const bridge = fake.ctx.get('mossPendingInteractions')
  bridge.openQuestion({ interactionId: 'int_q_missing', sessionId: 's_worker' })
  bridge.close('int_q_missing')
  fake.control.state.attention.set('att_closed', {
    attentionId: 'att_closed',
    kind: 'ASK_QUESTION',
    state: 'OPEN',
    refs: { sessionId: 's_worker' },
    payload: { interactionId: 'int_q_missing', questions: [] },
  })
  await assert.rejects(
    tool(fake.tools, 'attention_answer').execute({
      attentionId: 'att_closed', answers: [{ id: 'q1' }],
    }, exec()),
    error => error.code === 'E_INTERACTION_CLOSED')

  fake.control.state.attention.set('att_not_open', {
    attentionId: 'att_not_open', kind: 'ASK_QUESTION', state: 'RESOLVED',
  })
  await assert.rejects(
    tool(fake.tools, 'attention_answer').execute({
      attentionId: 'att_not_open', answers: [{ id: 'q1' }],
    }, exec()),
    error => error.code === 'E_ATTENTION_NOT_OPEN')

  await assert.rejects(
    tool(fake.tools, 'attention_answer').execute({
      attentionId: 'att_missing', answers: [{ id: 'q1' }],
    }, exec()),
    error => error.code === 'E_ATTENTION_NOT_FOUND')
})

test('attention_decide requires native user confirmation before routing', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const handle = bridge.openApproval({
    interactionId: 'int_a_route', sessionId: 's_worker', toolName: 'bash',
    callId: 'c1', reason: '写入工作区外',
  })
  handle.decide.then(() => handle.complete({ completed: true }))
  fake.control.state.attention.set('att_a', {
    attentionId: 'att_a',
    kind: 'TOOL_APPROVAL',
    state: 'OPEN',
    title: '审批：bash',
    refs: { sessionId: 's_worker' },
    payload: {
      interactionId: 'int_a_route', tool: 'approval', toolName: 'bash', callId: 'c1',
      reason: '写入工作区外',
    },
  })
  const call = exec()
  const result = await tool(fake.tools, 'attention_decide').execute({
    attentionId: 'att_a', decision: 'approve',
  }, call)
  assert.deepEqual(result, { attentionId: 'att_a', decision: 'approve', routed: true })
  assert.equal(fake.approvals.length, 1)
  assert.equal(fake.approvals[0].request.toolName, 'attention_decide')
  assert.equal(fake.approvals[0].request.agent, call.agent)
  assert.equal(fake.approvals[0].request.callId, 'call-1')
  assert.equal(fake.approvals[0].request.signal, call.signal)
  assert.equal(fake.approvals[0].signal, undefined)
  assert.match(fake.approvals[0].request.reason, /确认批准待处理：审批：bash/)
  assert.match(fake.approvals[0].request.reason, /工具：bash/)
  assert.match(fake.approvals[0].request.reason, /原因：写入工作区外/)
  assert.match(fake.approvals[0].request.reason, /会话：s_worker/)
  const event = fake.control.requests.find(candidate =>
    candidate.method === 'POST' && candidate.path === '/moss/web/events')
  assert.deepEqual(event.body.payload, {
    source: 'MAIN',
    actorSessionId: 's_main',
    attentionId: 'att_a',
    interactionId: 'int_a_route',
    targetSessionId: 's_worker',
    route: 'approval',
    decision: 'approve',
    confirmedBy: 'user-native-approval',
  })
})

test('attention_decide maps reject and refuses without confirmed outcome', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const handle = bridge.openApproval({
    interactionId: 'int_a_reject', sessionId: 's_worker', toolName: 'bash',
  })
  let decision
  handle.decide.then(value => {
    decision = value
    handle.complete({ completed: true })
  })
  fake.control.state.attention.set('att_reject', {
    attentionId: 'att_reject',
    kind: 'TOOL_APPROVAL',
    state: 'OPEN',
    title: '审批：bash',
    refs: { sessionId: 's_worker' },
    payload: { interactionId: 'int_a_reject', tool: 'approval' },
  })
  fake.approvalResult.value = 'allowed-once'
  const result = await tool(fake.tools, 'attention_decide').execute({
    attentionId: 'att_reject', decision: 'reject',
  }, exec())
  assert.equal(result.decision, 'reject')
  assert.deepEqual(decision, { kind: 'decision', outcome: 'rejected' })
  const event = fake.control.requests.find(candidate =>
    candidate.method === 'POST' && candidate.path === '/moss/web/events')
  assert.equal(event.body.payload.decision, 'reject')

  fake.approvalResult.value = 'rejected'
  await assert.rejects(
    tool(fake.tools, 'attention_decide').execute({
      attentionId: 'att_reject', decision: 'approve',
    }, exec()),
    error => error.code === 'E_NOT_CONFIRMED')

  fake.approvalResult.value = 'allowed-once'
  fake.approvalResult.error = new Error('native down')
  await assert.rejects(
    tool(fake.tools, 'attention_decide').execute({
      attentionId: 'att_reject', decision: 'approve',
    }, exec()),
    error => error.code === 'E_APPROVAL_UNAVAILABLE')
})

test('attention_decide handles approval-intent questions and validates kinds', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const handle = bridge.openQuestion({
    interactionId: 'int_q_intent', sessionId: 's_worker', callId: 'c1',
    questions: [{ id: 'q1', intent: { kind: 'approval', approve: '允许', reject: '拒绝' } }],
  })
  handle.decide.then(() => handle.complete({ completed: true }))
  fake.control.state.attention.set('att_intent', {
    attentionId: 'att_intent',
    kind: 'ASK_QUESTION',
    state: 'OPEN',
    title: '允许执行吗？',
    refs: { sessionId: 's_worker' },
    payload: {
      interactionId: 'int_q_intent',
      questions: [{ id: 'q1', intent: { kind: 'approval', approve: '允许', reject: '拒绝' } }],
    },
  })
  const result = await tool(fake.tools, 'attention_decide').execute({
    attentionId: 'att_intent', decision: 'approve',
  }, exec())
  assert.equal(result.routed, true)
  assert.deepEqual(await handle.decide, { kind: 'decision', outcome: 'allowed-once' })

  fake.control.state.attention.set('att_not_approval', {
    attentionId: 'att_not_approval',
    kind: 'ASK_QUESTION',
    state: 'OPEN',
    refs: { sessionId: 's_worker' },
    payload: { interactionId: 'int_q_plain', questions: [] },
  })
  await assert.rejects(
    tool(fake.tools, 'attention_decide').execute({
      attentionId: 'att_not_approval', decision: 'approve',
    }, exec()),
    error => error.code === 'E_ATTENTION_NOT_APPROVAL')

  await assert.rejects(
    tool(fake.tools, 'attention_decide').execute({
      attentionId: 'att_not_approval', decision: 'maybe',
    }, exec()),
    error => error.code === 'E_BAD_ARGS')
})


test('attention_answer validates answer shapes before contacting Control', async () => {
  const fake = await configured()
  for (const answers of ['nope', [], [{ selected: ['A'] }], [{ id: 'q1', selected: 'A' }]]) {
    await assert.rejects(
      tool(fake.tools, 'attention_answer').execute({ attentionId: 'att_x', answers }, exec()),
      error => error.code === 'E_BAD_ARGS')
  }
  assert.equal(fake.control.requests.length, 0)
})

test('attention_decide records a denied audit without touching the bridge when confirmation fails', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const handle = bridge.openApproval({
    interactionId: 'int_a_unconfirmed', sessionId: 's_worker', toolName: 'bash',
  })
  fake.control.state.attention.set('att_unconfirmed', {
    attentionId: 'att_unconfirmed',
    kind: 'TOOL_APPROVAL',
    state: 'OPEN',
    refs: { sessionId: 's_worker' },
    payload: { interactionId: 'int_a_unconfirmed', tool: 'approval' },
  })
  fake.approvalResult.value = 'rejected'
  await assert.rejects(
    tool(fake.tools, 'attention_decide').execute({
      attentionId: 'att_unconfirmed', decision: 'approve',
    }, exec()),
    error => error.code === 'E_NOT_CONFIRMED')
  const events = fake.control.requests.filter(candidate =>
    candidate.method === 'POST' && candidate.path === '/moss/web/events')
  assert.equal(events.length, 1)
  assert.equal(events[0].body.type, 'ATTENTION_ROUTE_DENIED')
  assert.match(events[0].body.eventId, /^evt_attention_deny_att_unconfirmed_/)
  assert.deepEqual(events[0].body.payload, {
    source: 'MAIN',
    actorSessionId: 's_main',
    attentionId: 'att_unconfirmed',
    interactionId: 'int_a_unconfirmed',
    targetSessionId: 's_worker',
    route: 'approval',
    requestedDecision: 'approve',
    outcome: 'rejected',
    reason: 'not-confirmed',
  })
  // 未被路由：外部仍可正常 resolve（证明 confirm 失败时没有消耗桥条目）。
  const resolution = bridge.resolve('int_a_unconfirmed', {
    kind: 'decision', outcome: 'allowed-once',
  })
  handle.complete({ completed: true })
  assert.deepEqual(await resolution, { accepted: true, completed: true })
})

test('bridge keeps concurrent interactions isolated', async () => {
  const fake = await configured()
  const bridge = fake.ctx.get('mossPendingInteractions')
  const q1 = bridge.openQuestion({ interactionId: 'int_q_a', sessionId: 's_a' })
  const q2 = bridge.openQuestion({ interactionId: 'int_q_b', sessionId: 's_b' })
  const claimedB = bridge.claimQuestion('s_b')
  assert.equal(claimedB.interactionId, 'int_q_b')
  assert.equal(bridge.claimQuestion('s_b'), undefined)
  const claimedA = bridge.claimQuestion('s_a')
  assert.equal(claimedA.interactionId, 'int_q_a')
  const resolveA = bridge.resolve('int_q_a', {
    kind: 'answer', answer: { answers: [{ id: 'a' }] },
  })
  claimedA.complete({ completed: true })
  await resolveA
  assert.equal(q1.interactionId, 'int_q_a')
  assert.equal(q2.interactionId, 'int_q_b')
  // B 仍在等待：claim 的 promise 未因 A 的 resolve 结束。
  let settled = false
  claimedB.decide.then(() => { settled = true })
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(settled, false)
  const resolveB = bridge.resolve('int_q_b', {
    kind: 'answer', answer: { answers: [{ id: 'b' }] },
  })
  claimedB.complete({ completed: true })
  assert.deepEqual(await resolveB, { accepted: true, completed: true })
  assert.deepEqual(await claimedB.decide, {
    kind: 'answer', answer: { answers: [{ id: 'b' }] },
  })
})
