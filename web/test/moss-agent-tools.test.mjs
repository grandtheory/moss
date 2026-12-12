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
  root, descendants = [], sendFails, spawnFails, rootFails, catalogFails,
} = {}) {
  fake.rootCalls = []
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
  }
}

async function configured({
  children = [], descendants = [], root, spawnFails, rootFails, catalogFails,
} = {}) {
  const control = await fakeControl(children)
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  const fake = fakeContext()
  attachSubagents(fake, { root, descendants, spawnFails, rootFails, catalogFails })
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

const HELPER_ROW = {
  kind: 'child', id: 's_helper', name: 'reader', parentId: 's_main', depth: 1,
  activity: 'running', hasChildren: false,
}

test('registers the agent tools', async () => {
  const { tools } = await configured()
  assert.equal(name, 'moss-agent-tools')
  assert.deepEqual(inject, [
    'tools', 'subagents', 'agents', 'workingDirectory', 'sessionController',
  ])
  assert.deepEqual(tools.map(candidate => candidate.name).sort(),
    ['agent_spawn', 'list_my_agents', 'message_agent'])
})

test('agent_spawn starts a moss-helper child in the caller current directory', async () => {
  const fake = await configured()
  const result = await tool(fake.tools, 'agent_spawn').execute({
    brief: '读三个文件并对比',
    name: 'reader',
    label: '对比',
  }, exec())

  assert.equal(fake.spawned.length, 1)
  const spec = fake.spawned[0]
  assert.equal(spec.provider, 'spawn')
  assert.equal(spec.agentPreset, 'moss-helper')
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

test('agent_spawn rejects helpers, deep sessions and empty briefs', async () => {
  const fake = await configured()

  await assert.rejects(
    tool(fake.tools, 'agent_spawn').execute(
      { brief: 'x' }, exec({ header: { agentPreset: 'moss-helper' } })),
    error => error.code === 'E_HELPER_LEAF')

  await assert.rejects(
    tool(fake.tools, 'agent_spawn').execute(
      { brief: 'x' }, exec({ header: { delegationDepth: 2 } })),
    error => error.code === 'E_HELPER_LEAF')

  await assert.rejects(
    tool(fake.tools, 'agent_spawn').execute({ brief: '   ' }, exec()),
    error => error.code === 'E_BAD_ARGS')

  await assert.rejects(
    tool(fake.tools, 'agent_spawn').execute(
      { brief: 'x', name: 'Bad Name' }, exec()),
    error => error.code === 'E_BAD_NAME')
  assert.equal(fake.spawned.length, 0)
})

test('list_my_agents merges ledger children and direct helpers only', async () => {
  const fake = await configured({
    children: [
      LEDGER_CHILD,
      { ...LEDGER_CHILD, sessionId: 's_other', parentSessionId: 's_other_parent' },
      { ...LEDGER_CHILD, sessionId: 's_grandchild', parentSessionId: 's_worker' },
    ],
    descendants: [
      HELPER_ROW,
      { ...HELPER_ROW, id: 's_grandhelper', parentId: 's_helper', depth: 2 },
      { ...HELPER_ROW, id: 's_sibling', parentId: 's_other', depth: 1 },
      { kind: 'diagnostic', id: 's_broken', parentId: 's_main', depth: 1, reason: 'corrupt' },
    ],
    root: { id: 's_main' },
  })
  fake.live.add('s_worker')

  const context = exec()
  const result = await tool(fake.tools, 'list_my_agents').execute({}, context)
  assert.equal(fake.rootCalls[0], context.agent)
  assert.equal(result.agents.length, 2)
  const project = result.agents.find(agent => agent.kind === 'project')
  assert.equal(project.id, 's_worker')
  assert.equal(project.label, '定价收集')
  assert.equal(project.taskId, 't_1')
  assert.equal(project.live, true)
  const helper = result.agents.find(agent => agent.kind === 'helper')
  assert.equal(helper.id, 's_helper')
  assert.equal(helper.name, 'reader')
  assert.equal(helper.depth, 1)
  assert.equal(helper.activity, 'running')

  assert.equal(fake.control.requests.length, 1)
  assert.equal(fake.control.requests[0].path, '/moss/web/session/s_main/children')
})

test('list_my_agents from a helper is refused', async () => {
  const fake = await configured()
  await assert.rejects(
    tool(fake.tools, 'list_my_agents').execute(
      {}, exec({ header: { agentPreset: 'moss-helper' } })),
    error => error.code === 'E_HELPER_LEAF')
})

test('message_agent routes project children through sessionController.prompt', async () => {
  const fake = await configured({ children: [LEDGER_CHILD] })
  const result = await tool(fake.tools, 'message_agent').execute({
    agent: 's_worker', message: '把结论整理进 files/',
  }, exec())

  assert.equal(fake.prompted.length, 1)
  assert.equal(fake.prompted[0].request.sessionId, 's_worker')
  assert.equal(typeof fake.prompted[0].request.requestId, 'string')
  assert.equal(fake.prompted[0].request.mode, 'queue')
  assert.deepEqual(fake.prompted[0].request.content,
    [{ type: 'text', text: '【来自父会话】\n\n把结论整理进 files/' }])
  assert.equal(result.messageId, fake.prompted[0].request.requestId)
  assert.equal(fake.sent.length, 0)
})

test('message_agent maps legacy subagent ownership to E_LEGACY_SUBAGENT', async () => {
  const fake = await configured({ children: [LEDGER_CHILD] })
  fake.services.get('sessionController').prompt = async () => {
    throw new Error('session "s_worker" is owned by subagent routing')
  }
  await assert.rejects(
    tool(fake.tools, 'message_agent').execute(
      { agent: 's_worker', message: 'x' }, exec()),
    error => error.code === 'E_LEGACY_SUBAGENT')
})

test('message_agent routes helpers through the subagent channel', async () => {
  const fake = await configured({ descendants: [HELPER_ROW] })
  const result = await tool(fake.tools, 'message_agent').execute({
    agent: 'reader', message: '只看 README',
  }, exec())

  assert.equal(fake.sent.length, 1)
  assert.equal(fake.sent[0].targetId, 's_helper')
  assert.deepEqual(fake.sent[0].content, [{ type: 'text', text: '只看 README' }])
  assert.ok(fake.sent[0].options.signal instanceof AbortSignal)
  assert.equal(result.messageId, 'msg_1')
  assert.equal(fake.prompted.length, 0)
})

test('message_agent rejects non-direct targets', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    descendants: [
      { ...HELPER_ROW, id: 's_grandhelper', parentId: 's_helper', depth: 2 },
    ],
  })
  await assert.rejects(
    tool(fake.tools, 'message_agent').execute(
      { agent: 's_grandhelper', message: 'x' }, exec()),
    error => error.code === 'E_NOT_DIRECT_CHILD')
  assert.equal(fake.sent.length, 0)
  assert.equal(fake.prompted.length, 0)
})

test('a duplicate catalog row is merged into its ledger child', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    descendants: [{ ...HELPER_ROW, id: 's_worker', name: 'pricing', parentId: 's_main' }],
  })
  const context = exec()
  const result = await tool(fake.tools, 'list_my_agents').execute({}, context)
  assert.equal(result.agents.length, 1)
  assert.equal(result.agents[0].kind, 'project')
  assert.equal(result.agents[0].name, 'pricing')

  // 旧 worker：按 id 或 name 都走 project 语义，映射成 E_LEGACY_SUBAGENT。
  fake.services.get('sessionController').prompt = async () => {
    throw new Error('session "s_worker" is owned by subagent routing')
  }
  await assert.rejects(
    tool(fake.tools, 'message_agent').execute(
      { agent: 'pricing', message: 'x' }, exec()),
    error => error.code === 'E_LEGACY_SUBAGENT')
  assert.equal(fake.sent.length, 0)
})

test('a catalog failure is reported, not treated as an empty child list', async () => {
  const fake = await configured({ rootFails: new Error('catalog offline') })
  await assert.rejects(
    tool(fake.tools, 'list_my_agents').execute({}, exec()),
    error => error.code === 'E_CATALOG_UNAVAILABLE')

  const fake2 = await configured({ catalogFails: new Error('catalog offline') })
  await assert.rejects(
    tool(fake2.tools, 'message_agent').execute(
      { agent: 's_missing', message: 'x' }, exec()),
    error => error.code === 'E_CATALOG_UNAVAILABLE')
})

test('agent_spawn maps upstream errors to stable Moss codes', async () => {
  const cases = [
    [{ code: 'DUPLICATE_AGENT_NAME', message: 'agent name "reader" is already used' }, 'E_NAME_TAKEN'],
    [{ code: 'ACTIVATION_LIMIT_REACHED', message: 'subagent limit reached (active child limit: 8)' }, 'E_CAPACITY'],
    [{ code: 'DEPTH_EXCEEDED', message: 'subagent depth 3 exceeds maxDepth 2' }, 'E_DEPTH'],
    [{ code: 'agent-preset/not-found', message: 'preset moss-helper not found' }, 'E_HELPER_PRESET'],
  ]
  for (const [fields, expected] of cases) {
    const error = Object.assign(new Error(fields.message), { code: fields.code })
    const fake = await configured({ spawnFails: error })
    await assert.rejects(
      tool(fake.tools, 'agent_spawn').execute({ brief: 'x' }, exec()),
      candidate => candidate.code === expected,
      `${fields.code} should map to ${expected}`)
  }
})

test('agent_spawn falls back to the session cwd when workingDirectory is unavailable', async () => {
  const fake = await configured()
  fake.ctx.workingDirectory = undefined
  await tool(fake.tools, 'agent_spawn').execute({ brief: 'x' }, exec({
    header: { cwd: '/ws/tasks/t_1' },
  }))
  assert.equal(fake.spawned[0].cwd, '/ws/tasks/t_1')
})

test('a project child by id does not depend on the subagent catalog', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    rootFails: new Error('catalog offline'),
  })
  const result = await tool(fake.tools, 'message_agent').execute(
    { agent: 's_worker', message: 'x' }, exec())
  assert.equal(fake.prompted.length, 1)
  assert.equal(result.messageId, fake.prompted[0].request.requestId)
})

test('a name lookup still fails honestly when the catalog is down', async () => {
  const fake = await configured({
    children: [LEDGER_CHILD],
    rootFails: new Error('catalog offline'),
  })
  await assert.rejects(
    tool(fake.tools, 'message_agent').execute(
      { agent: 'reader', message: 'x' }, exec()),
    error => error.code === 'E_CATALOG_UNAVAILABLE')
  assert.equal(fake.prompted.length, 0)
})
