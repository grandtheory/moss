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
      ['s_local', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_local', label: '本地会话',
        status: 'DORMANT', resumable: true, dormant: true, running: false, archived: false,
        nodeId: 'nd-local1', canDispatch: true, projectDir: 'projects/已有项目',
      }],
      ['s_local_offline', {
        taskId: 't_1', taskTitle: '已有项目', sessionId: 's_local_offline', label: '本地离线',
        status: 'DORMANT', resumable: true, dormant: true, running: false, archived: false,
        nodeId: 'nd-offline', canDispatch: false, nodeError: '节点离线，暂时无法接续这个本地会话。',
      }],
    ]),
    confirmationCounter: 0,
    confirmationFailure: null,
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
      if (request.method === 'POST' && request.url === '/moss/web/confirmations') {
        if (state.confirmationFailure !== null) {
          response.writeHead(400, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: state.confirmationFailure }))
          return
        }
        state.confirmationCounter += 1
        const target = parsed?.target ?? {}
        response.end(JSON.stringify({
          proposalId: `cp_${state.confirmationCounter}`,
          kind: parsed?.kind ?? null,
          status: 'pending',
          title: target.title ?? null,
          description: target.description ?? null,
          label: target.label ?? null,
          brief: target.brief ?? null,
          taskId: target.taskId ?? null,
          nodeId: target.nodeId ?? 'server',
          nodeName: target.nodeId && target.nodeId !== 'server' ? '我的 Mac' : '服务器（内置）',
          nodeStatus: target.nodeId && target.nodeId !== 'server' ? 'online' : 'online',
          projectDir: parsed?.kind === 'create_project' ? 'projects/x' : null,
          proposedTaskId: parsed?.kind === 'create_project' ? 't_prop_1' : null,
          proposedSessionId: parsed?.kind === 'new_session' ? 's_prop_1' : null,
          planId: parsed?.planId ?? null,
          batchId: parsed?.batchId ?? null,
          targetIndex: parsed?.targetIndex ?? 0,
          expiresAt: '2026-12-24T12:15:00.000Z',
        }))
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/assignments/local-dispatch') {
        response.end(JSON.stringify({
          assignment: {
            assignmentId: 'asg_local_1', requestId: parsed?.requestId ?? null,
            targetSessionId: parsed?.targetSessionId ?? null,
            nodeId: 'nd-local1', mode: parsed?.mode ?? 'continue', stage: 'RUNNING',
          },
          delivery: { deliveryId: 'dlv_1', nodeId: 'nd-local1', ackedAt: '2026-12-24T12:00:00Z' },
          stage: 'RUNNING', accepted: true, nodeError: null,
        }))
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

const CONFIRM_TARGETS = [
  {
    kind: 'create_project', title: '新项目',
    description: '做一个新方向', node: '我的 Mac',
  },
  { kind: 'new_session', taskId: 't_1', label: '会话A', brief: '先调研再写结论' },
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
})

test('plan validates v38 target shapes and rejects instructions/taskRef', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const badCases = [
    [{ action: 'plan' }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [] }, 'E_BAD_ARGS'],
    [{ action: 'plan', concurrency: 0, targets: CONFIRM_TARGETS }, 'E_BAD_ARGS'],
    [{ action: 'plan', concurrency: 4, targets: CONFIRM_TARGETS }, 'E_BAD_ARGS'],
    [{ action: 'plan', busyPolicy: 'wait', targets: CONFIRM_TARGETS }, 'E_BAD_ARGS'],
    [{ action: 'plan', targets: [{ kind: 'create_project', title: 'x', instructions: '不要' }] },
      'E_BAD_ARGS'],
    [{ action: 'plan', targets: [{ kind: 'new_session', taskRef: 'p1', label: 'x', brief: 'y' }] },
      'E_BAD_ARGS'],
    [{ action: 'plan', targets: [{ kind: 'new_session', label: 'x', brief: 'y' }] },
      'E_BAD_ARGS'],
    [{ action: 'plan', targets: [
      { kind: 'new_session', taskId: 't_1', label: 'x', brief: 'b'.repeat(4001) },
    ] }, 'E_BAD_ARGS'],
  ]
  for (const [args, code] of badCases) {
    await assert.rejects(dispatch.execute(args, exec()), error => error.code === code)
  }
  assert.equal(fake.control.requests.length, 0)
})

test('plan creates confirmation proposals for create_project/new_session without creating anything', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  assert.match(dispatch.description, /不要调用 ask_user_question/)
  const result = await dispatch.execute({ action: 'plan', targets: CONFIRM_TARGETS }, exec())
  assert.equal(result.requiresConfirmation, true)
  assert.equal(result.proposals.length, 2)
  assert.equal(result.proposals[0].proposalId, 'cp_1')
  assert.equal(result.proposals[0].kind, 'create_project')
  assert.equal(result.proposals[0].proposalId.startsWith('cp_'), true)
  assert.equal('confirmToken' in result.proposals[0], false)
  assert.equal(result.proposals[1].kind, 'new_session')
  assert.deepEqual(result.limits, {
    maxTargets: 8, maxConcurrency: 3, planTtlSeconds: 1800,
  })
  const confirmationRequests = fake.control.requests.filter(
    request => request.path === '/moss/web/confirmations')
  assert.equal(confirmationRequests.length, 2)
  assert.deepEqual(confirmationRequests[0].body.target, {
    title: '新项目', description: '做一个新方向', nodeId: '我的 Mac',
  })
  assert.equal(confirmationRequests[0].body.mainSessionId, 's_main')
  assert.equal(confirmationRequests[0].body.kind, 'create_project')
  assert.equal(confirmationRequests[0].body.planId, result.proposals[0].planId)
  assert.equal(confirmationRequests[0].body.batchId, result.proposals[0].batchId)
  assert.equal(confirmationRequests[0].body.targetIndex, 0)
  assert.deepEqual(confirmationRequests[1].body.target, {
    taskId: 't_1', label: '会话A', brief: '先调研再写结论',
  })
  assert.equal(confirmationRequests[1].body.targetIndex, 1)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/tasks'), false)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/assignments'), false)
  assert.equal(fake.controller.prompts.length, 0)
  assert.equal(events(fake.control, 'DISPATCH_PROPOSED').length, 1)
})

test('plan surfaces confirmation target errors with target index', async () => {
  const fake = await configured()
  fake.control.state.confirmationFailure = 'E_NODE_OFFLINE'
  const dispatch = tool(fake.tools, 'session_dispatch')
  await assert.rejects(
    dispatch.execute({ action: 'plan', targets: CONFIRM_TARGETS }, exec()),
    error => error.code === 'E_NODE_OFFLINE'
      && error.message.includes('目标[0]')
      && error.message.includes('create_project'))
})

test('plan rejects new_session referencing a project created in the same plan', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  await assert.rejects(
    dispatch.execute({
      action: 'plan',
      targets: [
        { kind: 'create_project', title: '新项目', node: '我的 Mac' },
        { kind: 'new_session', taskId: 'proposed:create_project:0', label: '会话A', brief: '开始' },
      ],
    }, exec()),
    error => error.code === 'E_TASK_NOT_FOUND'
      && /项目不存在/.test(error.message)
      && /只能引用已存在的项目/.test(error.message)
      && /先只提交 create_project 方案/.test(error.message))
})

test('execute of a confirmation plan returns E_CONFIRMATION_REQUIRED and creates nothing', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const plan = await dispatch.execute({ action: 'plan', targets: CONFIRM_TARGETS }, exec())
  await assert.rejects(
    dispatch.execute({ action: 'execute', planId: plan.planId }, exec()),
    error => error.code === 'E_CONFIRMATION_REQUIRED')
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/tasks'), false)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/assignments'), false)
  assert.equal(fake.controller.prompts.length, 0)
})

test('pure continue_session plan executes through stock prompt and assignment', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const plan = await dispatch.execute({
    action: 'plan',
    targets: [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_1',
      reason: '待决问题', basis: 'STRONG', message: '补价格页',
    }],
  }, exec())
  assert.equal(plan.requiresConfirmation, undefined)
  assert.equal(plan.proposals, undefined)
  assert.equal(fake.control.requests.some(request => request.path === '/moss/web/confirmations'), false)
  const executed = await dispatch.execute({ action: 'execute', planId: plan.planId }, exec())
  assert.equal(executed.results[0].status, 'SENT')
  assert.equal(executed.results[0].sessionId, 's_1')
  assert.equal(fake.controller.prompts.length, 1)
  const prompt = fake.controller.prompts[0].request
  assert.equal(prompt.sessionId, 's_1')
  assert.equal(prompt.mode, 'queue')
  assert.equal(prompt.content.some(part => part.type === 'text'), true)
  const began = fake.control.requests.find(request =>
    request.method === 'POST' && request.path === '/moss/web/assignments')
  assert.equal(began.body.nodeId, 'server')
  await waitFor(() => events(fake.control, 'DISPATCH_EXECUTED').length === 1, 'DISPATCH_EXECUTED')
  await assert.rejects(
    dispatch.execute({ action: 'execute', planId: plan.planId }, exec()),
    error => error.code === 'E_DISPATCH_PLAN_USED')
})

test('pure continue local session uses local-dispatch instead of local prompt', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  const plan = await dispatch.execute({
    action: 'plan',
    targets: [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_local',
      reason: '继续', basis: 'EXPLICIT', message: '补一个文件',
    }],
  }, exec())
  const executed = await dispatch.execute({ action: 'execute', planId: plan.planId }, exec())
  assert.equal(executed.results[0].status, 'SENT')
  assert.equal(executed.results[0].nodeId, 'nd-local1')
  assert.equal(executed.results[0].accepted, true)
  const local = fake.control.requests.find(
    request => request.path === '/moss/web/assignments/local-dispatch')
  assert.equal(local.body.actorSessionId, 's_main')
  assert.equal(local.body.targetSessionId, 's_local')
  assert.equal(local.body.mode, 'continue')
  assert.equal(local.body.brief, '补一个文件')
  assert.equal(fake.controller.prompts.length, 0)
  assert.equal(fake.control.requests.some(request =>
    request.path === '/moss/web/assignments'), false)
})

test('continue local session with node offline fails at plan preflight', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  await assert.rejects(
    dispatch.execute({
      action: 'plan',
      targets: [{
        kind: 'continue_session', taskId: 't_1', sessionId: 's_local_offline',
        reason: '继续', basis: 'EXPLICIT', message: '补一个文件',
      }],
    }, exec()),
    error => error.code === 'E_NODE_UNAVAILABLE'
      && error.message.includes('节点离线'))
})

test('plan preflights archived tasks and ended sessions, and enforces task scope', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  await assert.rejects(
    dispatch.execute({ action: 'plan', targets: [
      { kind: 'new_session', taskId: 't_arch', label: 'x', brief: 'y' },
    ] }, exec()),
    error => error.code === 'E_TASK_ARCHIVED')
  await assert.rejects(
    dispatch.execute({ action: 'plan', targets: [{
      kind: 'continue_session', taskId: 't_1', sessionId: 's_ended',
      reason: 'r', basis: 'STRONG', message: 'm',
    }] }, exec()),
    error => error.code === 'E_SESSION_ENDED')
})

test('plan rejects create project with empty title or overlong description', async () => {
  const fake = await configured()
  const dispatch = tool(fake.tools, 'session_dispatch')
  await assert.rejects(
    dispatch.execute({ action: 'plan', targets: [{ kind: 'create_project', title: ' ' }] }, exec()),
    error => error.code === 'E_BAD_ARGS')
  await assert.rejects(
    dispatch.execute({ action: 'plan', targets: [
      { kind: 'create_project', title: 'x', description: 'd'.repeat(8001) },
    ] }, exec()),
    error => error.code === 'E_BAD_ARGS')
})

