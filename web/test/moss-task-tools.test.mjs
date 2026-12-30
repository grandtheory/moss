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
  delete process.env.MOSS_CONFIRMATION_POLL_MS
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
    confirmationError: null,
    confirmations: [],
    confirmationStatus: 'confirmed',
    confirmationResult: null,
    confirmationErrorCode: null,
    confirmationErrorMessage: null,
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
      if (request.method === 'POST' && request.url === '/moss/web/confirmations') {
        if (state.confirmationError) {
          const status = state.confirmationError === 'E_NODE_OFFLINE' ? 409 : 400
          response.writeHead(status, { 'Content-Type': 'application/json' })
          response.end(JSON.stringify({ error: state.confirmationError }))
          return
        }
        const parsed = body === '' ? {} : JSON.parse(body)
        const proposal = {
          proposalId: `cp_test_${state.confirmations.length + 1}`,
          kind: parsed.kind,
          status: 'pending',
          title: parsed.target?.title ?? null,
          description: parsed.target?.description ?? null,
          label: parsed.target?.label ?? null,
          brief: parsed.target?.brief ?? null,
          taskId: parsed.target?.taskId ?? null,
          nodeId: 'server',
          nodeName: '服务器（内置）',
          nodeStatus: 'online',
          proposedTaskId: parsed.kind === 'create_project' ? 't_prop_1' : null,
          proposedSessionId: parsed.kind === 'new_session' ? 's_prop_1' : null,
          expiresAt: '2026-12-24T12:15:00Z',
        }
        state.confirmations.push(proposal)
        response.end(JSON.stringify(proposal))
      } else if (request.method === 'GET'
          && new URL(request.url, 'http://127.0.0.1').pathname === '/moss/web/confirmations') {
        response.end(JSON.stringify({
          proposals: state.confirmations.map(proposal => ({
            ...proposal,
            status: state.confirmationStatus,
            ...(state.confirmationStatus === 'confirmed'
              ? {
                result: state.confirmationResult ?? (proposal.kind === 'create_project'
                  ? { taskId: proposal.proposedTaskId, nodeId: 'server', projectDir: null }
                  : {
                    taskId: proposal.taskId,
                    sessionId: proposal.proposedSessionId,
                    assignmentId: 'asg_test_1',
                    nodeId: 'server',
                    projectDir: null,
                  }),
              }
              : {}),
            ...(state.confirmationErrorCode === null
              ? {}
              : {
                errorCode: state.confirmationErrorCode,
                errorMessage: state.confirmationErrorMessage,
              }),
          })),
        }))
      } else if (request.method === 'POST' && request.url === '/moss/web/assignments') {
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
      } else if (request.method === 'GET' && request.url.startsWith('/moss/web/nodes')) {
        response.end(JSON.stringify({
          nodes: [
            { nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true },
            { nodeId: 'nd_local1', name: '我的 Mac', status: 'online', mossHome: '/Users/me/Moss' },
          ],
          preference: { defaultNodeId: 'nd_local1', unavailable: null },
        }))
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
        const pathname = new URL(request.url, 'http://127.0.0.1').pathname
        const taskId = decodeURIComponent(pathname.split('/').pop())
        const created = state.confirmations.find(proposal => proposal.kind === 'create_project'
          && proposal.proposedTaskId === taskId)
        if (created !== undefined) {
          response.end(JSON.stringify({
            taskId, title: created.title, archived: false, relativePath: `tasks/${taskId}`,
            nodeId: state.confirmationResult?.nodeId ?? created.nodeId,
            projectDir: state.confirmationResult?.projectDir ?? null,
            node: { nodeId: created.nodeId, name: created.nodeName },
          }))
          return
        }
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
  process.env.MOSS_CONFIRMATION_POLL_MS = '1'
  const fake = fakeContext()
  apply(fake.ctx)
  return { control, workspace, ...fake }
}

function tool(tools, toolName) {
  const found = tools.find(candidate => candidate.name === toolName)
  assert.ok(found, `missing tool ${toolName}`)
  return found
}


function exec(signal = new AbortController().signal) {
  return {
    agent: { session: { id: 's_main', header: {} } },
    callId: 'call-1',
    signal,
  }
}

test('task_create waits for confirmation and returns the created project', async () => {
  const fake = await configured()
  const create = tool(fake.tools, 'task_create')
  assert.deepEqual(Object.keys(create.parameters.properties).sort(),
    ['description', 'node', 'title'])
  const update = tool(fake.tools, 'task_update')
  assert.equal(update.parameters.properties.archived.description, 'true 归档，false 恢复')

  const result = await create.execute({
    title: '新项目', description: '说明', node: '我的 Mac',
  }, exec())
  assert.equal(result.taskId, 't_prop_1')
  assert.equal(result.title, '新项目')
  assert.equal(result.relativePath, 'tasks/t_prop_1')
  const request = fake.control.requests.find(
    entry => entry.method === 'POST' && entry.path === '/moss/web/confirmations')
  assert.deepEqual(request.body, {
    mainSessionId: 's_main',
    kind: 'create_project',
    target: { title: '新项目', description: '说明', nodeId: '我的 Mac' },
  })
  assert.equal(fake.control.requests.some(
    entry => entry.method === 'GET' && entry.path.startsWith('/moss/web/confirmations')),
  true)
  assert.equal(fake.control.requests.some(entry => entry.path === '/moss/web/tasks'
    && entry.method === 'POST'), false)
})

test('task_update still patches project fields through Control', async () => {
  const fake = await configured()
  const update = tool(fake.tools, 'task_update')
  const updated = await update.execute({
    taskId: 't_1', title: '新标题', description: '新描述', instructions: '新提示词',
  }, exec())
  assert.equal(updated.taskId, 't_1')
  const request = fake.control.requests.find(entry => entry.method === 'PATCH')
  assert.deepEqual(request.body, {
    title: '新标题', description: '新描述', instructions: '新提示词',
    actorSessionId: 's_main',
  })
  assert.deepEqual(update.parameters.required, ['taskId'])
})

test('session_spawn waits for confirmation and returns the created session', async () => {
  const fake = await configured()
  const spawn = tool(fake.tools, 'session_spawn')
  const result = await spawn.execute({
    taskId: 't_1', label: '定价调研', brief: '先查官网，再给结论',
  }, exec())
  assert.equal(result.kind, 'activation')
  assert.equal(result.sessionId, 's_prop_1')
  assert.equal(result.taskId, 't_1')
  assert.equal(result.label, '定价调研')
  assert.equal(result.assignmentId, 'asg_test_1')
  const request = fake.control.requests.find(
    entry => entry.method === 'POST' && entry.path === '/moss/web/confirmations')
  assert.deepEqual(request.body, {
    mainSessionId: 's_main',
    kind: 'new_session',
    target: { taskId: 't_1', label: '定价调研', brief: '先查官网，再给结论' },
  })
  assert.equal(fake.created.length, 0)
  assert.equal(fake.prompted.length, 0)
  assert.equal(fake.approvals.length, 0)
})

test('creation tools surface cancellation and execution errors as tool results', async () => {
  const fake = await configured()
  fake.control.state.confirmationStatus = 'cancelled'
  await assert.rejects(
    tool(fake.tools, 'task_create').execute({ title: '新项目' }, exec()),
    error => error.code === 'E_CONFIRMATION_CANCELLED')
  fake.control.state.confirmationStatus = 'expired'
  await assert.rejects(
    tool(fake.tools, 'session_spawn').execute(
      { taskId: 't_1', label: 'x', brief: 'y' }, exec()),
    error => error.code === 'E_CONFIRMATION_EXPIRED')
  fake.control.state.confirmationStatus = 'pending'
  fake.control.state.confirmationErrorCode = 'E_PROJECT_DIR_CONFLICT'
  fake.control.state.confirmationErrorMessage = '目录存在同名文件或无法访问'
  await assert.rejects(
    tool(fake.tools, 'task_create').execute({ title: '新项目' }, exec()),
    error => error.code === 'E_PROJECT_DIR_CONFLICT'
      && error.message === '目录存在同名文件或无法访问')
})

test('session_spawn surfaces confirmation validation errors without creating anything', async () => {
  const fake = await configured()
  fake.control.state.confirmationError = 'E_NODE_OFFLINE'
  const spawn = tool(fake.tools, 'session_spawn')
  await assert.rejects(
    spawn.execute({ taskId: 't_1', label: 'x', brief: 'y' }, exec()),
    error => error.code === 'E_NODE_OFFLINE')
  assert.equal(fake.created.length, 0)
  assert.equal(fake.prompted.length, 0)
})

test('session_spawn requires an agent session', async () => {
  const fake = await configured()
  const spawn = tool(fake.tools, 'session_spawn')
  await assert.rejects(
    spawn.execute({ taskId: 't_1', label: 'x', brief: 'y' }, { ...exec(), agent: undefined }),
    error => error.code === 'E_NO_SESSION')
})

test('reads projects, attention and results; submits structured results', async () => {
  const { control, tools } = await configured()

  const list = await tool(tools, 'task_list').execute({}, exec())
  assert.equal(list.tasks[0].taskId, 't_1')

  const nodes = await tool(tools, 'node_list').execute({}, exec())
  assert.equal(nodes.nodes[1].name, '我的 Mac')
  assert.equal(nodes.preference.defaultNodeId, 'nd_local1')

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

