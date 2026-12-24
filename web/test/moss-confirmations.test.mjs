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

function fakeContext() {
  const services = new Map()
  const effects = []
  const prompts = []
  services.set('sessionController', {
    async create(spec) { return { sessionId: spec.sessionId } },
    async prompt(request, signal) { prompts.push({ request, signal }); return { accepted: true } },
  })
  services.set('workspaceRegistry', {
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
    assert.deepEqual(ensure.body, { sessionId: 's_prop_1' })
    const dispatch = requests.find(request =>
      request.path === '/moss/web/assignments/local-dispatch')
    assert.equal(dispatch.body.actorSessionId, 's_main')
    assert.equal(dispatch.body.targetSessionId, 's_prop_1')
    assert.equal(dispatch.body.mode, 'continue')
    assert.equal(dispatch.body.brief, '先调研再写结论')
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
