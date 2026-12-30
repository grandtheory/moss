import assert from 'node:assert/strict'
import { afterEach, test } from 'node:test'
import { createServer } from 'node:http'
import { apply, name, inject } from '../src/moss-confirmations.mjs'

const servers = []

afterEach(async () => {
  delete process.env.MOSS_WEB_CONTROL_URL
  delete process.env.MOSS_WEB_CONTROL_TOKEN
  delete process.env.MOSS_RUNTIME_ID
  delete process.env.MOSS_WORKSPACE_PATH
  delete process.env.MOSS_CONFIRMATIONS_INITIAL_DELAY_MS
  await Promise.all(servers.splice(0).map(server => new Promise(resolve => {
    server.closeAllConnections?.()
    server.close(resolve)
  })))
})

async function waitFor(predicate, label, timeout = 3000) {
  const start = Date.now()
  while (!predicate()) {
    if (Date.now() - start > timeout) assert.fail(`timed out waiting for ${label}`)
    await new Promise(resolve => setTimeout(resolve, 10))
  }
}

function fakeContext({ sessionController, workspaceRegistry } = {}) {
  const services = new Map()
  const effects = []
  const prompts = []
  services.set('sessionController', sessionController ?? {
    async create(spec) { return { sessionId: spec.sessionId } },
    async prompt(request, signal) { prompts.push({ request, signal }); return { accepted: true } },
  })
  services.set('workspaceRegistry', workspaceRegistry ?? {
    async create(cwd, title) { return { id: 'ws_1', cwd, title } },
  })
  return {
    ctx: {
      get: key => services.get(key),
      logger: { info() {}, warn() {}, debug() {}, error() {} },
      effect(factory) {
        const dispose = factory()
        effects.push(dispose)
        return typeof dispose === 'function' ? dispose : () => {}
      },
    },
    effects,
    prompts,
  }
}

test('plugin declares executor metadata', () => {
  assert.equal(name, 'moss-confirmations')
  assert.deepEqual(inject, ['sessionController', 'workspaceRegistry'])
})

test('executes create_project and local new_session confirmations', async () => {
  const requests = []
  const claims = [
    {
      claimId: 'clm_1', claimToken: 'clm_1',
      proposal: {
        proposalId: 'cp_1', kind: 'create_project', planId: 'dp_1',
        batchId: 'db_1', targetIndex: 0, label: null,
      },
      target: { title: '新项目', description: '描述', nodeId: 'server', projectDir: 'projects/新项目' },
    },
    {
      claimId: 'clm_2', claimToken: 'clm_2',
      proposal: {
        proposalId: 'cp_2', kind: 'new_session', planId: null,
        batchId: null, targetIndex: 0, label: '会话A',
        proposedSessionId: 's_prop_1', requestId: 'req_1', messageId: 'msg_1',
      },
      target: {
        taskId: 't_local', label: '会话A', brief: '先调研再写结论',
        proposedSessionId: 's_prop_1', requestId: 'req_1', messageId: 'msg_1',
      },
    },
  ]
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      const parsed = body === '' ? undefined : JSON.parse(body)
      requests.push({ method: request.method, path: request.url, body: parsed })
      response.setHeader('Content-Type', 'application/json')
      if (request.method === 'GET' && request.url === '/moss/web/session/main') {
        response.end(JSON.stringify({ sessionId: 's_main' }))
        return
      }
      if (request.method === 'GET' && request.url.startsWith('/moss/web/confirmations/executions/next')) {
        const nextClaim = claims.shift()
        if (!nextClaim) {
          response.writeHead(204)
          response.end()
          return
        }
        response.end(JSON.stringify(nextClaim))
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/tasks') {
        response.end(JSON.stringify({
          taskId: 't_prop_1', title: parsed.title, nodeId: 'server', projectDir: null,
        }))
        return
      }
      if (request.method === 'GET' && request.url === '/moss/web/tasks/t_local') {
        response.end(JSON.stringify({
          taskId: 't_local', title: '本地项目', nodeId: 'nd-local1',
          projectDir: 'projects/本地项目', archived: false,
        }))
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/tasks/t_local/local-sessions') {
        response.end(JSON.stringify({ sessionId: parsed.sessionId, nodeId: 'nd-local1' }))
        return
      }
      if (request.method === 'POST' && request.url === '/moss/web/assignments/local-dispatch') {
        response.end(JSON.stringify({
          assignment: { assignmentId: 'asg_local_1', requestId: parsed.requestId },
          accepted: true, stage: 'RUNNING',
        }))
        return
      }
      if (request.method === 'POST' && request.url.endsWith('/execution-result')) {
        response.end(JSON.stringify({ proposalId: 'cp', status: 'confirmed' }))
        return
      }
      response.end('{}')
    })
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  servers.push(server)
  process.env.MOSS_WEB_CONTROL_URL = `http://127.0.0.1:${server.address().port}`
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  process.env.MOSS_RUNTIME_ID = 'runtime-test'
  process.env.MOSS_CONFIRMATIONS_INITIAL_DELAY_MS = '0'
  const fake = fakeContext()
  apply(fake.ctx)
  try {
    await waitFor(() => requests.filter(request =>
      request.path.endsWith('/execution-result')).length === 2, 'two results')
    const taskCreate = requests.find(request => request.path === '/moss/web/tasks')
    assert.equal(taskCreate.body.confirmationClaim.proposalId, 'cp_1')
    assert.equal(taskCreate.body.confirmationClaim.claimToken, 'clm_1')
    assert.equal(taskCreate.body.title, '新项目')
    const ensure = requests.find(request => request.path === '/moss/web/tasks/t_local/local-sessions')
    assert.deepEqual(ensure.body, { sessionId: 's_prop_1', title: '会话A' })
    const dispatch = requests.find(request =>
      request.path === '/moss/web/assignments/local-dispatch')
    assert.equal(dispatch.body.actorSessionId, 's_main')
    assert.equal(dispatch.body.targetSessionId, 's_prop_1')
    assert.equal(dispatch.body.mode, 'spawn')
    assert.equal(dispatch.body.brief, '先调研再写结论')
    assert.match(dispatch.body.envelope.parts[0].text, /^【来自主会话｜关联：新建项目会话 会话A】/u)
    const results = requests.filter(request => request.path.endsWith('/execution-result'))
    assert.equal(results[0].path, '/moss/web/confirmations/cp_1/execution-result')
    assert.equal(results[0].body.status, 'CONFIRMED')
    assert.equal(results[0].body.result.taskId, 't_prop_1')
    assert.equal(results[1].path, '/moss/web/confirmations/cp_2/execution-result')
    assert.equal(results[1].body.result.sessionId, 's_prop_1')
    assert.equal(results[1].body.result.assignmentId, 'asg_local_1')
  } finally {
    for (const dispose of fake.effects) {
      if (typeof dispose === 'function') dispose()
    }
  }
})

function serverClaim(overrides = {}) {
  const proposalId = overrides.proposalId ?? 'cp_s'
  const proposedSessionId = overrides.proposedSessionId ?? 's_prop'
  const requestId = overrides.requestId ?? 'req_s'
  const messageId = overrides.messageId ?? 'msg_s'
  const taskId = overrides.taskId ?? 't_server'
  return {
    claimId: 'clm_s',
    claimToken: 'clm_s',
    proposal: {
      proposalId, kind: 'new_session', label: '会话S',
      proposedSessionId, requestId, messageId,
    },
    target: {
      taskId, label: '会话S', brief: '在服务器执行任务',
      proposedSessionId, requestId, messageId,
    },
  }
}

function baseServerRoutes(request, url, parsed, response) {
  if (request.method === 'GET' && url.pathname === '/moss/web/tasks/t_server') {
    response.end(JSON.stringify({
      taskId: 't_server', title: '服务器项目', nodeId: 'server',
      relativePath: 'tasks/t_server', archived: false,
    }))
    return true
  }
  if (request.method === 'POST' && url.pathname === '/moss/web/task/reserve') {
    response.end('{}')
    return true
  }
  if (request.method === 'POST' && url.pathname.endsWith('/execution-result')) {
    response.end(JSON.stringify({ proposalId: 'cp', status: 'confirmed' }))
    return true
  }
  return false
}

async function startPlugin({ claims, routes, sessionController, workspaceRegistry }) {
  const requests = []
  const server = createServer((request, response) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      const parsed = body === '' ? undefined : JSON.parse(body)
      requests.push({ method: request.method, path: request.url, body: parsed })
      response.setHeader('Content-Type', 'application/json')
      const url = new URL(request.url, 'http://control.local')
      if (request.method === 'GET' && url.pathname === '/moss/web/session/main') {
        response.end(JSON.stringify({ sessionId: 's_main' }))
        return
      }
      if (request.method === 'GET' && url.pathname === '/moss/web/confirmations/executions/next') {
        const nextClaim = claims.shift()
        if (!nextClaim) {
          response.writeHead(204)
          response.end()
          return
        }
        response.end(JSON.stringify(nextClaim))
        return
      }
      if (routes && routes(request, url, parsed, response)) return
      response.end('{}')
    })
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  servers.push(server)
  process.env.MOSS_WEB_CONTROL_URL = `http://127.0.0.1:${server.address().port}`
  process.env.MOSS_WEB_CONTROL_TOKEN = 'service-token'
  process.env.MOSS_RUNTIME_ID = 'runtime-test'
  process.env.MOSS_WORKSPACE_PATH = '/tmp/moss-workspace'
  process.env.MOSS_CONFIRMATIONS_INITIAL_DELAY_MS = '0'
  const fake = fakeContext({ sessionController, workspaceRegistry })
  apply(fake.ctx)
  const stop = async () => {
    for (const dispose of fake.effects) {
      if (typeof dispose === 'function') dispose()
    }
    await new Promise(resolve => setTimeout(resolve, 0))
  }
  return { requests, fake, stop }
}

test('server new_session reuses existing acked assignment without create or prompt', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { created.push(spec); return { sessionId: spec.sessionId } },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments'
          && url.searchParams.get('requestId') === 'req_s') {
        response.end(JSON.stringify({
          assignments: [{ assignmentId: 'asg_existing', stage: 'RUNNING' }],
        }))
        return true
      }
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments/asg_existing') {
        response.end(JSON.stringify({
          assignmentId: 'asg_existing',
          deliveries: [{
            dispatchedAt: '2026-12-24T00:00:00Z',
            ackedAt: '2026-12-24T00:00:01Z',
          }],
        }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'CONFIRMED')
  assert.equal(result.result.assignmentId, 'asg_existing')
  assert.equal(created.length, 0)
  assert.equal(prompted.length, 0)
  assert.equal(requests.some(request =>
    request.method === 'POST' && request.path === '/moss/web/assignments'), false)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), false)
})

test('server new_session cancelled existing assignment fails without prompting or cleanup', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { created.push(spec); return { sessionId: spec.sessionId } },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments'
          && url.searchParams.get('requestId') === 'req_s') {
        response.end(JSON.stringify({
          assignments: [{ assignmentId: 'asg_cancelled', stage: 'CANCELLED' }],
        }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_ASSIGNMENT_CANCELLED')
  assert.equal(created.length, 0)
  assert.equal(prompted.length, 0)
  assert.equal(requests.some(request =>
    request.path === '/moss/web/assignments/asg_cancelled/delivery'), false)
  assert.equal(requests.some(request =>
    request.path === '/moss/web/assignments/asg_cancelled/cancel'), false)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), false)
})

test('server new_session prompt timeout preserves assignment for idempotent retry', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { created.push(spec); return { sessionId: spec.sessionId } },
      async prompt(request) {
        prompted.push(request)
        throw Object.assign(new Error('发送任务超时'), { code: 'E_CONFIRMATION_TIMEOUT' })
      },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({ assignments: [] }))
        return true
      }
      if (request.method === 'POST' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({
          assignment: { assignmentId: 'asg_timeout' }, created: true,
        }))
        return true
      }
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments/asg_timeout') {
        response.end(JSON.stringify({
          assignmentId: 'asg_timeout',
          deliveries: [{ dispatchedAt: '2026-12-24T00:00:00Z' }],
        }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_CONFIRMATION_TIMEOUT')
  assert.equal(created.length, 1)
  assert.equal(prompted.length, 1)
  assert.match(prompted[0].content[0].text, /^【来自主会话｜关联：新建项目会话 会话S】/u)
  assert.equal(prompted[0].content[0].text.includes('在服务器执行任务'), true)
  const deliveries = requests.filter(request =>
    request.path === '/moss/web/assignments/asg_timeout/delivery')
  assert.equal(deliveries.length, 1)
  assert.equal(deliveries[0].body.action, 'dispatched')
  assert.equal(requests.some(request =>
    request.path === '/moss/web/assignments/asg_timeout/cancel'), false)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), false)
})

test('server new_session pre-prompt failure cancels assignment and marks spawn failed', async t => {
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { return { sessionId: spec.sessionId } },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({ assignments: [] }))
        return true
      }
      if (request.method === 'POST' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({
          assignment: { assignmentId: 'asg_fail' }, created: true,
        }))
        return true
      }
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments/asg_fail') {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify({ error: 'E_INTERNAL', message: 'detail unavailable' }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_ASSIGNMENT_CANCELLED')
  assert.equal(prompted.length, 0)
  const deliveries = requests.filter(request =>
    request.path === '/moss/web/assignments/asg_fail/delivery')
  assert.equal(deliveries.some(request => request.body?.action === 'failed'), true)
  assert.equal(requests.some(request =>
    request.path === '/moss/web/assignments/asg_fail/cancel'), true)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), true)
})

test('control transport failure reports E_CONFIRMATION_UNKNOWN', async t => {
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    routes: (request, url, parsed, response) => {
      if (request.method === 'GET' && url.pathname === '/moss/web/tasks/t_server') {
        request.socket.destroy()
        return true
      }
      return baseServerRoutes(request, url, parsed, response)
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_CONFIRMATION_UNKNOWN')
})

test('server new_session retry does not clean up existing assignment when detail read fails', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { created.push(spec); return { sessionId: spec.sessionId } },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments'
          && url.searchParams.get('requestId') === 'req_s') {
        response.end(JSON.stringify({
          assignments: [{ assignmentId: 'asg_running', stage: 'RUNNING' }],
        }))
        return true
      }
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments/asg_running') {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify({ error: 'E_INTERNAL', message: 'detail unavailable' }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_INTERNAL')
  assert.equal(created.length, 0)
  assert.equal(prompted.length, 0)
  assert.equal(requests.some(request =>
    request.path === '/moss/web/assignments/asg_running/delivery'), false)
  assert.equal(requests.some(request =>
    request.path === '/moss/web/assignments/asg_running/cancel'), false)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), false)
})

test('server new_session retry lookup failure does not end existing session', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { created.push(spec); return { sessionId: spec.sessionId } },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments') {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify({ error: 'E_INTERNAL', message: 'lookup unavailable' }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_INTERNAL')
  assert.equal(created.length, 0)
  assert.equal(prompted.length, 0)
  assert.equal(requests.some(request =>
    request.path.startsWith('/moss/web/assignments/') && request.path !== '/moss/web/assignments'), false)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), false)
})

test('server new_session create failure cleans reserved session and reports retryable failure', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) {
        created.push(spec)
        throw new Error('create boom')
      },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({ assignments: [] }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_ASSIGNMENT_CANCELLED')
  assert.equal(result.errorMessage, 'create boom')
  assert.equal(created.length, 1)
  assert.equal(prompted.length, 0)
  assert.equal(requests.some(request => request.path.startsWith('/moss/web/assignments/')), false)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), true)
})

test('server new_session create mismatch cleans reserved session and keeps mismatch code', async t => {
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create() { return { sessionId: 's_other' } },
      async prompt() { return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({ assignments: [] }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_SPAWN_ID_MISMATCH')
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), true)
})

test('server new_session beginAssignment failure cleans reserved session', async t => {
  const created = []
  const prompted = []
  const { requests, stop } = await startPlugin({
    claims: [serverClaim()],
    sessionController: {
      async create(spec) { created.push(spec); return { sessionId: spec.sessionId } },
      async prompt(request) { prompted.push(request); return { accepted: true } },
    },
    routes: (request, url, parsed, response) => {
      if (baseServerRoutes(request, url, parsed, response)) return true
      if (request.method === 'GET' && url.pathname === '/moss/web/assignments') {
        response.end(JSON.stringify({ assignments: [] }))
        return true
      }
      if (request.method === 'POST' && url.pathname === '/moss/web/assignments') {
        response.writeHead(500, { 'Content-Type': 'application/json' })
        response.end(JSON.stringify({ error: 'E_INTERNAL', message: 'create assignment failed' }))
        return true
      }
      return false
    },
  })
  t.after(stop)
  await waitFor(() => requests.some(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result'), 'result')

  const result = requests.find(request =>
    request.path === '/moss/web/confirmations/cp_s/execution-result').body
  assert.equal(result.status, 'FAILED')
  assert.equal(result.errorCode, 'E_ASSIGNMENT_CANCELLED')
  assert.equal(created.length, 1)
  assert.equal(prompted.length, 0)
  assert.equal(requests.some(request => request.path === '/moss/web/task/spawn-failed'), true)
})
