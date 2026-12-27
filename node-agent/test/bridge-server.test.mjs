import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createBridgeServer } from '../src/bridge-server.mjs';

const auth = (token) => ({ Authorization: `Bearer ${token}` });

test('bridge rejects missing bearer token and serves ready/health', async () => {
  const bridge = createBridgeServer({ token: 'secret-token' });
  await bridge.start();
  try {
    const unauth = await fetch(`${bridge.url}/bridge/health`);
    assert.equal(unauth.status, 401);
    const ready = await fetch(`${bridge.url}/bridge/ready`, {
      method: 'POST', headers: { ...auth('secret-token'), 'Content-Type': 'application/json' },
      body: JSON.stringify({ hostReady: true }),
    });
    assert.equal(ready.status, 200);
    assert.equal(bridge.isPluginReady(), true);
    const health = await fetch(`${bridge.url}/bridge/health`, { headers: auth('secret-token') });
    assert.equal((await health.json()).hostReady, true);
  } finally { await bridge.stop(); }
});

test('bridge delivers commands and resolves results', async () => {
  const bridge = createBridgeServer({ token: 't' });
  await bridge.start();
  try {
    const submitted = bridge.submitCommand({
      commandId: 'cmd_1', type: 'session.ensure', payload: { sessionId: 's_1' },
    });
    const next = await fetch(`${bridge.url}/bridge/commands/next?waitMs=100`, { headers: auth('t') });
    assert.equal(next.status, 200);
    const command = await next.json();
    assert.equal(command.commandId, 'cmd_1');
    const result = await fetch(`${bridge.url}/bridge/results/cmd_1`, {
      method: 'POST', headers: { ...auth('t'), 'Content-Type': 'application/json' },
      body: JSON.stringify({ ok: true, sessionId: 's_1', created: true }),
    });
    assert.equal(result.status, 200);
    assert.deepEqual(await submitted, { ok: true, sessionId: 's_1', created: true });
  } finally { await bridge.stop(); }
});

test('bridge forwards events in order', async () => {
  const bridge = createBridgeServer({ token: 't' });
  await bridge.start();
  const seen = [];
  bridge.onEvent(event => seen.push(event));
  try {
    const response = await fetch(`${bridge.url}/bridge/events`, {
      method: 'POST', headers: { ...auth('t'), 'Content-Type': 'application/json' },
      body: JSON.stringify({ type: 'turn/start', turn: 1 }),
    });
    assert.equal(response.status, 200);
    assert.deepEqual(seen, [{ type: 'turn/start', turn: 1 }]);
  } finally { await bridge.stop(); }
});
