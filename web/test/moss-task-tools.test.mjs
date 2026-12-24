import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { existsSync, mkdtempSync, rmSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { apply, inject, name } from '../src/moss-task-tools.mjs'
import { apply as applyAttention } from '../src/moss-attention.mjs'

const servers = []
const workspaces = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_WORKSPACE_PATH
  for (const workspace of workspaces.splice(0)) {
    rmSync(workspace, { recursive: true, force: true })
  }
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => server.close(resolve))))
})

function fakeControl() {
  const requests = []
  const state = {
    approval: 'allowed-once', forbidApproval: false, approvalCode: 'E_NOT_MAIN_SESSION',
    approvalStatus: 403, reserveFails: false, failAssignments: false,
  }
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      requests.push({
        path: request.url,
        method: request.method,
        authorization: request.headers.authorization,
        body: body === '' ? undefined : JSON.parse(body),
      })
      response.setHeader('Content-Type', 'application/json')
      if (request.method === 'POST' && request.url === '/moss/web/assignments') {
        if (state.failAssignments) {
          response.writeHead(503, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: 'E_UNAVAILABLE' }))
          return
        }
        response.end(JSON.stringify({
          assignment: { assignmentId: 'asg_test_1' }, created: true,
        }))
      } else if (request.method === 'POST' && request.url.startsWith('/moss/web/assignments/')) {
        response.end(JSON.stringify({ accepted: true }))
      } else if (request.method === 'GET' && request.url.startsWith('/moss/web/assignments?')) {
        response.end(JSON.stringify({ assignments: [] }))
      } else if (request.method === 'GET' && request.url.startsWith('/moss/web/tasks?')) {
        response.end(JSON.stringify({
          tasks: [{ taskId: 't_1', title: '竞品分析', archived: false,
            relativePath: 'tasks/t_1' }],
        }))
      } else if (request.method === 'GET' && request.url === '/moss/web/tasks') {
        response.end(JSON.stringify({
          tasks: [{ taskId: 't_1', title: '竞品分析', archived: false,
            relativePath: 'tasks/t_1' }],
        }))
      } else if (request.method === 'GET'
          && request.url.startsWith('/moss/web/attention')) {
        response.end(JSON.stringify({
          attention: [{
            attentionId: 'att_1', producer: 'moss.tools', kind: 'ASK_QUESTION',
            title: '等待回答', refs: { sessionId: 's_1' },
          }],
        }))
      } else if (request.method === 'GET' && request.url === '/moss/web/results/s_1') {
        response.end(JSON.stringify({
          resultId: 'rp_1', sessionId: 's_1', summary: '完成',
          artifacts: ['report.md'], evidence: [], openQuestions: [], nextSteps: [],
        }))
      } else if (request.method === 'GET'
          && request.url.startsWith('/moss/web/results/')) {
        response.writeHead(404, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify({ error: 'E_RESULT_NOT_FOUND' }))
      } else if (request.method === 'POST' && request.url === '/moss/web/results') {
        response.end(JSON.stringify({
          resultId: 'rp_2', sessionId: 's_1', summary: '完成', artifacts: [],
        }))
      } else if (request.method === 'POST' && request.url === '/moss/web/attention') {
        if (state.forbidApproval && body.includes('"kind":"APPROVAL"')) {
          response.writeHead(state.approvalStatus, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: state.approvalCode }))
          return
        }
        const parsed = body === '' ? {} : JSON.parse(body)
        response.end(JSON.stringify({
          attentionId: 'att_1', producer: parsed.producer, kind: parsed.kind, refs: parsed.refs,
        }))
      } else if (request.method === 'GET' && request.url.startsWith('/moss/web/tasks/')) {
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', archived: false, relativePath: 'tasks/t_1',
          instructions: '先列来源',
        }))
      } else if (request.method === 'POST' && request.url === '/moss/web/task/reserve'
          && state.reserveFails) {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify({ error: 'E_INTERNAL' }))
      } else if (request.method === 'POST' && request.url === '/moss/web/tasks') {
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', archived: false, relativePath: 'tasks/t_1',
        }))
      } else if (request.method === 'PATCH') {
        const patch = body === '' ? {} : JSON.parse(body)
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', archived: patch.archived === true,
          relativePath: 'tasks/t_1',
        }))
      } else {
        response.end('{"accepted":true}')
      }
    })
  })
  servers.push(server)
  return new Promise(resolve => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ server, requests, state, url: `http://127.0.0.1:${server.address().port}` })
    })
  })
}

function fakeContext() {
  const tools = []
  const approvals = []
  const created = []
  const prompted = []
  const workspaceCalls = []
  const logs = []
  const services = new Map()
  services.set('workspaceRegistry', {
    async create(path, title) {
      workspaceCalls.push({ path, title })
      return { id: 'ws_t_1', path, title }
    },
  })
  services.set('sessionController', {
    async create(request) {
      created.push(request)
      return { sessionId: request.sessionId }
    },
    async prompt(request, signal) {
      prompted.push({ request, signal })
      return { accepted: true }
    },
  })
  const ctx = {
    provide(serviceName, value) {
      services.set(serviceName, value)
    },
    get(serviceName) {
      return services.get(serviceName)
    },
    logger: {
      info: message => logs.push(['info', message]),
      warn: message => logs.push(['warn', message]),
      debug: message => logs.push(['debug', message]),
      error: message => logs.push(['error', message]),
    },
    tools: {
      register(tool) {
        tools.push(tool)
        return () => {}
      },
    },
    approval: {
      async request(request) {
        approvals.push(request)
        const outcome = approver.outcome
        approver.beforeReturn?.()
        return outcome
      },
    },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  applyAttention(ctx)
  return { ctx, tools, approvals, created, prompted, workspaceCalls, logs, services }
}

let approver = { outcome: 'allowed-once' }

async function configured() {
  const control = await fakeControl()
  const workspace = mkdtempSync(join(tmpdir(), 'moss-task-tools-'))
  workspaces.push(workspace)
  process.env.MOSS_WEB_CONTROL_URL = control.url
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  process.env.MOSS_WORKSPACE_PATH = workspace
  const fake = fakeContext()
  apply(fake.ctx)
  return { control, workspace, ...fake }
}

function tool(tools, toolName) {
  const found = tools.find(candidate => candidate.name === toolName)
  assert.ok(found, `missing tool ${toolName}`)
  return found
}

test('task tools expose only title, description and instructions', async () => {
  const fake = await configured()
  const create = tool(fake.tools, 'task_create')
  assert.deepEqual(Object.keys(create.parameters.properties).sort(),
    ['description', 'instructions', 'title'])
  const update = tool(fake.tools, 'task_update')
  assert.equal(update.parameters.properties.archived.description, 'true 归档，false 恢复')
})

function exec(signal = new AbortController().signal) {
  return {
    agent: { session: { id: 's_main', header: {} } },
    callId: 'call-1',
    signal,
  }
}

test('registers the workbench tools', async () => {
  const { tools } = await configured()
  assert.equal(name, 'moss-task-tools')
  assert.deepEqual(inject, [
    'tools', 'approval', 'sessions', 'mossAttention',
    'sessionController', 'workspaceRegistry',
  ])
  assert.deepEqual(tools.map(candidate => candidate.name).sort(),
    ['attention_list', 'result_submit', 'session_spawn',
      'task_create', 'task_get', 'task_list', 'task_update'])
  assert.deepEqual(tool(tools, 'session_spawn').parameters.required, ['taskId', 'label', 'brief'])
  assert.deepEqual(
    Object.keys(tool(tools, 'session_spawn').parameters.properties).sort(),
    ['brief', 'label', 'taskId'])
})

test('creates and updates tasks through Control', async () => {
  const { control, tools } = await configured()

  const created = await tool(tools, 'task_create').execute(
    { title: '竞品分析', description: '对比 5 家' }, exec())
  assert.deepEqual(created, {
    taskId: 't_1', title: '竞品分析', archived: false, relativePath: 'tasks/t_1',
  })
  assert.deepEqual(
    control.requests.find(request => request.path === '/moss/web/tasks'
      && request.method === 'POST'),
    {
      path: '/moss/web/tasks',
      method: 'POST',
      authorization: 'Bearer service-token',
      body: { title: '竞品分析', description: '对比 5 家', actorSessionId: 's_main' },
    })

  const updated = await tool(tools, 'task_update').execute(
    { taskId: 't_1', archived: true }, exec())
  assert.equal(updated.archived, true)
  const patch = control.requests.filter(request => request.method === 'PATCH')
  assert.equal(patch[0].path, '/moss/web/tasks/t_1')
  assert.deepEqual(patch[0].body, { archived: true, actorSessionId: 's_main' })

  // 显式空串清空描述，而不是当作“未提供”。
  await tool(tools, 'task_update').execute({ taskId: 't_1', description: '' }, exec())
  const patches = control.requests.filter(request => request.method === 'PATCH')
  assert.deepEqual(patches[1].body, { description: '', actorSessionId: 's_main' })
})

test('forwards project instructions and refreshes the prompt cache', async () => {
  const { control, tools, ctx } = await configured()
  const cached = []
  ctx.provide('mossPromptData', {
    setTask(task) {
      cached.push(task)
    },
  })

  await tool(tools, 'task_create').execute(
    { title: '带提示词', instructions: '先列来源' }, exec())
  const created = control.requests.find(request =>
    request.method === 'POST' && request.path === '/moss/web/tasks')
  assert.equal(created.body.instructions, '先列来源')

  await tool(tools, 'task_update').execute(
    { taskId: 't_1', instructions: '' }, exec())
  const patch = control.requests.filter(request => request.method === 'PATCH').at(-1)
  assert.equal(patch.body.instructions, '')
  assert.equal(cached.length, 2)
})

test('reads projects, attention and results; submits structured results', async () => {
  const { control, tools } = await configured()

  const list = await tool(tools, 'task_list').execute({}, exec())
  assert.equal(list.tasks[0].taskId, 't_1')

  const detail = await tool(tools, 'task_get').execute({ taskId: 't_1' }, exec())
  assert.equal(detail.title, '竞品分析')
  assert.equal(detail.instructions, '先列来源')

  const attention = await tool(tools, 'attention_list').execute({}, exec())
  assert.equal(attention.attention[0].kind, 'ASK_QUESTION')
  assert.equal(attention.attention[0].refs.sessionId, 's_1')

  assert.deepEqual(tool(tools, 'result_submit').parameters.required,
    ['taskId', 'summary'])

  await tool(tools, 'result_submit').execute({
    taskId: 't_1',
    sessionId: 's_1',
    summary: '完成',
    artifacts: ['report.md'],
    evidence: ['url'],
    openQuestions: ['下一步？'],
    nextSteps: ['继续'],
  }, { ...exec(), agent: { session: { id: 's_1', header: {} } } })
  const submit = control.requests.find(request => request.path === '/moss/web/results')
  assert.deepEqual(submit.body, {
    taskId: 't_1',
    sessionId: 's_1',
    actorSessionId: 's_1',
    summary: '完成',
    artifacts: ['report.md'],
    evidence: ['url'],
    openQuestions: ['下一步？'],
    nextSteps: ['继续'],
  })

  // 省略 sessionId 时用调用者自己的 id：模型不必先找出 DSH_SESSION_ID。
  await tool(tools, 'result_submit').execute({
    taskId: 't_1', summary: '省略 sessionId',
  }, { ...exec(), agent: { session: { id: 's_1', header: {} } } })
  const implicit = control.requests.filter(request => request.path === '/moss/web/results').at(-1)
  assert.equal(implicit.body.sessionId, 's_1')
  assert.equal(implicit.body.actorSessionId, 's_1')

  // 自带空白的自身 id 也接受；纯空白等同省略，不误报“代交”。
  await tool(tools, 'result_submit').execute({
    taskId: 't_1', sessionId: ' s_1 ', summary: '带空白',
  }, { ...exec(), agent: { session: { id: 's_1', header: {} } } })
  const padded = control.requests.filter(request => request.path === '/moss/web/results').at(-1)
  assert.equal(padded.body.sessionId, 's_1')

  await tool(tools, 'result_submit').execute({
    taskId: 't_1', sessionId: '   ', summary: '纯空白',
  }, { ...exec(), agent: { session: { id: 's_1', header: {} } } })
  const blank = control.requests.filter(request => request.path === '/moss/web/results').at(-1)
  assert.equal(blank.body.sessionId, 's_1')

  // 只读工具自动带发起会话；UI/Remote 不带 actor 时 Control 保持原行为。
  assert.equal(control.requests.some(request =>
    request.path === '/moss/web/tasks?archived=hide&actorSessionId=s_main'), true)
  assert.equal(control.requests.some(request =>
    request.path === '/moss/web/tasks/t_1?actorSessionId=s_main'), true)
  assert.equal(control.requests.some(request =>
    request.path === '/moss/web/attention?actorSessionId=s_main'), true)
})

test('result_submit only accepts the caller session', async () => {
  const { control, tools } = await configured()

  await assert.rejects(
    tool(tools, 'result_submit').execute({
      taskId: 't_1', sessionId: 's_other', summary: '代交',
    }, exec()),
    error => error.code === 'E_RESULT_SESSION_MISMATCH')

  await assert.rejects(
    tool(tools, 'result_submit').execute({
      taskId: 't_1', sessionId: 's_main', summary: '无会话',
    }, { ...exec(), agent: undefined }),
    error => error.code === 'E_NO_SESSION')

  assert.equal(control.requests.some(request => request.path === '/moss/web/results'), false)
})

test('spawns a root worker only after native approval', async () => {
  approver = { outcome: 'allowed-once' }
  const {
    control, workspace, tools, approvals, created, prompted, workspaceCalls,
  } = await configured()

  const result = await tool(tools, 'session_spawn').execute({
    taskId: 't_1', label: '定价收集', brief: '收集三家定价',
  }, exec())

  assert.equal(result.kind, 'activation')
  assert.equal(result.taskId, 't_1')
  assert.equal(result.label, '定价收集')
  assert.equal(typeof result.sessionId, 'string')

  assert.equal(approvals.length, 1)
  assert.equal(approvals[0].toolName, 'session_spawn')
  assert.equal(approvals[0].agent.session.id, 's_main')
  assert.equal(approvals[0].callId, 'call-1')
  assert.match(approvals[0].reason, /定价收集/)

  const approvalItem = control.requests.find(request =>
    request.path === '/moss/web/attention' && request.body?.kind === 'APPROVAL')
  assert.ok(approvalItem)
  assert.equal(approvalItem.body.producer, 'moss.approval')
  assert.deepEqual(approvalItem.body.refs, { taskId: 't_1', sessionId: 's_main' })
  assert.equal(approvalItem.body.title, '批准创建会话：定价收集')
  assert.ok(control.requests.some(request =>
    request.path === '/moss/web/attention/att_1/transition'
    && request.body?.to === 'RESOLVED' && request.body?.by === 'moss.approval'))
  assert.ok(control.requests.some(request =>
    request.path === '/moss/web/events' && request.body?.type === 'SPAWN_PROPOSED'))
  assert.ok(control.requests.some(request =>
    request.path === '/moss/web/events' && request.body?.type === 'SPAWN_APPROVED'))

  const cwd = join(workspace, 'tasks/t_1')
  assert.deepEqual(workspaceCalls, [{ path: cwd, title: '竞品分析' }])

  const reserve = control.requests.find(request => request.path === '/moss/web/task/reserve')
  assert.ok(reserve)
  assert.equal(reserve.body.taskId, 't_1')
  assert.equal(reserve.body.parentSessionId, 's_main')
  assert.equal(reserve.body.label, '定价收集')
  assert.equal(reserve.body.cwd, cwd)
  assert.equal(reserve.body.sessionId, result.sessionId)

  // 与人创建同一条 stock 路径：按 workspaceId 建根会话，再投递 brief。
  assert.deepEqual(created, [{ workspaceId: 'ws_t_1', sessionId: result.sessionId }])
  assert.equal(prompted.length, 1)
  assert.equal(prompted[0].request.sessionId, result.sessionId)
  assert.equal(prompted[0].request.mode, 'queue')
  assert.equal(prompted[0].request.content.length, 2)
  assert.deepEqual(prompted[0].request.content[0], {
    type: 'text',
    text: '【来自主会话｜关联：新建项目会话 定价收集】\n\n收集三家定价',
  })
  const envelope = JSON.parse(prompted[0].request.content[1].text)
  assert.equal(envelope.schema, 'moss.agent.v1')
  assert.equal(envelope.kind, 'ASSIGNMENT')
  assert.equal(envelope.metadata.assignmentId, 'asg_test_1')
  assert.equal(envelope.metadata.requestId, prompted[0].request.requestId)
  assert.equal(envelope.metadata.fromSessionId, 's_main')
  assert.equal(envelope.metadata.toSessionId, result.sessionId)
  assert.equal(Object.hasOwn(result, 'assignmentId'), false)
  assert.equal(typeof prompted[0].request.requestId, 'string')
  assert.ok(prompted[0].signal instanceof AbortSignal)

  const spawned = control.requests.find(request => request.path === '/moss/web/task/spawned')
  assert.deepEqual(spawned.body, { taskId: 't_1', sessionId: result.sessionId })
  const assignmentRequest = control.requests.find(request =>
    request.path === '/moss/web/assignments')
  assert.ok(assignmentRequest)
  assert.equal(assignmentRequest.body.mode, 'spawn')
  assert.equal(assignmentRequest.body.title, '定价收集')
  assert.equal(assignmentRequest.body.requestId, prompted[0].request.requestId)
  assert.equal(assignmentRequest.body.targetSessionId, result.sessionId)
  assert.ok(control.requests.some(request =>
    request.path === '/moss/web/assignments/asg_test_1/delivery'
    && request.body?.action === 'acked'))
})

test('a rejected approval creates nothing', async () => {
  approver = { outcome: 'rejected' }
  const { control, tools, created, workspaceCalls } = await configured()

  await assert.rejects(
    tool(tools, 'session_spawn').execute({ taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_SPAWN_DENIED')

  assert.equal(created.length, 0)
  assert.equal(workspaceCalls.length, 0)
  assert.equal(control.requests.some(request => request.path === '/moss/web/task/reserve'), false)
  assert.equal(control.requests.some(request => request.path === '/moss/web/assignments'), false)
})

test('an unavailable approval fails closed', async () => {
  approver = { outcome: 'unavailable' }
  const { control, tools, created } = await configured()

  await assert.rejects(
    tool(tools, 'session_spawn').execute({ taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_APPROVAL_UNAVAILABLE')
  assert.equal(created.length, 0)
  assert.equal(control.requests.some(request => request.path === '/moss/web/task/reserve'), false)
})

test('a reserve failure creates no session and reports reserve-failed', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  fake.control.state.reserveFails = true

  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_INTERNAL')
  assert.equal(fake.created.length, 0)
  assert.equal(fake.prompted.length, 0)
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/events'
    && request.body?.type === 'SPAWN_REJECTED'
    && request.body?.payload?.outcome === 'reserve-failed'))
})

test('a create failure cleans the reserved worker', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  const original = fake.ctx.get('sessionController')
  fake.ctx.get('sessionController').create = async () => {
    throw new Error('create failed')
  }
  try {
    await assert.rejects(
      tool(fake.tools, 'session_spawn').execute(
        { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
      error => error.code === 'E_SPAWN_FAILED')
    assert.ok(fake.control.requests.some(request =>
      request.path === '/moss/web/task/spawn-failed'))
    assert.ok(fake.control.requests.some(request =>
      request.path === '/moss/web/events'
      && request.body?.type === 'SPAWN_REJECTED'
      && request.body?.payload?.outcome === 'create-failed'))
  } finally {
    fake.ctx.get('sessionController').create = original.create
  }
})

test('a prompt failure reports a created-but-unstarted worker', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  fake.ctx.get('sessionController').prompt = async () => {
    throw new Error('prompt failed')
  }
  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_SPAWN_PROMPT_FAILED')
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/task/spawn-failed'))
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/events'
    && request.body?.type === 'SPAWN_REJECTED'
    && request.body?.payload?.outcome === 'prompt-failed'))
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/assignments/asg_test_1/delivery'
    && request.body?.action === 'failed'
    && request.body?.failureCode === 'delivery-failed'))
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/assignments/asg_test_1/cancel'
    && request.body?.reason === 'delivery-failed'))
})

test('an assignment failure after create cleans up the reserved worker', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  fake.control.state.failAssignments = true
  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_UNAVAILABLE')
  assert.equal(fake.prompted.length, 0)
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/task/spawn-failed'))
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/events'
    && request.body?.type === 'SPAWN_REJECTED'
    && request.body?.payload?.outcome === 'assignment-failed'))
})

test('a missing stock controller fails closed after reserve', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  fake.ctx.get('sessionController').create = undefined
  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_NO_SESSION_CONTROLLER')
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/task/spawn-failed'))
})

test('transient attention failure does not block the native approval flow', async () => {
  approver = { outcome: 'allowed-once' }
  const { control, tools, approvals, logs } = await configured()
  control.state.forbidApproval = true
  control.state.approvalStatus = 503
  control.state.approvalCode = 'E_UNAVAILABLE'

  const result = await tool(tools, 'session_spawn').execute(
    { taskId: 't_1', label: '定价', brief: '调研' }, exec())
  assert.equal(result.taskId, 't_1')
  assert.equal(approvals.length, 1)
  assert.ok(logs.some(([level, message]) =>
    level === 'warn' && message.includes('approval attention create failed')))
})

test('a non-main session fails before requesting native approval', async () => {
  const { control, tools, approvals } = await configured()
  control.state.forbidApproval = true

  await assert.rejects(
    tool(tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_NOT_MAIN_SESSION')
  assert.equal(approvals.length, 0)
  assert.equal(control.requests.some(request => request.path === '/moss/web/task/reserve'), false)
})

test('closes the approval attention even when the turn signal aborts', async () => {
  const controller = new AbortController()
  approver = { outcome: 'cancelled', beforeReturn: () => controller.abort() }
  const { control, tools } = await configured()

  await assert.rejects(
    tool(tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec(controller.signal)),
    error => error.code === 'E_APPROVAL_UNAVAILABLE')

  assert.ok(control.requests.some(request =>
    request.path === '/moss/web/attention/att_1/transition'
    && request.body?.to === 'CANCELLED'))
  assert.ok(control.requests.some(request =>
    request.path === '/moss/web/events'
    && request.body?.type === 'SPAWN_REJECTED'
    && request.body?.payload?.outcome === 'cancelled'))
})

test('session_spawn no longer allocates a per-worker directory', async () => {
  approver = { outcome: 'allowed-once' }
  const { workspace, tools } = await configured()

  const result = await tool(tools, 'session_spawn').execute(
    { taskId: 't_1', label: '定价', brief: '调研' }, exec())
  assert.equal(typeof result.sessionId, 'string')
  assert.equal(existsSync(join(workspace, 'tasks/t_1')), false)
  assert.equal(existsSync(join(workspace, 'tasks/t_1/sessions')), false)
})

test('a workspace failure records a rejected spawn event', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  fake.ctx.get('workspaceRegistry').create = async () => {
    throw new Error('workspace unavailable')
  }
  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_WORKSPACE_UNAVAILABLE')
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/events'
    && request.body?.type === 'SPAWN_REJECTED'
    && request.body?.payload?.outcome === 'workspace-failed'))
  assert.equal(fake.control.requests.some(request =>
    request.path === '/moss/web/task/reserve'), false)
})

test('a create response with another session id is rejected', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  fake.ctx.get('sessionController').create = async () => ({ sessionId: 's_other' })
  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_SPAWN_ID_MISMATCH')
  assert.ok(fake.control.requests.some(request =>
    request.path === '/moss/web/task/spawn-failed'))
})

test('session_spawn registers main dispatch provenance and cancels on failure', async () => {
  approver = { outcome: 'allowed-once' }
  const fake = await configured()
  const entries = []
  fake.services.set('mossMainDispatch', {
    register(entry) {
      entries.push(entry)
      return true
    },
    cancel() {
      return true
    },
  })
  const result = await tool(fake.tools, 'session_spawn').execute(
    { taskId: 't_1', label: '定价收集', brief: '收集三家定价' }, exec())
  assert.equal(entries.length, 1)
  assert.equal(entries[0].sessionId, result.sessionId)
  assert.equal(entries[0].requestId, fake.prompted[0].request.requestId)
  assert.equal(entries[0].assignmentId, 'asg_test_1')
  assert.match(entries[0].messageId, /^msg_/)
  assert.equal(entries[0].mainSessionId, 's_main')
  assert.equal(entries[0].tool, 'session_spawn')
  assert.equal(entries[0].taskId, 't_1')
  assert.equal(entries[0].taskTitle, '竞品分析')
  assert.equal(entries[0].label, '定价收集')

  approver = { outcome: 'allowed-once' }
  const failing = await configured()
  const failEntries = []
  const cancels = []
  failing.services.set('mossMainDispatch', {
    register(entry) {
      failEntries.push(entry)
      return true
    },
    cancel(sessionId, requestId) {
      cancels.push({ sessionId, requestId })
      return true
    },
  })
  failing.services.get('sessionController').prompt = async () => {
    throw new Error('prompt failed')
  }
  await assert.rejects(
    tool(failing.tools, 'session_spawn').execute(
      { taskId: 't_1', label: '定价收集', brief: '收集三家定价' }, exec()),
    error => error.code === 'E_SPAWN_PROMPT_FAILED')
  assert.equal(failEntries.length, 1)
  assert.equal(cancels.length, 1)
  assert.equal(cancels[0].sessionId, failEntries[0].sessionId)
  assert.equal(cancels[0].requestId, failEntries[0].requestId)

  approver = { outcome: 'allowed-once' }
  const missing = await configured()
  await tool(missing.tools, 'session_spawn').execute(
    { taskId: 't_1', label: '定价收集', brief: '收集三家定价' }, exec())
  assert.equal(missing.prompted.length, 1)
  assert.ok(missing.logs.some(([level, message]) =>
    level === 'warn' && message.includes('mossMainDispatch missing')))
})
