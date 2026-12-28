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

test('local session rpc self-heals missing legacy sessionDir from authorized projectDir', async () => {
  const meta = new Map();
  const agent = new NodeAgent({
    runtimeDir: path.join(os.tmpdir(), 'moss-node-request-test'),
    config: { mossHome: '/tmp/moss', portalUrl: 'http://localhost' },
    skipDsh: true,
    startDshProcess: false,
    ledger: {
      getMeta: key => meta.get(key) ?? null,
      setMeta: (key, value) => meta.set(key, value),
    },
    dshRpc: { unary: async (_method, request) => ({ ok: true, value: request }) },
  });
  const sent = [];
  agent.send = frame => sent.push(frame);
  await agent.handleLocalSessionRpc({
    requestId: 'r3',
    sessionId: 's_legacy',
    projectDir: 'projects/demo',
    method: 'state',
    params: { request: { sessionId: 's_legacy' } },
  });
  const result = sent.at(-1);
  assert.equal(result.result.ok, true);
  assert.equal(meta.get('sessionDir:s_legacy'), 'projects/demo');
});

test('local session rpc rejects projectDir that disagrees with ledger binding', async () => {
  const agent = agentWith('s_demo');
  await agent.handleLocalSessionRpc({
    requestId: 'r4',
    sessionId: 's_demo',
    projectDir: 'projects/other',
    method: 'state',
    params: { request: { sessionId: 's_demo' } },
  });
  const result = agent.__sent.at(-1);
  assert.equal(result.result.ok, false);
  assert.equal(result.result.error.code, 'local-session/not-found');
});

test('resolveSessionDir rejects unsafe or mismatched projectDir without touching the ledger', () => {
  const meta = new Map([['sessionDir:s_demo', 'projects/demo']]);
  const writes = [];
  const agent = new NodeAgent({
    runtimeDir: path.join(os.tmpdir(), 'moss-node-request-test'),
    config: { mossHome: '/tmp/moss', portalUrl: 'http://localhost' },
    skipDsh: true,
    startDshProcess: false,
    ledger: {
      getMeta: key => meta.get(key) ?? null,
      setMeta: (key, value) => { writes.push([key, value]); meta.set(key, value); },
    },
  });
  assert.equal(agent.resolveSessionDir('s_demo'), 'projects/demo');
  assert.equal(agent.resolveSessionDir('s_demo', 'projects/demo'), 'projects/demo');
  assert.equal(agent.resolveSessionDir('s_demo', 'projects/other'), null);
  assert.equal(agent.resolveSessionDir('s_missing', '../escape'), null);
  assert.equal(agent.resolveSessionDir('s_missing', '/abs/path'), null);
  assert.equal(agent.resolveSessionDir('s_missing', ''), null);
  assert.deepEqual(writes, []);
  assert.equal(agent.resolveSessionDir('s_new', 'projects/new'), 'projects/new');
  assert.deepEqual(writes, [['sessionDir:s_new', 'projects/new']]);
});
