import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'

import { apply, inject, name } from '../src/moss-role-tools.mjs'

const MAIN_ONLY = [
  'task_create', 'task_update', 'session_spawn', 'node_list', 'task_list', 'task_get',
  'session_overview', 'session_detail', 'session_dispatch', 'session_continue', 'session_stop',
  'attention_list', 'attention_answer', 'attention_decide',
  'create_goal', 'get_goal', 'update_goal', 'present',
]
const MOSS_AGENT = ['subagent_spawn', 'subagent_list', 'subagent_message', 'subagent_stop']
const REMOVED = [
  'team_task_create', 'team_task_get', 'team_task_update', 'team_task_list',
  'workflow', 'plugin_manager', 'subagent', 'subagent_fork', 'result_get',
  'list_agents', 'send_message',
]
const COMMON = [
  'bash', 'read', 'write', 'edit', 'glob', 'grep', 'ask_user_question',
  'todo_write', 'job_list', 'skill', 'web_fetch', 'wait_agent',
  ...MOSS_AGENT,
]
const ALL = [...MAIN_ONLY, 'result_submit', ...REMOVED, ...COMMON, 'visualize'].filter(
  (tool, index, list) => list.indexOf(tool) === index)

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_WORKSPACE_PATH
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

async function roleControl(roles) {
  const requests = []
  const server = createServer((request, response) => {
    requests.push(request.url)
    const match = /^\/moss\/web\/session\/([^/]+)\/role$/.exec(request.url)
    const sessionId = match === null ? undefined : decodeURIComponent(match[1])
    const role = sessionId === undefined ? undefined : roles[sessionId]
    response.setHeader('Content-Type', 'application/json')
    if (role === undefined) {
      response.writeHead(404)
      response.end('{"error":"E_SESSION_NOT_FOUND"}')
      return
    }
    response.end(JSON.stringify({
      sessionId,
      role,
      taskId: role === 'WORKER' ? 't_1' : null,
    }))
  })
  servers.push(server)
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  process.env.MOSS_WEB_CONTROL_URL = `http://127.0.0.1:${server.address().port}`
  process.env.MOSS_WEB_CONTROL_TOKEN = 'role-token'
  return { requests }
}

function fakeAgent({
  sessionId = 's_1', origin, cwd, seeded = false, preset, depth, names = ALL,
  restrictThrows = false, viewThrows = false, schemasThrows = false,
  getAllThrows = false,
}) {
  const state = {
    names,
    restrictCalls: [],
    restrictDisposals: 0,
    contextCalls: [],
    contextDisposals: 0,
    restrictThrows,
  }
  const header = {}
  if (origin !== undefined) header.origin = origin
  if (cwd !== undefined) header.cwd = cwd
  if (seeded) header.isSeeded = true
  if (preset !== undefined) header.agentPreset = preset
  if (depth !== undefined) header.delegationDepth = depth
  const agent = {
    session: { id: sessionId, header },
    ctx: {
      tools: {
        getAll() {
          if (getAllThrows) throw new Error('getAll unavailable')
          return state.names.map(tool => ({ name: tool }))
        },
        view() {
          if (viewThrows) throw new Error('view unavailable')
          return { restrictableNames: new Set(state.names) }
        },
        schemas() {
          if (schemasThrows) throw new Error('schemas unavailable')
          return state.names.map(tool => ({ name: tool }))
        },
        restrict(filter) {
          if (state.restrictThrows) throw new Error('restrict unavailable')
          state.restrictCalls.push(filter)
          return () => { state.restrictDisposals++ }
        },
      },
      systemPrompt: {
        getContextOrder: () => 220,
        context(section) {
          state.contextCalls.push(section)
          return () => { state.contextDisposals++ }
        },
      },
    },
  }
  return { agent, state }
}

function fakeContext({ names = ALL, schemasThrow = false } = {}) {
  const handlers = new Map()
  let disposer
  const state = {
    names,
    logs: [],
    effects: [],
  }
  const ctx = {
    logger: {
      info: message => state.logs.push(['info', message]),
      warn: message => state.logs.push(['warn', message]),
      debug: message => state.logs.push(['debug', message]),
      error: message => state.logs.push(['error', message]),
    },
    tools: {
      schemas() {
        if (schemasThrow) throw new Error('schemas unavailable')
        return state.names.map(tool => ({ name: tool }))
      },
    },
    agents: { list: () => [] },
    provide(name, service) {
      state.provided ??= {}
      state.provided[name] = service
    },
    on(event, handler) { handlers.set(event, handler) },
    effect(factory) {
      disposer = factory()
      state.effects.push(disposer)
      return disposer
    },
  }
  return { ctx, state, handlers, dispose: () => disposer?.() }
}

async function preStep(handlers, agent) {
  const handler = handlers.get('agent/pre-step')
  assert.ok(handler, 'pre-step handler registered')
  return handler({ agent }, async () => ({ kind: 'enter' }))
}

test('registers as a Moss plugin with tools and agents', () => {
  assert.equal(name, 'moss-role-tools')
  assert.deepEqual(inject, ['tools', 'agents'])
})

test('main session hides worker and removed tools, keeps management and schedule', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_main', cwd: '/ws' })

  fake.handlers.get('agent/created')({ agent })
  assert.equal(state.restrictCalls.length, 1)
  const mainDeny = state.restrictCalls[0].deny
  assert.deepEqual([...mainDeny].sort(), ['list_agents', 'plugin_manager',
    'result_get', 'result_submit', 'send_message', 'subagent', 'subagent_fork',
    'team_task_create', 'team_task_get', 'team_task_list', 'team_task_update',
    'workflow'].sort())
  assert.equal(state.contextCalls.length, 1)
  assert.equal(state.contextCalls[0].name, 'moss:main-workspace-paths')
  assert.equal(state.contextCalls[0].interpolate, false)
  assert.match(state.contextCalls[0].text, /\/ws\/tasks\/<taskId>\/files\//)
  assert.match(state.contextCalls[0].text, /项目会话也在这里工作/)
  assert.equal(state.contextCalls[0].text.includes('sessions/<name>'), false)
  for (const tool of COMMON.filter(entry => !entry.startsWith('schedule_'))) {
    assert.equal(mainDeny.includes(tool), false)
  }
  for (const tool of MAIN_ONLY) assert.equal(mainDeny.includes(tool), false)
  assert.equal(mainDeny.includes('wait_agent'), false)
  for (const tool of MOSS_AGENT) assert.equal(mainDeny.includes(tool), false)
  for (const tool of ['schedule_create', 'schedule_edit', 'schedule_list', 'schedule_view']) {
    assert.equal(mainDeny.includes(tool), false)
  }

  // 第二次 pre-step 复用角色，不重复请求/限制/上下文。
  const calls = state.restrictCalls.length
  assert.deepEqual(await preStep(fake.handlers, agent), { kind: 'enter' })
  assert.equal(state.restrictCalls.length, calls)
  assert.equal(state.contextCalls.length, 1)
  assert.equal(control.requests.length, 0) // cwd 已分类，不查 Control
})

test('subagent classification is unchanged at depth 2', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({
    sessionId: 's_subagent_2', origin: 'subagent', preset: 'moss-subagent', depth: 2,
    cwd: '/ws/tasks/t_1',
  })

  fake.handlers.get('agent/created')({ agent })
  assert.equal(state.restrictCalls.length, 1)
  const deny = state.restrictCalls[0].deny
  assert.equal(deny.length, 36)
  assert.equal(deny.includes('result_submit'), true)
  assert.equal(deny.includes('wait_agent'), true)
  assert.equal(deny.includes('session_spawn'), true)
  assert.equal(deny.includes('visualize'), true)
  assert.equal(deny.includes('bash'), false)
  assert.equal(state.contextCalls.length, 0)
  assert.equal(control.requests.length, 0)

  await preStep(fake.handlers, agent)
  assert.equal(control.requests.length, 0) // SUBAGENT 不查 Control，PENDING 会查
})

test('a DSH subagent session is a subagent without asking Control', async () => {
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_child', origin: 'subagent' })

  fake.handlers.get('agent/created')({ agent })
  const deny = state.restrictCalls.at(-1).deny
  assert.equal(state.restrictCalls.length, 1) // origin 直接分类，不经过 PENDING
  assert.equal(deny.length, 36)
  for (const tool of MAIN_ONLY) assert.equal(deny.includes(tool), true)
  for (const tool of REMOVED) assert.equal(deny.includes(tool), true)
  // preset 会重新挂载原始委派工具，profile 顶层的 disabled 管不到它们。
  for (const tool of ['subagent', 'subagent_fork']) {
    assert.equal(deny.includes(tool), true)
  }
  for (const tool of ['result_submit', 'wait_agent']) {
    assert.equal(deny.includes(tool), true)
  }
  for (const tool of ['bash', 'read', 'write', 'schedule_create']) {
    assert.equal(deny.includes(tool), false)
  }
  for (const tool of MOSS_AGENT) assert.equal(deny.includes(tool), true)
  assert.equal(state.contextCalls.length, 0)

  await preStep(fake.handlers, agent)
  assert.equal(control.requests.length, 0)
})

test('root worker under tasks/ is a worker without asking Control', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_root_worker', cwd: '/ws/tasks/t_1' })

  fake.handlers.get('agent/created')({ agent })
  const workerDeny = state.restrictCalls.at(-1).deny
  assert.equal(workerDeny.length, 29)
  for (const tool of MAIN_ONLY) assert.equal(workerDeny.includes(tool), true)
  assert.equal(workerDeny.includes('result_submit'), false)
  assert.equal(workerDeny.includes('wait_agent'), false)
  for (const tool of MOSS_AGENT) assert.equal(workerDeny.includes(tool), false)
  assert.equal(state.contextCalls.length, 0)
  assert.equal(control.requests.length, 0)
})

test('alpha.3 getAll restores the role face when schemas and view are gone', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({
    sessionId: 's_worker_alpha3', cwd: '/ws/tasks/t_1',
    viewThrows: true, schemasThrows: true,
  })

  fake.handlers.get('agent/created')({ agent })
  assert.equal(state.restrictCalls.length, 1)
  const deny = state.restrictCalls[0].deny
  assert.equal(deny.length, 29)
  assert.equal(deny.includes('subagent'), true)
  assert.equal(deny.includes('session_spawn'), true)
  assert.equal(deny.includes('result_submit'), false)
  assert.equal(control.requests.length, 0)
})

test('subagent sessions get only the working tool face', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({
    sessionId: 's_subagent', origin: 'subagent', preset: 'moss-subagent', depth: 1,
    cwd: '/ws/tasks/t_1',
  })

  fake.handlers.get('agent/created')({ agent })
  const deny = state.restrictCalls.at(-1).deny
  assert.equal(deny.length, 36)
  for (const tool of [...MAIN_ONLY, ...REMOVED, ...MOSS_AGENT,
    'result_submit', 'wait_agent', 'visualize']) {
    assert.equal(deny.includes(tool), true, `${tool} should be denied for a subagent`)
  }
  for (const tool of ['bash', 'read', 'read_image', 'write', 'edit', 'glob',
    'grep', 'web_fetch', 'web_search', 'skill', 'todo_write']) {
    assert.equal(deny.includes(tool), false, `${tool} should stay visible for a subagent`)
  }
  assert.equal(state.contextCalls.length, 0)
  assert.equal(control.requests.length, 0)

  await preStep(fake.handlers, agent)
  assert.equal(control.requests.length, 0)
})

test('unclassified root session waits for Control then replaces the pending restriction', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const roles = {}
  const control = await roleControl(roles)
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_root_worker' })

  fake.handlers.get('agent/created')({ agent })
  const pendingDeny = state.restrictCalls.at(-1).deny
  assert.equal(pendingDeny.length, 35)
  for (const toolName of ['subagent_spawn', 'subagent_list', 'subagent_message', 'subagent_stop', 'wait_agent']) {
    assert.equal(pendingDeny.includes(toolName), true,
      `${toolName} should be denied for a pending session`)
  }

  await preStep(fake.handlers, agent)
  assert.equal(state.restrictCalls.at(-1).deny.length, 35) // 404 → PENDING
  assert.equal(control.requests.length, 1)

  roles.s_root_worker = 'WORKER'
  await preStep(fake.handlers, agent)
  assert.equal(state.restrictCalls.at(-1).deny.length, 29)
  assert.equal(state.restrictDisposals, 1) // 先 lift PENDING 再应用 WORKER
  assert.equal(state.contextCalls.length, 0)

  await preStep(fake.handlers, agent)
  assert.equal(control.requests.length, 2)
})

test('filters names that are not registered yet and retries next step', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  await roleControl({ s_root_worker: 'WORKER' })
  const missing = ['session_spawn', 'plugin_manager']
  const fake = fakeContext({ names: ALL.filter(name => !missing.includes(name)) })
  apply(fake.ctx)
  const { agent, state } = fakeAgent({
    sessionId: 's_root_worker',
    cwd: '/ws/tasks/t_1',
    names: ALL.filter(name => !missing.includes(name)),
  })

  fake.handlers.get('agent/created')({ agent })
  assert.equal(state.restrictCalls.at(-1).deny.includes('session_spawn'), false)

  await preStep(fake.handlers, agent)
  assert.equal(state.restrictCalls.at(-1).deny.includes('plugin_manager'), false)

  // 工具注册补齐后，下一次 pre-step 应用完整列表。
  state.names = [...ALL]
  await preStep(fake.handlers, agent)
  const deny = state.restrictCalls.at(-1).deny
  assert.equal(deny.includes('session_spawn'), true)
  assert.equal(deny.includes('plugin_manager'), true)
  assert.equal(deny.includes('result_submit'), false) // worker 保留 result_submit
})

test('restrict/schemas failures never fail agent creation or the turn', async () => {
  const throwingSchemas = fakeContext()
  apply(throwingSchemas.ctx)
  const broken = fakeAgent({
    sessionId: 's_broken', viewThrows: true, schemasThrows: true,
  })
  assert.doesNotThrow(() => throwingSchemas.handlers.get('agent/created')({ agent: broken.agent }))
  assert.deepEqual(await preStep(throwingSchemas.handlers, broken.agent), { kind: 'enter' })

  const throwingRestrict = fakeContext()
  apply(throwingRestrict.ctx)
  const rejected = fakeAgent({ sessionId: 's_rejected', restrictThrows: true })
  assert.doesNotThrow(() =>
    throwingRestrict.handlers.get('agent/created')({ agent: rejected.agent }))
  assert.deepEqual(await preStep(throwingRestrict.handlers, rejected.agent), { kind: 'enter' })
  assert.ok(throwingRestrict.state.logs.some(([level]) => level === 'warn'))
})

test('uses the agent/preset restrictable set, not the global view', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const fake = fakeContext({ names: ['bash', 'read'] }) // 全局视图很少
  apply(fake.ctx)
  const { agent, state } = fakeAgent({
    sessionId: 's_worker', cwd: '/ws/tasks/t_1',
  })

  fake.handlers.get('agent/created')({ agent })
  const deny = state.restrictCalls.at(-1).deny
  assert.equal(deny.length, 29)
  // 这些是 preset-scoped 工具；只看全局 schemas 会漏掉它们。
  for (const tool of ['create_goal', 'present', 'list_agents', 'workflow',
    'plugin_manager', 'result_get']) {
    assert.equal(deny.includes(tool), true, `${tool} should be denied`)
  }
  assert.equal(deny.includes('result_submit'), false)
})

test('presets without the subagent tools still apply the full deny once', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const missing = ['subagent', 'subagent_fork']
  const names = ALL.filter(tool => !missing.includes(tool))
  const fake = fakeContext({ names })
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_worker', cwd: '/ws/tasks/t_1', names })

  fake.handlers.get('agent/created')({ agent })
  assert.equal(state.restrictCalls.length, 1)
  const deny = state.restrictCalls[0].deny
  assert.equal(deny.includes('subagent'), false)
  assert.equal(deny.includes('result_submit'), false)

  // 缺的是可选名，不把 applied 判成 false：之后不再重复 restrict。
  await preStep(fake.handlers, agent)
  await preStep(fake.handlers, agent)
  assert.equal(state.restrictCalls.length, 1)
  assert.equal(state.restrictDisposals, 0)
})

test('a seeded branch of a session_spawn worker is a worker even with parent cwd', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const control = await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  // session_spawn 子会话 header.cwd 是父会话 cwd；分支继承它且没有 origin。
  const { agent, state } = fakeAgent({
    sessionId: 's_worker_branch', cwd: '/ws', seeded: true,
  })

  fake.handlers.get('agent/created')({ agent })
  const deny = state.restrictCalls.at(-1).deny
  for (const tool of MAIN_ONLY) assert.equal(deny.includes(tool), true)
  assert.equal(deny.includes('result_submit'), false)
  assert.equal(state.contextCalls.length, 0)
  assert.equal(control.requests.length, 0)
})

test('a failing role change keeps the previous restriction (no fail-open)', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  await roleControl({ s_worker: 'WORKER' })
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_worker' }) // 无 cwd → PENDING

  fake.handlers.get('agent/created')({ agent })
  assert.equal(state.restrictCalls.length, 1) // PENDING
  state.restrictThrows = true

  await preStep(fake.handlers, agent)
  // 新限制失败时旧 PENDING 仍在，不出现「先摘旧、再装不上」的窗口。
  assert.equal(state.restrictCalls.length, 1)
  assert.equal(state.restrictDisposals, 0)
  assert.ok(fake.state.logs.some(([level]) => level === 'warn'))
})

test('agent disposal releases the restriction and the context', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_main', cwd: '/ws' })

  fake.handlers.get('agent/created')({ agent })
  await preStep(fake.handlers, agent)
  fake.handlers.get('agent/disposed')({ agent })

  assert.equal(state.restrictDisposals, 1)
  assert.equal(state.contextDisposals, 1)
})

test('plugin unload releases every agent restriction', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  await roleControl({})
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent, state } = fakeAgent({ sessionId: 's_main', cwd: '/ws' })

  fake.handlers.get('agent/created')({ agent })
  await preStep(fake.handlers, agent)
  for (const effect of fake.state.effects) effect?.()

  assert.equal(state.restrictDisposals, 1)
  assert.equal(state.contextDisposals, 1)
})

test('provides mossRole and classifies sessions without network', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const fake = fakeContext()
  apply(fake.ctx)
  const service = fake.state.provided?.mossRole
  assert.ok(service, 'mossRole provided')

  assert.equal(service.roleOfSession({ id: 's_main', header: { cwd: '/ws' } }), 'MAIN')
  assert.equal(service.roleOfSession({
    id: 's_worker', header: { cwd: '/ws/tasks/t_1' },
  }), 'WORKER')
  assert.equal(service.roleOfSession({
    id: 's_seeded', header: { isSeeded: true },
  }), 'WORKER')
  assert.equal(service.roleOfSession({
    id: 's_sub', header: { origin: 'subagent' },
  }), 'SUBAGENT')
  assert.equal(service.roleOfSession({
    id: 's_preset', header: { agentPreset: 'moss-subagent' },
  }), 'SUBAGENT')
  assert.equal(service.roleOfSession({ id: 's_pending', header: {} }), undefined)
})

test('mossRole caches the adopted role and clears it on disposal', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent } = fakeAgent({ sessionId: 's_cached', cwd: '/ws' })

  fake.handlers.get('agent/created')({ agent })
  const service = fake.state.provided.mossRole
  assert.equal(service.roleOfSession({ id: 's_cached', header: {} }), 'MAIN')

  fake.handlers.get('agent/disposed')({ agent })
  assert.equal(service.roleOfSession({ id: 's_cached', header: {} }), undefined)
})

test('a disposed old agent does not delete a newer agent role cache', async () => {
  process.env.MOSS_WORKSPACE_PATH = '/ws'
  const fake = fakeContext()
  apply(fake.ctx)
  const { agent: oldAgent } = fakeAgent({ sessionId: 's_same', cwd: '/ws' })
  const { agent: newAgent } = fakeAgent({
    sessionId: 's_same', cwd: '/ws/tasks/t_1',
  })

  fake.handlers.get('agent/created')({ agent: oldAgent })
  fake.handlers.get('agent/created')({ agent: newAgent })
  const service = fake.state.provided.mossRole
  assert.equal(service.roleOfSession({ id: 's_same', header: {} }), 'WORKER')

  fake.handlers.get('agent/disposed')({ agent: oldAgent })
  assert.equal(service.roleOfSession({ id: 's_same', header: {} }), 'WORKER')
})
