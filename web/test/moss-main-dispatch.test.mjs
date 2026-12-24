import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

import { apply, inject, name } from '../src/moss-main-dispatch.mjs'

const here = dirname(fileURLToPath(import.meta.url))
const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_WORKSPACE_PATH
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl() {
  const requests = []
  const state = {
    tasks: new Map([
      ['t_1', { taskId: 't_1', title: '已有项目', archived: false, relativePath: 'tasks/t_1' }],
      ['t_2', { taskId: 't_2', title: '第二个项目', archived: false, relativePath: 'tasks/t_2' }],
      ['t_arch', { taskId: 't_arch', title: '归档项目', archived: true, relativePath: 'tasks/t_arch' }],
      ['t_missing_owner', { taskId: 't_missing_owner', title: 'x', archived: false, relativePath: '../x' }],
    ]),
    contexts: new Map([
      ['s_1', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_1', label: '定价收集',
        status: 'DORMANT', resumable: true, dormant: true, running: false, archived: false,
      }],
      ['s_run', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_run', label: '运行中',
        status: 'ACTIVE', resumable: true, dormant: false, running: true, archived: false,
      }],
      ['s_run2', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_run2', label: '运行中二',
        status: 'ACTIVE', resumable: true, dormant: false, running: true, archived: false,
      }],
      ['s_archived', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_archived', label: '归档会话',
        status: 'ACTIVE', resumable: true, dormant: false, running: false, archived: true,
      }],
      ['s_ended', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_ended', label: '已结束',
        status: 'ENDED', resumable: false, dormant: false, running: false, archived: false,
      }],
      ['s_fail', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_fail', label: '失败会话',
        status: 'ACTIVE', resumable: true, dormant: false, running: false, archived: false,
      }],
      ['s_missing', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_missing', label: '历史丢失',
        status: 'DORMANT', resumable: true, dormant: true, running: false, archived: false,
      }],
      ['s_other', {
        taskId: 't_2', taskTitle: '第二个项目', sessionId: 's_other', label: '另一个',
        status: 'ACTIVE', resumable: true, dormant: false, running: false, archived: false,
      }],
    ]),
    contextErrors: new Map(),
    createFailureTitles: new Set(),
    createCounter: 0,
    holdCreates: false,
    heldCreates: [],
    eventsFail: false,
  }
  function respondCreate(entry, response) {
    const parsed = entry.body
    if (state.createFailureTitles.has(parsed.title)) {
      response.writeHead(500, { 'Content-Type': 'application/json' })
      response.end(JSON.stringify({ error: 'E_INTERNAL' }))
      return
    }
    const taskId = entry.taskId
    const task = {
      taskId, title: parsed.title, archived: false, relativePath: 'tasks/t_1',
      description: parsed.description ?? null, instructions: parsed.instructions ?? null,
    }
    state.tasks.set(taskId, task)
    response.end(JSON.stringify(task))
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
      if (request.method === 'POST' && request.url === '/moss/web/assignments') {
        state.assignmentCounter = (state.assignmentCounter ?? 0) + 1
        response.end(JSON.stringify({
          assignment: { assignmentId: `asg_test_${state.assignmentCounter}` },
          created: true,
        }))
        return
      }
      if (request.method === 'POST' && request.url.startsWith('/moss/web/assignments/')) {
        response.end(JSON.stringify({ accepted: true }))
        return
      }
      if (request.method === 'GET' && request.url.startsWith('/moss/web/assignments?')) {
        response.end(JSON.stringify({ assignments: [] }))
        return
      }
      if (request.method === 'GET' && /^\/moss\/web\/tasks\//.test(request.url)) {
        const pathname = new URL(request.url, 'http://127.0.0.1').pathname
        const taskId = decodeURIComponent(pathname.split('/').pop())
        const task = state.tasks.get(taskId)
        if (task === undefined) {
          response.writeHead(404, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_TASK_NOT_FOUND' }))
          return
        }
        response.end(JSON.stringify({ ...task, sessions: [], results: [] }))
        return
      }
      if (request.method === 'GET' && /\/dispatch-context\?/.test(request.url)) {
        const match = /^\/moss\/web\/session\/([^/]+)\/dispatch-context/.exec(request.url)
        const sessionId = decodeURIComponent(match[1])
        const error = state.contextErrors.get(sessionId)
        if (error !== undefined) {
          response.writeHead(error.status, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: error.code }))
          return
        }
        const context = state.contexts.get(sessionId)
        if (context === undefined) {
          response.writeHead(404, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_SESSION_NOT_FOUND' }))
          return
        }
        const taskId = new URL(request.url, 'http://127.0.0.1').searchParams.get('taskId')
        if (taskId !== null && taskId !== context.taskId) {
          response.writeHead(403, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_ACCESS_DENIED' }))
          return
        }
        response.end(JSON.stringify(context))
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/tasks') {
        state.createCounter += 1
        const entry = { body: parsed, taskId: `t_new_${state.createCounter}`, response }
        if (state.holdCreates) {
          state.heldCreates.push(entry)
          return
        }
        respondCreate(entry, response)
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/events') {
        if (state.eventsFail) {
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
  const logs = []
  const services = new Map()
  const controller = {
    creates: [],
    prompts: [],
    cancels: [],
    failPromptsFor: new Set(),
    missingFor: new Set(),
    admissionDisposedFor: new Set(),
    async create(spec) {
      this.creates.push(spec)
      return { sessionId: spec.sessionId }
    },
    async prompt(request, signal) {
      this.prompts.push({ request, signal })
      if (this.missingFor.has(request.sessionId)) {
        throw Object.assign(new Error('session not found'), { code: 'session/not-found' })
      }
      if (this.admissionDisposedFor.has(request.sessionId)) {
        throw Object.assign(
          new Error(`session "${request.sessionId}" was disposed during prompt admission`),
          { code: 'session/not-found' })
      }
      if (this.failPromptsFor.has(request.sessionId)) {
        throw new Error('prompt failed')
      }
      return { accepted: true }
    },
    async cancel(request) {
      this.cancels.push(request)
      return { accepted: true }
    },
  }
  const workspaceRegistry = {
    created: [],
    async create(cwd, title) {
      this.created.push({ cwd, title })
      return { id: `ws_${this.created.length}` }
    },
  }
  const registry = {
    registered: [],
    cancelled: [],
    register(entry) {
      this.registered.push(entry)
      return true
    },
    cancel(sessionId, requestId) {
      this.cancelled.push({ sessionId, requestId })
      return true
    },
  }
  services.set('sessionController', controller)
  services.set('workspaceRegistry', workspaceRegistry)
  services.set('mossMainDispatch', registry)
  const approvalCalls = []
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
      request(request) {
        approvalCalls.push(request)
        throw new Error('dispatch must not call approval.request')
      },
    },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return {
    ctx, tools, logs, services, controller, workspaceRegistry, registry, approvalCalls,
  }
}

async function configured() {
  const control = await fakeControl()
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  process.env.MOSS_WORKSPACE_PATH = '/ws'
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

function events(control, type) {
  return control.requests.filter(request =>
    request.method === 'POST' && request.path === '/moss/web/events'
    && request.body?.type === type)
}

async function waitFor(predicate, label, timeout = 1500) {
  const start = Date.now()
  while (!predicate()) {
    if (Date.now() - start > timeout) assert.fail(`timed out waiting for ${label}`)
    await new Promise(resolve => setTimeout(resolve, 10))
  }
}

const TARGETS = [
  {
    kind: 'create_project', ref: 'p1', title: '新项目',
    description: '做一个新方向', instructions: '按部就班',
  },
  { kind: 'new_session', taskRef: 'p1', label: '会话A', brief: '先调研再写结论' },
  {
    kind: 'continue_session', taskId: 't_1', sessionId: 's_1',
    reason: '待决问题', basis: 'STRONG', message: '补价格页',
  },
]

test('registers the independent dispatch plugin and is installed in the profile', () => {
  assert.equal(name, 'moss-main-dispatch')
  assert.deepEqual(inject, ['tools', 'sessionController', 'workspaceRegistry'])
  const installProfile = readFileSync(join(here, '../src/install-profile.mjs'), 'utf8')
  const patch = readFileSync(join(here, '../src/cordis.patch.yml'), 'utf8')
  assert.match(installProfile, /'moss-main-dispatch'/)
  assert.match(patch, /plugins\/moss-main-dispatch\/index\.mjs/)
  assert.match(installProfile, /'moss-pending-interactions'/)
  assert.match(patch, /plugins\/moss-pending-interactions\/index\.mjs/)
})

test('plan validates targets and exposes limits without side effects', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const badCases = [
    [{ action: 'plan' }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: Array.from({ length: 9 }, (_, i) => ({
      kind: 'create_project', ref: `p${i}`, title: `p${i}`,
    })) }, 'E_BAD_ARGS'],
    [{ action: 'plan', concurrency: 0, targets: TARGETS }, 'E_BAD_ARGS'],
    [{ action: 'plan', concurrency: 4, targets: TARGETS }, 'E_BAD_ARGS'],
    [{ action: 'plan', busyPolicy: 'wait', targets: TARGETS }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'create_project', ref: 'p1', title: 'a' },
      { kind: 'create_project', ref: 'p1', title: 'b' },
    ] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'new_session', taskRef: 'missing', label: 'x', brief: 'y' },
    ] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'create_project', ref: 'p1', title: 'a' },
      { kind: 'new_session', taskRef: 'p1', taskId: 't_1', label: 'x', brief: 'y' },
    ] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'create_project', ref: 'p1', title: 'x'.repeat(8001) },
    ] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'create_project', ref: 'p1', title: 'x' },
      { kind: 'new_session', taskRef: 'p1', label: 'x', brief: 'b'.repeat(4001) },
    ] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'continue_session', taskId: 't_1', sessionId: 's_1',
        reason: 'r', basis: 'WEAK', message: 'm' },
    ] }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'continue_session', taskId: 't_1', sessionId: 's_1',
        reason: 'r'.repeat(201), basis: 'STRONG', message: 'm' },
    ] }, 'E_BAD_ARGS'],
  ]
  for (const [args, code] of badCases) {
    await assert.rejects(dispatch.execute(args, exec()), error => error.code === code)
  }
  assert.equal(fake.control.requests.length, 0)
  assert.equal(fake.controller.creates.length, 0)
  assert.equal(fake.controller.prompts.length, 0)
})

test('plan preflights existing targets, returns plan and writes DISPATCH_PROPOSED only', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const result = await dispatch.execute({
    action: 'plan', concurrency: 2, targets: [
      ...TARGETS,
      { kind: 'new_session', taskId: 't_2', label: '会话B', brief: '已有项目新会话' },
    ],
  }, exec())
  assert.match(result.planId, /^dp_/)
  assert.equal(result.busyPolicy, 'skip')
  assert.equal(result.concurrency, 2)
  assert.deepEqual(result.limits, {
    maxTargets: 8, maxConcurrency: 3, planTtlSeconds: 1800,
  })
  assert.deepEqual(result.warnings, [])
  assert.equal(result.targets.length, 4)
  assert.deepEqual(result.targets[0], {
    index: 0, kind: 'create_project', ref: 'p1', title: '新项目',
    description: '做一个新方向', instructions: '按部就班',
  })
  assert.deepEqual(result.targets[1], {
    index: 1, kind: 'new_session', taskRef: 'p1', label: '会话A', brief: '先调研再写结论',
  })
  assert.deepEqual(result.targets[2], {
    index: 2, kind: 'continue_session', taskId: 't_1', sessionId: 's_1',
    reason: '待决问题', basis: 'STRONG', message: '补价格页', busyPolicy: 'skip',
  })
  assert.equal(new Date(result.expiresAt).getTime() > Date.now(), true)

  const paths = fake.control.requests.map(request => `${request.method} ${request.path}`)
  assert.equal(paths.length, 3)
  assert.ok(paths.includes('GET /moss/web/tasks/t_2?actorSessionId=s_main'))
  assert.ok(paths.some(path => path.startsWith('GET /moss/web/session/s_1/dispatch-context?')))
  assert.ok(paths.includes('POST /moss/web/events'))
  assert.equal(fake.control.requests[0].authorization, 'Bearer service-token')
  const proposed = events(fake.control, 'DISPATCH_PROPOSED')
  assert.equal(proposed.length, 1)
  assert.equal(proposed[0].body.sessionId, 's_main')
  assert.equal(proposed[0].body.eventId, `evt_dispatch_prop_${result.planId}`)
  assert.equal(proposed[0].body.payload.planId, result.planId)
  assert.equal(proposed[0].body.payload.busyPolicy, 'skip')
  assert.equal(proposed[0].body.payload.concurrency, 2)
  assert.deepEqual(proposed[0].body.payload.targets, result.targets)
  assert.equal(proposed[0].body.payload.expiresAt, result.expiresAt)
  assert.deepEqual(proposed[0].body.payload.warnings, [])

  // 没有一个目标被创建或发送。
  assert.equal(fake.controller.creates.length, 0)
  assert.equal(fake.controller.prompts.length, 0)
  assert.equal(fake.workspaceRegistry.created.length, 0)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/tasks'
    && request.method === 'POST'), false)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/task/reserve'), false)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/assignments'), false)
  assert.equal(fake.approvalCalls.length, 0)
})

test('plan warns for busy continuations according to busyPolicy', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const base = {
    kind: 'continue_session', taskId: 't_1', reason: '关联', basis: 'STRONG', message: '继续',
  }
  const skipped = await dispatch.execute({
    action: 'plan', targets: [
      { ...base, sessionId: 's_run' },
      { ...base, sessionId: 's_run2', busyPolicy: 'queue' },
    ],
  }, exec())
  assert.deepEqual(skipped.warnings.map(warning => ({
    index: warning.index, code: warning.code, will: warning.will,
  })), [
    { index: 0, code: 'E_SESSION_BUSY', will: 'skip' },
    { index: 1, code: 'E_SESSION_BUSY', will: 'queue' },
  ])
  assert.equal(skipped.targets[0].busyPolicy, 'skip')
  assert.equal(skipped.targets[1].busyPolicy, 'queue')
  assert.equal(events(fake.control, 'DISPATCH_PROPOSED').at(-1)
    .body.payload.warnings[0].message, '正在运行，已跳过')

  const queued = await dispatch.execute({
    action: 'plan', busyPolicy: 'queue',
    targets: [{ ...base, sessionId: 's_run' }],
  }, exec())
  assert.equal(queued.targets[0].busyPolicy, 'queue')
  assert.equal(queued.warnings[0].will, 'queue')
  assert.equal(queued.warnings[0].message, '正在运行，已排队')
})

test('plan rejects a proposal whose audit payload would exceed the Control body limit', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const huge = '汉'.repeat(8000)
  await assert.rejects(dispatch.execute({
    action: 'plan',
    targets: [1, 2, 3, 4].map(index => ({
      kind: 'create_project', ref: `p${index}`, title: huge,
      description: huge, instructions: huge,
    })),
  }, exec()), error => error.code === 'E_BAD_ARGS' && /方案内容过大/.test(error.message))
  assert.equal(events(fake.control, 'DISPATCH_PROPOSED').length, 0)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/tasks'), false)
})

test('plan fails whole batch with target index for archived/ended/forbidden targets', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const cases = [
    [{ kind: 'new_session', taskId: 't_arch', label: 'x', brief: 'y' }, 'E_TASK_ARCHIVED'],
    [{ kind: 'new_session', taskId: 'missing', label: 'x', brief: 'y' }, 'E_TASK_NOT_FOUND'],
    [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_archived',
      reason: 'r', basis: 'STRONG', message: 'm',
    }, 'E_TASK_ARCHIVED'],
    [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_ended',
      reason: 'r', basis: 'STRONG', message: 'm',
    }, 'E_SESSION_ENDED'],
    [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_absent',
      reason: 'r', basis: 'STRONG', message: 'm',
    }, 'E_SESSION_NOT_FOUND'],
  ]
  for (const [target, code] of cases) {
    await assert.rejects(
      dispatch.execute({
        action: 'plan',
        targets: [{ kind: 'create_project', ref: 'p1', title: '先建项目' }, target],
      }, exec()),
      error => error.code === code && error.message.includes('目标[1]'))
  }
  assert.equal(events(fake.control, 'DISPATCH_PROPOSED').length, 0)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/tasks'
    && request.method === 'POST'), false)
})

test('execute runs create_project, new_session with taskRef and continue_session in one batch', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const planned = await dispatch.execute({
    action: 'plan', concurrency: 2, targets: TARGETS,
  }, exec())
  const result = await dispatch.execute({
    action: 'execute', planId: planned.planId,
  }, exec())
  assert.equal(result.planId, planned.planId)
  assert.equal(result.results.length, 3)
  assert.deepEqual(result.summary, { successCount: 3, failureCount: 0, skippedCount: 0 })

  const created = result.results[0]
  assert.equal(created.index, 0)
  assert.equal(created.kind, 'create_project')
  assert.equal(created.status, 'CREATED')
  assert.equal(created.taskId, 't_new_1')
  assert.equal(created.title, '新项目')

  const spawned = result.results[1]
  assert.equal(spawned.index, 1)
  assert.equal(spawned.kind, 'new_session')
  assert.equal(spawned.status, 'CREATED')
  assert.equal(spawned.taskId, 't_new_1')
  assert.equal(spawned.label, '会话A')
  assert.match(spawned.sessionId, /^[0-9a-f-]{36}$/)
  assert.match(spawned.requestId, /^[0-9a-f-]{36}$/)

  const continued = result.results[2]
  assert.equal(continued.index, 2)
  assert.equal(continued.kind, 'continue_session')
  assert.equal(continued.status, 'SENT')
  assert.equal(continued.sessionId, 's_1')
  assert.equal(continued.queued, false)
  assert.match(continued.requestId, /^[0-9a-f-]{36}$/)

  const createRequest = fake.control.requests.find(request =>
    request.method === 'POST' && request.path === '/moss/web/tasks')
  const { planId: createPlanId, batchId: createBatchId, ...createBody } = createRequest.body
  assert.deepEqual(createBody, {
    title: '新项目', description: '做一个新方向', instructions: '按部就班',
    actorSessionId: 's_main', index: 0,
  })
  assert.equal(createPlanId, planned.planId)
  assert.match(createBatchId, /^db_/)
  assert.deepEqual(fake.workspaceRegistry.created, [
    { cwd: '/ws/tasks/t_1', title: '新项目' },
  ])
  const reserve = fake.control.requests.find(request => request.path === '/moss/web/task/reserve')
  assert.deepEqual(reserve.body, {
    taskId: 't_new_1', sessionId: spawned.sessionId, parentSessionId: 's_main',
    label: '会话A', cwd: '/ws/tasks/t_1',
  })
  assert.deepEqual(fake.controller.creates, [
    { workspaceId: 'ws_1', sessionId: spawned.sessionId },
  ])
  assert.equal(fake.controller.prompts.length, 2)
  const spawnPrompt = fake.controller.prompts.find(entry =>
    entry.request.sessionId === spawned.sessionId)
  assert.ok(spawnPrompt)
  assert.equal(spawnPrompt.request.requestId, spawned.requestId)
  assert.equal(spawnPrompt.request.mode, 'queue')
  assert.equal(spawnPrompt.request.content.length, 2)
  assert.deepEqual(spawnPrompt.request.content[0], {
    type: 'text',
    text: '【来自主会话｜关联：新建项目会话 会话A】\n\n先调研再写结论',
  })
  const spawnEnvelope = JSON.parse(spawnPrompt.request.content[1].text)
  assert.equal(spawnEnvelope.schema, 'moss.agent.v1')
  assert.equal(spawnEnvelope.kind, 'ASSIGNMENT')
  assert.match(spawnEnvelope.metadata.assignmentId, /^asg_test_/)
  assert.equal(spawnEnvelope.metadata.requestId, spawned.requestId)
  const continuePrompt = fake.controller.prompts.find(entry =>
    entry.request.sessionId === 's_1')
  assert.ok(continuePrompt)
  assert.equal(continuePrompt.request.content.length, 2)
  assert.deepEqual(continuePrompt.request.content[0], {
    type: 'text',
    text: '【来自主会话｜关联：待决问题】\n\n补价格页',
  })
  const continueEnvelope = JSON.parse(continuePrompt.request.content[1].text)
  assert.equal(continueEnvelope.schema, 'moss.agent.v1')
  assert.equal(continueEnvelope.metadata.fromSessionId, 's_main')
  assert.equal(continueEnvelope.metadata.toSessionId, 's_1')

  assert.equal(fake.registry.registered.length, 2)
  for (const entry of fake.registry.registered) {
    assert.equal(entry.tool, 'session_dispatch')
    assert.equal(entry.planId, planned.planId)
    assert.equal(entry.mainSessionId, 's_main')
  }
  const spawnEntry = fake.registry.registered.find(entry =>
    entry.sessionId === spawned.sessionId)
  assert.equal(spawnEntry.taskId, 't_new_1')
  assert.equal(spawnEntry.taskTitle, '新项目')
  assert.equal(spawnEntry.label, '会话A')
  assert.match(spawnEntry.assignmentId, /^asg_test_/)
  assert.match(spawnEntry.messageId, /^msg_/)
  const continueEntry = fake.registry.registered.find(entry =>
    entry.sessionId === 's_1')
  assert.equal(continueEntry.taskId, 't_1')
  assert.equal(continueEntry.label, '定价收集')
  assert.equal(continueEntry.basis, 'STRONG')
  assert.match(continueEntry.assignmentId, /^asg_test_/)
  assert.notEqual(spawnEntry.assignmentId, continueEntry.assignmentId)
  assert.equal(fake.approvalCalls.length, 0)

  const assignmentRequests = fake.control.requests.filter(request =>
    request.method === 'POST' && request.path === '/moss/web/assignments')
  assert.equal(assignmentRequests.length, 2)
  assert.deepEqual(assignmentRequests.map(request => request.body.mode).sort(),
    ['continue', 'spawn'])
  assert.ok(fake.control.requests.some(request =>
    request.path === `/moss/web/assignments/${spawnEntry.assignmentId}/delivery`
    && request.body?.action === 'acked'))
  assert.ok(fake.control.requests.some(request =>
    request.path === `/moss/web/assignments/${continueEntry.assignmentId}/delivery`
    && request.body?.action === 'acked'))

  assert.equal(events(fake.control, 'TASK_CREATED').length, 0)
  const spawnApproved = events(fake.control, 'SPAWN_APPROVED')
  assert.equal(spawnApproved.length, 1)
  assert.equal(spawnApproved[0].body.sessionId, 's_main')
  assert.equal(spawnApproved[0].body.payload.outcome, 'plan')
  assert.equal(spawnApproved[0].body.payload.planId, planned.planId)
  assert.equal(spawnApproved[0].body.payload.childId, spawned.sessionId)
  assert.equal(spawnApproved[0].body.payload.batchId !== undefined, true)
  const continuedEvent = events(fake.control, 'SESSION_CONTINUED')
  assert.equal(continuedEvent.length, 1)
  assert.equal(continuedEvent[0].body.sessionId, 's_1')
  assert.equal(continuedEvent[0].body.eventId, `evt_dispatch_${continued.requestId}`)
  assert.equal(continuedEvent[0].body.payload.planId, planned.planId)
  assert.equal(continuedEvent[0].body.payload.basis, 'STRONG')
  assert.equal(continuedEvent[0].body.payload.queued, false)
  const executed = events(fake.control, 'DISPATCH_EXECUTED')
  assert.equal(executed.length, 1)
  assert.equal(executed[0].body.sessionId, 's_main')
  assert.equal(executed[0].body.eventId, `evt_dispatch_exec_${planned.planId}`)
  assert.deepEqual(executed[0].body.payload.results, result.results)
  assert.equal(executed[0].body.payload.successCount, 3)
  assert.equal(executed[0].body.payload.failureCount, 0)
  assert.equal(executed[0].body.payload.skippedCount, 0)
})

test('execute respects busyPolicy skip and queue', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const base = {
    kind: 'continue_session', taskId: 't_1', reason: '关联', basis: 'STRONG', message: '继续',
  }
  const planned = await dispatch.execute({
    action: 'plan', targets: [
      { ...base, sessionId: 's_run', busyPolicy: 'skip' },
      { ...base, sessionId: 's_run2', busyPolicy: 'queue' },
      { ...base, sessionId: 's_1' },
    ],
  }, exec())
  const result = await dispatch.execute({
    action: 'execute', planId: planned.planId,
  }, exec())
  assert.deepEqual(result.results.map(entry => entry.status),
    ['SKIPPED_BUSY', 'QUEUED', 'SENT'])
  assert.deepEqual(fake.controller.prompts.map(entry => entry.request.sessionId),
    ['s_run2', 's_1'])
  assert.equal(result.results[1].queued, true)
  assert.equal(result.results[2].queued, false)
  assert.deepEqual(result.summary, { successCount: 2, failureCount: 0, skippedCount: 1 })
  const continued = events(fake.control, 'SESSION_CONTINUED')
  assert.deepEqual(continued.map(entry => entry.body.payload.queued).sort(),
    [false, true])
  const assignmentRequests = fake.control.requests.filter(request =>
    request.method === 'POST' && request.path === '/moss/web/assignments')
  assert.equal(assignmentRequests.length, 2)
  assert.equal(assignmentRequests.some(request =>
    request.body.targetSessionId === 's_run'), false)
})

test('execute keeps partial failures and skips dependents of failed projects', async () => {
  const fake = await configured()
  fake.control.state.createFailureTitles.add('失败项目')
  fake.controller.failPromptsFor.add('s_fail')
  const dispatch = tool(fake.tools, 'session_dispatch')
  const planned = await dispatch.execute({
    action: 'plan', targets: [
      { kind: 'create_project', ref: 'bad', title: '失败项目' },
      { kind: 'new_session', taskRef: 'bad', label: '依赖失败', brief: '不会创建' },
      { kind: 'create_project', ref: 'good', title: '成功项目' },
      { kind: 'new_session', taskRef: 'good', label: '依赖成功', brief: '开始干活' },
      { kind: 'continue_session', taskId: 't_1', sessionId: 's_fail',
        reason: '失败接续', basis: 'STRONG', message: '试一次' },
      { kind: 'continue_session', taskId: 't_2', sessionId: 's_other',
        reason: '成功接续', basis: 'EXPLICIT', message: '继续' },
    ],
  }, exec())
  const result = await dispatch.execute({ action: 'execute', planId: planned.planId }, exec())
  assert.deepEqual(result.results.map(entry => entry.status), [
    'FAILED', 'FAILED', 'CREATED', 'CREATED', 'FAILED', 'SENT',
  ])
  assert.equal(result.results[0].errorCode, 'E_INTERNAL')
  assert.equal(result.results[1].errorCode, 'E_DEPENDENCY_FAILED')
  assert.equal(result.results[1].errorMessage, '依赖的项目创建失败: bad')
  assert.equal(result.results[4].errorCode, 'E_MESSAGE_FAILED')
  assert.equal(result.results[5].sessionId, 's_other')
  assert.equal(fake.controller.prompts.length, 3)
  const assignmentRequests = fake.control.requests.filter(request =>
    request.method === 'POST' && request.path === '/moss/web/assignments')
  assert.equal(assignmentRequests.length, 3)
  assert.ok(fake.control.requests.some(request =>
    /^\/moss\/web\/assignments\/asg_test_\d+\/delivery$/.test(request.path)
    && request.body?.action === 'failed'
    && request.body?.failureCode === 'delivery-failed'))
  assert.ok(fake.control.requests.some(request =>
    /^\/moss\/web\/assignments\/asg_test_\d+\/cancel$/.test(request.path)
    && request.body?.reason === 'delivery-failed'))
  const promptSessions = fake.controller.prompts.map(entry => entry.request.sessionId)
  assert.equal(promptSessions.includes('s_other'), true)
  assert.equal(promptSessions.includes('s_fail'), true)
  assert.equal(promptSessions.filter(id => !['s_fail', 's_other'].includes(id)).length, 1)
  assert.equal(fake.registry.cancelled.length, 1)
  assert.equal(fake.registry.cancelled[0].sessionId, 's_fail')
  assert.deepEqual(result.summary, { successCount: 3, failureCount: 3, skippedCount: 0 })
  assert.equal(fake.control.requests.some(request =>
    request.path.startsWith('/moss/web/tasks/bad')), false)
  assert.equal(fake.control.requests.some(request =>
    request.path === '/moss/web/task/spawn-failed'), false)

  const failingMissing = await configured()
  failingMissing.controller.missingFor.add('s_missing')
  const second = tool(failingMissing.tools, 'session_dispatch')
  const plannedMissing = await second.execute({
    action: 'plan', targets: [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_missing',
      reason: '历史', basis: 'STRONG', message: '继续',
    }],
  }, exec())
  const missingResult = await second.execute({
    action: 'execute', planId: plannedMissing.planId,
  }, exec())
  assert.equal(missingResult.results[0].status, 'FAILED')
  assert.equal(missingResult.results[0].errorCode, 'E_SESSION_ENDED')
  const unresumable = failingMissing.control.requests.find(request =>
    request.path === '/moss/web/session/s_missing/unresumable')
  assert.deepEqual(unresumable.body, {
    actorSessionId: 's_main', taskId: 't_1', reason: 'history-unavailable',
  })

  const admission = await configured()
  admission.controller.admissionDisposedFor.add('s_1')
  const third = tool(admission.tools, 'session_dispatch')
  const plannedAdmission = await third.execute({
    action: 'plan', targets: [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_1',
      reason: '竞态', basis: 'STRONG', message: '继续',
    }],
  }, exec())
  const admissionResult = await third.execute({
    action: 'execute', planId: plannedAdmission.planId,
  }, exec())
  assert.equal(admissionResult.results[0].status, 'FAILED')
  assert.equal(admissionResult.results[0].errorCode, 'E_MESSAGE_FAILED')
  assert.equal(admission.control.requests.some(request =>
    request.path === '/moss/web/session/s_1/unresumable'), false)
})

test('execute enforces the concurrency limit for project creation', async () => {
  for (const concurrency of [1, 3]) {
    const fake = await configured()
    fake.control.state.holdCreates = true
    const dispatch = tool(fake.tools, 'session_dispatch')
    const targets = Array.from({ length: 4 }, (_, i) => ({
      kind: 'create_project', ref: `p${i}`, title: `项目${i}`,
    }))
    const planned = await dispatch.execute({
      action: 'plan', concurrency, targets,
    }, exec())
    const running = dispatch.execute({ action: 'execute', planId: planned.planId }, exec())
    await waitFor(() => fake.control.state.heldCreates.length > 0, 'first create')
    await new Promise(resolve => setTimeout(resolve, 25))
    assert.equal(fake.control.state.heldCreates.length, concurrency,
      `concurrency=${concurrency} should hold at most ${concurrency} creates`)
    while (fake.control.state.heldCreates.length > 0
        || (await Promise.race([
          Promise.resolve(fake.control.state.createCounter >= 4),
          new Promise(resolve => setTimeout(() => resolve(false), 0)),
        ])) === false) {
      const held = fake.control.state.heldCreates.shift()
      if (held === undefined) {
        await new Promise(resolve => setTimeout(resolve, 5))
        continue
      }
      const taskId = held.taskId
      const task = {
        taskId, title: held.body.title, archived: false, relativePath: 'tasks/t_1',
      }
      fake.control.state.tasks.set(taskId, task)
      held.response.end(JSON.stringify(task))
      // Allow next wave to start.
      await new Promise(resolve => setTimeout(resolve, 5))
    }
    const result = await running
    assert.equal(result.results.length, 4)
    assert.equal(result.summary.successCount, 4)
  }
})

test('execute marks plan used, binds to main session, and expires after TTL/restart', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const planned = await dispatch.execute({
    action: 'plan', targets: [TARGETS[2]],
  }, exec())
  await assert.rejects(
    dispatch.execute({ action: 'execute', planId: planned.planId }, exec('s_other')),
    error => error.code === 'E_DISPATCH_PLAN_NOT_FOUND')
  await dispatch.execute({ action: 'execute', planId: planned.planId }, exec())
  const afterFirst = fake.controller.prompts.length
  await assert.rejects(
    dispatch.execute({ action: 'execute', planId: planned.planId }, exec()),
    error => error.code === 'E_DISPATCH_PLAN_USED')
  assert.equal(fake.controller.prompts.length, afterFirst)

  // Concurrent execute while first is still EXECUTING.
  const fakeConcurrent = await configured()
  fakeConcurrent.control.state.holdCreates = true
  const concurrent = tool(fakeConcurrent.tools, 'session_dispatch')
  const plannedConcurrent = await concurrent.execute({
    action: 'plan', targets: [{ kind: 'create_project', ref: 'p', title: '并发' }],
  }, exec())
  const running = concurrent.execute({
    action: 'execute', planId: plannedConcurrent.planId,
  }, exec())
  await waitFor(() => fakeConcurrent.control.state.heldCreates.length === 1, 'held create')
  await assert.rejects(
    concurrent.execute({ action: 'execute', planId: plannedConcurrent.planId }, exec()),
    error => error.code === 'E_DISPATCH_PLAN_USED')
  const held = fakeConcurrent.control.state.heldCreates.shift()
  held.response.end(JSON.stringify({
    taskId: held.taskId, title: '并发', archived: false, relativePath: 'tasks/t_1',
  }))
  await running

  // Expired plan.
  const expiredFake = await configured()
  const expiredDispatch = tool(expiredFake.tools, 'session_dispatch')
  const plannedExpired = await expiredDispatch.execute({
    action: 'plan', targets: [TARGETS[2]],
  }, exec())
  const originalNow = Date.now
  try {
    Date.now = () => originalNow() + 31 * 60 * 1000
    await assert.rejects(
      expiredDispatch.execute({ action: 'execute', planId: plannedExpired.planId }, exec()),
      error => error.code === 'E_DISPATCH_PLAN_EXPIRED')
  } finally {
    Date.now = originalNow
  }

  // Host restart wipes process-local plans.
  const restartedFake = await configured()
  const restartedDispatch = tool(restartedFake.tools, 'session_dispatch')
  await assert.rejects(
    restartedDispatch.execute({ action: 'execute', planId: plannedExpired.planId }, exec()),
    error => error.code === 'E_DISPATCH_PLAN_EXPIRED')
  await assert.rejects(
    restartedDispatch.execute({ action: 'execute' }, exec()),
    error => error.code === 'E_BAD_ARGS')
  await assert.rejects(
    restartedDispatch.execute({ action: 'execute', planId: 'bogus' }, exec()),
    error => error.code === 'E_DISPATCH_PLAN_NOT_FOUND')
})
