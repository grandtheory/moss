import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, inject, name } from '../src/moss-agent-tools.mjs'

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl(children = []) {
  const requests = []
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      requests.push({
        method: request.method,
        path: request.url,
        authorization: request.headers.authorization,
        body: body === '' ? undefined : JSON.parse(body),
      })
      response.setHeader('Content-Type', 'application/json')
      const match = /^\/moss\/web\/session\/([^/]+)\/children$/.exec(request.url)
      if (match !== null) {
        response.end(JSON.stringify({ children }))
        return
      }
      response.end('{"accepted":true}')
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
  const tools = []
  const spawned = []
  const sent = []
  const prompted = []
  const live = new Set()
  const services = new Map()
  const ctx = {
    provide(serviceName, value) { services.set(serviceName, value) },
    get(serviceName) { return services.get(serviceName) },
    logger: { info() {}, warn() {}, debug() {}, error() {} },
    tools: {
      register(tool) {
        tools.push(tool)
        return () => {}
      },
    },
    agents: {
      get(id) { return live.has(id) ? { id } : undefined },
    },
    workingDirectory: { get: () => '/ws/tasks/t_1' },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  services.set('sessionController', {
    async prompt(request, signal) {
      prompted.push({ request, signal })
      return { accepted: true }
    },
  })
  return { ctx, tools, spawned, sent, prompted, live, services }
}

function attachSubagents(fake, {
  root, descendants = [], sendFails, spawnFails, rootFails, catalogFails, interruptFails,
} = {}) {
  fake.rootCalls = []
  fake.interrupts = []
  fake.ctx.subagents = {
    rootOf(agent) {
      fake.rootCalls.push(agent)
      if (rootFails !== undefined) throw rootFails
      return root ?? { id: agent.session.id }
    },
    async listDescendants(_rootId, signal) {
      fake.lastSignal = signal
      if (catalogFails !== undefined) throw catalogFails
      return descendants
    },
    async startActivation(spec) {
      if (spawnFails !== undefined) throw spawnFails
      fake.spawned.push(spec)
      return { childId: spec.childId, name: spec.name }
    },
    async sendMessage(sender, targetId, content, options) {
      if (sendFails !== undefined) throw sendFails
      fake.sent.push({ sender, targetId, content, options })
      return 'msg_1'
    },
    interrupt(targetId, options) {
      if (interruptFails !== undefined) throw interruptFails
      fake.interrupts.push({ targetId, options })
      return { accepted: true }
    },
  }
}

async function configured({
  children = [], descendants = [], root, spawnFails, rootFails, catalogFails,
  interruptFails,
} = {}) {
  const control = await fakeControl(children)
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  const fake = fakeContext()
  attachSubagents(fake, {
    root, descendants, spawnFails, rootFails, catalogFails, interruptFails,
  })
  apply(fake.ctx)
  return { control, ...fake }
}

function tool(tools, toolName) {
  const found = tools.find(candidate => candidate.name === toolName)
  assert.ok(found, `missing tool ${toolName}`)
  return found
}

function exec({ sessionId = 's_main', header = {} } = {}) {
  return {
    agent: { session: { id: sessionId, header } },
    callId: 'call-1',
    signal: new AbortController().signal,
  }
}

const LEDGER_CHILD = {
  sessionId: 's_worker', role: 'WORKER', taskId: 't_1', parentSessionId: 's_main',
  subagentLabel: '定价收集', status: 'ACTIVE', lastActiveAt: '2026-12-12T00:00:00Z',
  taskTitle: '竞品分析', archived: false,
}

const SUBAGENT_ROW = {
  kind: 'child', id: 's_subagent', name: 'reader', parentId: 's_main', depth: 1,
  activity: 'running', hasChildren: false,
}

test('registers the subagent tools', async () => {
  const { tools } = await configured()
  assert.equal(name, 'moss-agent-tools')
  assert.deepEqual(inject, [
    'tools', 'subagents', 'workingDirectory',
  ])
  assert.deepEqual(tools.map(candidate => candidate.name).sort(),
    ['subagent_list', 'subagent_message', 'subagent_spawn', 'subagent_stop'])
})

test('subagent_spawn starts a moss-subagent child in the caller current directory', async () => {
  const fake = await configured()
  const result = await tool(fake.tools, 'subagent_spawn').execute({
    brief: '读三个文件并对比',
    name: 'reader',
    label: '对比',
  }, exec())

  assert.equal(fake.spawned.length, 1)
  const spec = fake.spawned[0]
  assert.equal(spec.provider, 'spawn')
  assert.equal(spec.agentPreset, 'moss-subagent')
  assert.equal(spec.maxDepth, 2)
  assert.equal(spec.delivery, 'parent')
  assert.equal(spec.cwd, '/ws/tasks/t_1')
  assert.equal(spec.name, 'reader')
  assert.equal(spec.label, '对比')
  assert.deepEqual(spec.prompt, [{ type: 'text', text: '读三个文件并对比' }])
  assert.equal(spec.parent.session.id, 's_main')
  assert.equal(result.kind, 'activation')
  assert.equal(typeof result.sessionId, 'string')
  assert.equal(result.name, 'reader')
  assert.equal(result.label, '对比')
})

test('subagent_spawn rejects subagents, deep sessions and empty briefs', async () => {
  const fake = await configured()

  await assert.rejects(
    tool(fake.tools, 'subagent_spawn').execute(
      { brief: 'x' }, exec({ header: { agentPreset: 'moss-subagent' } })),
    error => error.code === 'E_SUBAGENT_LEAF')

  await assert.rejects(
    tool(fake.tools, 'subagent_spawn').execute(
      { brief: 'x' }, exec({ header: { delegationDepth: 2 } })),
    error => error.code === 'E_SUBAGENT_LEAF')

  await assert.rejects(
    tool(fake.tools, 'subagent_spawn').execute({ brief: '   ' }, exec()),
    error => error.code === 'E_BAD_ARGS')

  await assert.rejects(
    tool(fake.tools, 'subagent_spawn').execute(
      { brief: 'x', name: 'Bad Name' }, exec()),
    error => error.code === 'E_BAD_NAME')
  assert.equal(fake.spawned.length, 0)
})

test('subagent_list returns only direct subagents', async () => {
  const fake = await configured({
    children: [
      LEDGER_CHILD,
      { ...LEDGER_CHILD, sessionId: 's_other', parentSessionId: 's_other_parent' },
      { ...LEDGER_CHILD, sessionId: 's_grandchild', parentSessionId: 's_worker' },
    ],
    descendants: [
      SUBAGENT_ROW,
      { ...SUBAGENT_ROW, id: 's_grandsubagent', parentId: 's_subagent', depth: 2 },
      { ...SUBAGENT_ROW, id: 's_sibling', parentId: 's_other', depth: 1 },
      { kind: 'diagnostic', id: 's_broken', parentId: 's_main', depth: 1, reason: 'corrupt' },
    ],
    root: { id: 's_main' },
  })
  fake.live.add('s_worker')

  const context = exec()
  const result = await tool(fake.tools, 'subagent_list').execute({}, context)
  assert.equal(fake.rootCalls[0], context.agent)
  assert.equal(result.agents.length, 1)
  const subagent = result.agents[0]
  assert.equal(subagent.id, 's_subagent')
  assert.equal(subagent.name, 'reader')
  assert.equal(subagent.depth, 1)
  assert.equal(subagent.activity, 'running')
  assert.equal(subagent.kind, undefined)
  assert.equal(subagent.taskId, undefined)
  assert.equal(subagent.live, undefined)
  assert.equal(subagent.lastActiveAt, undefined)
  const schema = tool(fake.tools, 'subagent_list').output.schema
  assert.equal(schema.properties.agents.items.properties.activity.type, 'string')

  // 项目会话不再出现在列表里，但 list 仍读 ledger 做旧 worker 去重。
  assert.equal(fake.control.requests.length, 1)
  assert.equal(fake.control.requests[0].path, '/moss/web/session/s_main/children')
})

test('subagent_list from a subagent is refused', async () => {
  const fake = await configured()
  await assert.rejects(
    tool(fake.tools, 'subagent_list').execute(
      {}, exec({ header: { agentPreset: 'moss-subagent' } })),
    error => error.code === 'E_SUBAGENT_LEAF')
  await assert.rejects(
    tool(fake.tools, 'subagent_list').execute(
      {}, exec({ header: { origin: 'subagent' } })),
    error => error.code === 'E_SUBAGENT_LEAF')
})

test('subagent_message refuses project children and points to session_continue', async () => {
  const fake = await configured({ children: [LEDGER_CHILD] })
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute({
      agent: 's_worker', message: '把结论整理进 files/',
    }, exec()),
    error => error.code === 'E_USE_SESSION_CONTINUE')

  assert.equal(fake.prompted.length, 0)
  assert.equal(fake.sent.length, 0)
})

test('subagent_message routes subagents through the subagent channel', async () => {
  const fake = await configured({ descendants: [SUBAGENT_ROW] })
  const result = await tool(fake.tools, 'subagent_message').execute({
    agent: 'reader', message: '只看 README',
  }, exec())

  assert.equal(fake.sent.length, 1)
  assert.equal(fake.sent[0].targetId, 's_subagent')
  assert.deepEqual(fake.sent[0].content, [{ type: 'text', text: '只看 README' }])
  assert.ok(fake.sent[0].options.signal instanceof AbortSignal)
  assert.equal(result.messageId, 'msg_1')
  assert.equal(fake.prompted.length, 0)
})

test('subagent_message rejects non-direct targets', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    descendants: [
      { ...SUBAGENT_ROW, id: 's_grandsubagent', parentId: 's_subagent', depth: 2 },
    ],
  })
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute(
      { agent: 's_grandsubagent', message: 'x' }, exec()),
    error => error.code === 'E_NOT_DIRECT_CHILD')
  assert.equal(fake.sent.length, 0)
  assert.equal(fake.prompted.length, 0)
})

test('subagent_message routes by subagent id', async () => {
  const fake = await configured({ descendants: [SUBAGENT_ROW] })
  const result = await tool(fake.tools, 'subagent_message').execute({
    agent: 's_subagent', message: '按 id 投递',
  }, exec())

  assert.equal(fake.sent.length, 1)
  assert.equal(fake.sent[0].targetId, 's_subagent')
  assert.equal(result.messageId, 'msg_1')
})

test('subagent_message from a subagent is refused', async () => {
  const fake = await configured({ descendants: [SUBAGENT_ROW] })
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute(
      { agent: 'reader', message: 'x' },
      exec({ header: { agentPreset: 'moss-subagent' } })),
    error => error.code === 'E_SUBAGENT_LEAF')
  assert.equal(fake.sent.length, 0)
})

test('subagent_message rejects an unknown id', async () => {
  const fake = await configured({ descendants: [SUBAGENT_ROW] })
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute(
      { agent: 's_missing', message: 'x' }, exec()),
    error => error.code === 'E_NOT_DIRECT_CHILD')
  assert.equal(fake.sent.length, 0)
})

test('a legacy catalog row is not listed or messaged as a subagent', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    descendants: [{ ...SUBAGENT_ROW, id: 's_worker', name: 'pricing', parentId: 's_main' }],
  })
  const context = exec()
  const result = await tool(fake.tools, 'subagent_list').execute({}, context)
  assert.equal(result.agents.length, 0)

  // 按 name 也只能落到 project 语义，不能走 sendMessage 重新激活旧 worker。
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute({ agent: 'pricing', message: 'x' }, context),
    error => error.code === 'E_USE_SESSION_CONTINUE')
  assert.equal(fake.sent.length, 0)
  assert.equal(fake.prompted.length, 0)
})

test('a catalog failure is reported, not treated as an empty child list', async () => {
  const fake = await configured({ rootFails: new Error('catalog offline') })
  await assert.rejects(
    tool(fake.tools, 'subagent_list').execute({}, exec()),
    error => error.code === 'E_CATALOG_UNAVAILABLE')

  const fake2 = await configured({ catalogFails: new Error('catalog offline') })
  await assert.rejects(
    tool(fake2.tools, 'subagent_message').execute(
      { agent: 's_missing', message: 'x' }, exec()),
    error => error.code === 'E_CATALOG_UNAVAILABLE')
})

test('subagent_spawn maps upstream errors to stable Moss codes', async () => {
  const cases = [
    [{ code: 'DUPLICATE_AGENT_NAME', message: 'agent name "reader" is already used' }, 'E_NAME_TAKEN'],
    [{ code: 'ACTIVATION_LIMIT_REACHED', message: 'subagent limit reached (active child limit: 8)' }, 'E_CAPACITY'],
    [{ code: 'DEPTH_EXCEEDED', message: 'subagent depth 3 exceeds maxDepth 2' }, 'E_DEPTH'],
    [{ code: 'agent-preset/not-found', message: 'preset moss-subagent not found' }, 'E_SUBAGENT_PRESET'],
  ]
  for (const [fields, expected] of cases) {
    const error = Object.assign(new Error(fields.message), { code: fields.code })
    const fake = await configured({ spawnFails: error })
    await assert.rejects(
      tool(fake.tools, 'subagent_spawn').execute({ brief: 'x' }, exec()),
      candidate => candidate.code === expected,
      `${fields.code} should map to ${expected}`)
  }
})

test('subagent_spawn falls back to the session cwd when workingDirectory is unavailable', async () => {
  const fake = await configured()
  fake.ctx.workingDirectory = undefined
  await tool(fake.tools, 'subagent_spawn').execute({ brief: 'x' }, exec({
    header: { cwd: '/ws/tasks/t_1' },
  }))
  assert.equal(fake.spawned[0].cwd, '/ws/tasks/t_1')
})

test('a project child by id is refused without reading the subagent catalog', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    rootFails: new Error('catalog offline'),
  })
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute(
      { agent: 's_worker', message: 'x' }, exec()),
    error => error.code === 'E_USE_SESSION_CONTINUE')
  assert.equal(fake.prompted.length, 0)
})

test('a name lookup still fails honestly when the catalog is down', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    rootFails: new Error('catalog offline'),
  })
  await assert.rejects(
    tool(fake.tools, 'subagent_message').execute(
      { agent: 'reader', message: 'x' }, exec()),
    error => error.code === 'E_CATALOG_UNAVAILABLE')
  assert.equal(fake.prompted.length, 0)
})


test('subagent_stop interrupts only a direct child and refuses others', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    descendants: [
      SUBAGENT_ROW,
      {
        kind: 'child', id: 's_grand', name: 'grand', parentId: 's_subagent',
        depth: 2, activity: 'running', hasChildren: false,
      },
    ],
  })
  const byName = await tool(fake.tools, 'subagent_stop').execute(
    { agent: 'reader' }, exec())
  assert.deepEqual(byName, { agent: 's_subagent', accepted: true })
  assert.deepEqual(fake.interrupts, [{
    targetId: 's_subagent', options: { kind: 'ancestor', agent: exec().agent },
  }])

  for (const target of ['grand', 's_grand', 's_worker', 'missing']) {
    await assert.rejects(
      tool(fake.tools, 'subagent_stop').execute({ agent: target }, exec()),
      error => error.code === 'E_NOT_DIRECT_CHILD', target)
  }
  const child = await configured({ descendants: [SUBAGENT_ROW] })
  await assert.rejects(
    tool(child.tools, 'subagent_stop').execute({ agent: 'reader' },
      exec({ sessionId: 's_subagent', header: { origin: 'subagent' } })),
    error => error.code === 'E_SUBAGENT_LEAF')

  const failing = await configured({
    descendants: [SUBAGENT_ROW],
    interruptFails: new Error('interrupt failed'),
  })
  await assert.rejects(
    tool(failing.tools, 'subagent_stop').execute({ agent: 'reader' }, exec()),
    error => error.code === 'E_STOP_FAILED')
})
