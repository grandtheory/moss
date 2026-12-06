import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { existsSync, mkdtempSync, rmSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { apply, inject, name } from '../src/moss-task-tools.mjs'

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
  const state = { approval: 'allowed-once' }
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
      response.writeHead(200, { 'Content-Type': 'application/json' })
      if (request.method === 'GET' && request.url.startsWith('/moss/web/tasks/')) {
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', status: 'ACTIVE', relativePath: 'tasks/t_1',
        }))
      } else if (request.method === 'POST' && request.url === '/moss/web/tasks') {
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', status: 'INBOX', relativePath: 'tasks/t_1',
        }))
      } else if (request.method === 'PATCH') {
        response.end(JSON.stringify({
          taskId: 't_1', title: '竞品分析', status: 'ACTIVE', relativePath: 'tasks/t_1',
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
  const activations = []
  const logs = []
  const ctx = {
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
        return approver.outcome
      },
    },
    subagents: {
      async startActivation(spec) {
        activations.push(spec)
        return { childId: spec.childId, name: spec.name }
      },
    },
    effect(factory) {
      const disposer = factory()
      return typeof disposer === 'function' ? disposer : () => {}
    },
  }
  return { ctx, tools, approvals, activations, logs }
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

function exec(signal = new AbortController().signal) {
  return {
    agent: { session: { id: 's_main', header: {} } },
    callId: 'call-1',
    signal,
  }
}

test('registers the three workbench tools', async () => {
  const { tools } = await configured()
  assert.equal(name, 'moss-task-tools')
  assert.deepEqual(inject, ['tools', 'subagents', 'approval', 'sessions'])
  assert.deepEqual(tools.map(candidate => candidate.name).sort(),
    ['task_create', 'task_spawn', 'task_update'])
  assert.deepEqual(tool(tools, 'task_spawn').parameters.required, ['taskId', 'label', 'brief'])
})

test('creates and updates tasks through Control', async () => {
  const { control, tools } = await configured()

  const created = await tool(tools, 'task_create').execute(
    { title: '竞品分析', goal: '对比 5 家' }, exec())
  assert.deepEqual(created, {
    taskId: 't_1', title: '竞品分析', status: 'INBOX', relativePath: 'tasks/t_1',
  })
  assert.deepEqual(control.requests[0], {
    path: '/moss/web/tasks',
    method: 'POST',
    authorization: 'Bearer service-token',
    body: { title: '竞品分析', goal: '对比 5 家' },
  })

  const updated = await tool(tools, 'task_update').execute(
    { taskId: 't_1', status: 'ACTIVE' }, exec())
  assert.equal(updated.status, 'ACTIVE')
  assert.equal(control.requests[1].method, 'PATCH')
  assert.equal(control.requests[1].path, '/moss/web/tasks/t_1')
  assert.deepEqual(control.requests[1].body, { status: 'ACTIVE' })
})

test('spawns a worker only after native approval', async () => {
  approver = { outcome: 'allowed-once' }
  const { control, workspace, tools, approvals, activations } = await configured()

  const result = await tool(tools, 'task_spawn').execute({
    taskId: 't_1', label: '定价收集', brief: '收集三家定价', name: 'pricing',
  }, exec())

  assert.equal(result.kind, 'activation')
  assert.equal(result.taskId, 't_1')
  assert.equal(result.label, '定价收集')

  assert.equal(approvals.length, 1)
  assert.equal(approvals[0].toolName, 'task_spawn')
  assert.equal(approvals[0].agent.session.id, 's_main')
  assert.equal(approvals[0].callId, 'call-1')
  assert.match(approvals[0].reason, /定价收集/)

  const reserve = control.requests.find(request => request.path === '/moss/web/task/reserve')
  assert.ok(reserve)
  assert.equal(reserve.body.taskId, 't_1')
  assert.equal(reserve.body.parentSessionId, 's_main')
  assert.equal(reserve.body.label, '定价收集')
  const cwd = join(workspace, 'tasks/t_1/sessions/pricing')
  assert.equal(reserve.body.cwd, cwd)
  assert.ok(existsSync(cwd))

  assert.equal(activations.length, 1)
  assert.equal(activations[0].provider, 'spawn')
  assert.equal(activations[0].name, 'pricing')
  assert.equal(activations[0].cwd, cwd)
  assert.equal(activations[0].maxDepth, 1)
  assert.deepEqual(activations[0].prompt, [{ type: 'text', text: '收集三家定价' }])
  assert.equal(activations[0].childId, reserve.body.sessionId)

  const spawned = control.requests.find(request => request.path === '/moss/web/task/spawned')
  assert.deepEqual(spawned.body, { taskId: 't_1', sessionId: reserve.body.sessionId })
})

test('a rejected approval creates nothing', async () => {
  approver = { outcome: 'rejected' }
  const { control, workspace, tools, activations } = await configured()

  await assert.rejects(
    tool(tools, 'task_spawn').execute({ taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_SPAWN_DENIED')

  assert.equal(activations.length, 0)
  assert.equal(control.requests.some(request => request.path === '/moss/web/task/reserve'), false)
  assert.equal(existsSync(join(workspace, 'tasks/t_1/sessions')), false)
})

test('an unavailable approval fails closed', async () => {
  approver = { outcome: 'unavailable' }
  const { control, tools, activations } = await configured()

  await assert.rejects(
    tool(tools, 'task_spawn').execute({ taskId: 't_1', label: '定价', brief: '调研' }, exec()),
    error => error.code === 'E_APPROVAL_UNAVAILABLE')
  assert.equal(activations.length, 0)
  assert.equal(control.requests.some(request => request.path === '/moss/web/task/reserve'), false)
})

test('rejects bad child names before asking the user', async () => {
  const { tools, approvals } = await configured()

  await assert.rejects(
    tool(tools, 'task_spawn').execute({
      taskId: 't_1', label: '定价', brief: '调研', name: 'Bad Name',
    }, exec()),
    error => error.code === 'E_BAD_NAME')
  assert.equal(approvals.length, 0)
})
