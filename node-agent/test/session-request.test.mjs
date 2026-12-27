import test from 'node:test';
import assert from 'node:assert/strict';
import os from 'node:os';
import path from 'node:path';
import { NodeAgent } from '../src/node-agent.mjs';

function agentWith(sessionId, result) {
  const sent = [];
  const agent = new NodeAgent({
    runtimeDir: path.join(os.tmpdir(), 'moss-node-request-test'),
    config: { mossHome: '/tmp/moss', portalUrl: 'http://localhost' },
    skipDsh: true,
    startDshProcess: false,
    ledger: {
      getMeta: key => (key === `sessionDir:${sessionId}` ? 'projects/demo' : null),
    },
    dshRpc: { unary: async (_method, request) => ({ ok: true, value: request }) },
  });
  agent.send = frame => sent.push(frame);
  agent.__sent = sent;
  return agent;
}

test('local session rpc accepts address.sessionId for follow-style unary methods', async () => {
  const agent = agentWith('s_demo');
  await agent.handleLocalSessionRpc({
    requestId: 'r1',
    sessionId: 's_demo',
    method: 'page',
    params: { request: { address: { sessionId: 's_demo' }, limit: 10 } },
  });
  const result = agent.__sent.at(-1);
  assert.equal(result.type, 'local.session.rpc.result');
  assert.equal(result.result.ok, true);
});

test('local session rpc still rejects a mismatched session address', async () => {
  const agent = agentWith('s_demo');
  await agent.handleLocalSessionRpc({
    requestId: 'r2',
    sessionId: 's_demo',
    method: 'page',
    params: { request: { address: { sessionId: 's_other' } } },
  });
  const result = agent.__sent.at(-1);
  assert.equal(result.result.ok, false);
  assert.equal(result.result.error.code, 'local-session/invalid-request');
});
