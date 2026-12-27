import assert from 'node:assert/strict';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { NodeAgent } from '../src/node-agent.mjs';
import { GatewayClient } from '../src/gateway-client.mjs';
import { credentialsPath } from '../src/credentials.mjs';

class FakeWebSocket {
  static instances = [];
  constructor(url) {
    this.url = url;
    this.readyState = 0;
    this.sent = [];
    this.listeners = new Map();
    FakeWebSocket.instances.push(this);
  }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, new Set());
    this.listeners.get(type).add(fn);
  }
  emit(type, event = {}) {
    for (const fn of this.listeners.get(type) ?? []) fn(event);
  }
  open() {
    this.readyState = 1;
    this.emit('open');
  }
  send(text) {
    this.sent.push(JSON.parse(text));
  }
  receive(frame) {
    this.emit('message', { data: JSON.stringify(frame) });
  }
  close(code = 1000, reason = '') {
    if (this.readyState === 3) return;
    this.readyState = 3;
    this.emit('close', { code, reason });
  }
  frames(type) {
    return this.sent.filter(frame => frame.type === type);
  }
}

async function waitFor(predicate, label, timeout = 2000) {
  const start = Date.now();
  while (!predicate()) {
    if (Date.now() - start > timeout) assert.fail(`timed out waiting for ${label}`);
    await new Promise(resolve => setTimeout(resolve, 10));
  }
}

async function setupAgent(overrides = {}) {
  FakeWebSocket.instances = [];
  const runtimeDir = await fsp.mkdtemp(path.join(os.tmpdir(), 'moss-node-runtime-'));
  const mossHome = path.join(runtimeDir, 'Moss');
  await fsp.mkdir(mossHome, { recursive: true });
  const agent = new NodeAgent({
    runtimeDir,
    config: { mossHome, portalUrl: 'http://127.0.0.1:18080' },
    portalUrl: 'http://127.0.0.1:18080',
    pairingCode: 'MOSS-TESTCODE',
    nodeName: 'Test Mac',
    startDshProcess: false,
    WebSocketImpl: FakeWebSocket,
    logger: () => {},
    ...overrides,
  });
  await agent.start();
  await new Promise(resolve => setImmediate(resolve));
  const ws = FakeWebSocket.instances.at(-1);
  ws.open();
  const hello = ws.sent[0];
  assert.equal(hello.type, 'node.hello');
  ws.receive({
    type: 'node.hello.ack', nodeId: 'nd-abcdef123456', nodeToken: 'tok_secret',
    reconnected: false, heartbeatIntervalMs: 10000, offlineAfterMs: 50000,
    minAgentVersion: '0.1.0', minDshVersion: '0.2.3-alpha.2',
  });
  await waitFor(() => agent.nodeId === 'nd-abcdef123456', 'node id');
  return { agent, runtimeDir, mossHome, ws };
}

function dispatchFrame(overrides = {}) {
  return {
    type: 'assignment.dispatch',
    protocol: 'moss.node.v1',
    commandId: 'cmd_asg_1_1',
    assignmentId: 'asg_1',
    requestId: 'req_1',
    messageId: 'msg_1',
    leaseId: 'lease_1',
    nodeId: 'nd-abcdef123456',
    sessionId: 's_local_1',
    createSession: true,
    projectId: 't_1',
    projectTitle: '周报整理',
    projectDir: 'projects/weekly',
    envelope: {
      schema: 'moss.agent.v1',
      kind: 'ASSIGNMENT',
      parts: [{ type: 'text', text: '整理周报' }],
      metadata: {
        assignmentId: 'asg_1', requestId: 'req_1',
        messageId: 'msg_1', nodeId: 'nd-abcdef123456',
      },
    },
    ...overrides,
  };
}

test('GatewayClient sends hello, handles ack, heartbeat and event ack', async () => {
  FakeWebSocket.instances = [];
  const acks = [];
  const rejects = [];
  const client = new GatewayClient({
    portalUrl: 'https://moss.example.com',
    helloProvider: () => ({ protocol: 'moss.node.v1', nodeId: 'nd-1', nodeToken: 't', nodeName: 'Mac', agentVersion: '0.1.0', dshVersion: '0.2.3-alpha.3', mossHome: '/Users/me/Moss' }),
    onEventAck: id => acks.push(id),
    onReject: frame => rejects.push(frame),
    WebSocketImpl: FakeWebSocket,
  });
  client.start();
  const ws = FakeWebSocket.instances[0];
  assert.equal(ws.url, 'wss://moss.example.com/node-gateway');
  ws.open();
  assert.equal(ws.sent[0].type, 'node.hello');
  assert.equal(ws.sent[0].nodeId, 'nd-1');
  ws.receive({ type: 'node.hello.ack', nodeId: 'nd-1', reconnected: true, heartbeatIntervalMs: 60000 });
  assert.equal(client.isOpen(), true);
  ws.receive({ type: 'event.ack', eventId: 'evt_1' });
  assert.deepEqual(acks, ['evt_1']);
  ws.receive({ type: 'node.hello.reject', code: 'E_NODE_REVOKED', message: 'revoked' });
  assert.equal(rejects[0].code, 'E_NODE_REVOKED');
  client.stop();
});

test('pairing ack saves credentials with 0600 and switches hello mode', async () => {
  const { agent, runtimeDir, ws } = await setupAgent();
  try {
    const stat = fs.statSync(credentialsPath(runtimeDir));
    assert.equal(stat.mode & 0o077, 0);
    const saved = JSON.parse(fs.readFileSync(credentialsPath(runtimeDir), 'utf8'));
    assert.equal(saved.nodeId, 'nd-abcdef123456');
    assert.equal(saved.nodeToken, 'tok_secret');
    const hello = agent.helloFrame();
    assert.equal(hello.nodeId, 'nd-abcdef123456');
    assert.equal(hello.nodeToken, 'tok_secret');
    assert.equal('pairingCode' in hello, false);
    assert.equal(ws.url, 'ws://127.0.0.1:18080/node-gateway');
  } finally {
    await agent.stop();
    fs.rmSync(runtimeDir, { recursive: true, force: true });
  }
});

test('dispatch is persisted before accepted, duplicate is idempotent, invalid rejected', async () => {
  const { agent, runtimeDir, mossHome, ws } = await setupAgent();
  try {
    const frame = dispatchFrame();
    await agent.handleFrame(frame);
    const accepted = ws.frames('assignment.accepted');
    assert.equal(accepted.length, 1);
    assert.equal(accepted[0].commandId, 'cmd_asg_1_1');
    assert.equal(accepted[0].duplicate, false);
    assert.equal(accepted[0].nodeId, 'nd-abcdef123456');
    assert.equal(fs.statSync(path.join(mossHome, 'projects/weekly')).isDirectory(), true);
    assert.equal(agent.ledger.command('cmd_asg_1_1').state, 'PERSISTED');

    await agent.handleFrame(frame);
    const duplicate = ws.frames('assignment.accepted').at(-1);
    assert.equal(duplicate.duplicate, true);

    await agent.handleFrame(dispatchFrame({
      commandId: 'cmd_bad', assignmentId: 'asg_bad',
      envelope: { schema: 'moss.agent.v1', kind: 'ASSIGNMENT', parts: [] },
    }));
    const rejected = ws.frames('assignment.rejected').at(-1);
    assert.equal(rejected.code, 'E_ENVELOPE_INVALID');

    await agent.handleFrame(dispatchFrame({
      commandId: 'cmd_dir', projectDir: '../escape',
    }));
    assert.equal(ws.frames('assignment.rejected').at(-1).code, 'E_PROJECT_DIR_TRAVERSAL');
  } finally {
    await agent.stop();
    fs.rmSync(runtimeDir, { recursive: true, force: true });
  }
});

test('probe returns ledger facts and file.list works inside project dir', async () => {
  const { agent, runtimeDir, mossHome, ws } = await setupAgent();
  try {
    await agent.handleFrame(dispatchFrame());
    await fsp.writeFile(path.join(mossHome, 'projects/weekly/report.md'), 'hello');
    await agent.handleFrame({
      type: 'file.list', requestId: 'req_file', nodeId: 'nd-abcdef123456',
      projectId: 't_1', projectDir: 'projects/weekly', path: '',
    });
    const listing = ws.frames('file.list.result').at(-1);
    assert.equal(listing.ok, true);
    assert.equal(listing.entries.some(entry => entry.name === 'report.md'), true);

    await agent.handleFrame({
      type: 'probe', probeId: 'pr_1',
      assignments: [{ assignmentId: 'asg_1', commandId: 'cmd_asg_1_1' }],
    });
    const probe = ws.frames('probe.result').at(-1);
    assert.equal(probe.probeId, 'pr_1');
    assert.equal(probe.entries[0].known, true);
  } finally {
    await agent.stop();
    fs.rmSync(runtimeDir, { recursive: true, force: true });
  }
});

test('bridge events become outbox frames and ack only on event.ack', async () => {
  const { agent, runtimeDir, ws } = await setupAgent();
  try {
    await agent.handleBridgeEvent({
      type: 'turn/start', commandId: 'cmd_asg_1_1', assignmentId: 'asg_1',
      requestId: 'req_1', messageId: 'msg_1', sessionId: 's_local_1', turn: 1,
    });
    await waitFor(() => ws.frames('assignment.started').length === 1, 'started');
    assert.equal(ws.frames('turn.event')[0].event.type, 'turn/start');
    await agent.handleBridgeEvent({
      type: 'turn/end', commandId: 'cmd_asg_1_1', assignmentId: 'asg_1',
      requestId: 'req_1', messageId: 'msg_1', sessionId: 's_local_1',
      turn: 1, reasonKind: 'completed', summary: '完成', artifactRefs: ['files/a.md', '../x'],
    });
    const report = ws.frames('assignment.report').at(-1);
    assert.equal(report.kind, 'ready');
    assert.equal(report.summary, '完成');
    assert.deepEqual(report.artifactRefs, ['files/a.md']);
    assert.ok(agent.ledger.pendingEvents().length > 0);
    for (const frame of ws.frames('assignment.report')) {
      ws.receive({ type: 'event.ack', eventId: frame.eventId });
    }
    const stillPending = agent.ledger.pendingEvents().some(e => e.type === 'assignment.report');
    assert.equal(stillPending, false);
  } finally {
    await agent.stop();
    fs.rmSync(runtimeDir, { recursive: true, force: true });
  }
});

test('local user stop and aborted turn/end map to dropped reports', async () => {
  for (const reasonKind of ['aborted', 'user']) {
    const { agent, runtimeDir, ws } = await setupAgent();
    try {
      await agent.handleBridgeEvent({
        type: 'turn/end', commandId: 'cmd_asg_1_1', assignmentId: 'asg_1',
        requestId: 'req_1', messageId: 'msg_1', sessionId: 's_local_1',
        turn: 1, reasonKind, summary: '已停止',
      });
      const report = ws.frames('assignment.report').at(-1);
      assert.equal(report.kind, 'dropped');
      assert.equal(report.reasonKind, reasonKind);
    } finally {
      await agent.stop();
      fs.rmSync(runtimeDir, { recursive: true, force: true });
    }
  }
});

test('session.ensure calls bridge plugin and returns result', async () => {
  const { agent, runtimeDir, ws } = await setupAgent();
  try {
    const headers = {
      Authorization: `Bearer ${agent.bridge.token}`,
      'Content-Type': 'application/json',
    };
    await fetch(`${agent.bridge.url}/bridge/ready`, {
      method: 'POST', headers, body: JSON.stringify({ hostReady: true }),
    });
    const poll = (async () => {
      let command = null;
      for (let attempt = 0; attempt < 5; attempt += 1) {
        const response = await fetch(`${agent.bridge.url}/bridge/commands/next?waitMs=5000`, {
          headers: { Authorization: `Bearer ${agent.bridge.token}` },
        });
        command = await response.json();
        if (command.type === 'session.snapshot') {
          await fetch(`${agent.bridge.url}/bridge/results/${encodeURIComponent(command.commandId)}`, {
            method: 'POST', headers, body: JSON.stringify({ ok: true }),
          });
          continue;
        }
        break;
      }
      assert.equal(command.type, 'session.ensure');
      await fetch(`${agent.bridge.url}/bridge/results/${encodeURIComponent(command.commandId)}`, {
        method: 'POST', headers,
        body: JSON.stringify({ ok: true, sessionId: command.payload.sessionId, created: true }),
      });
    })();
    await agent.handleFrame({
      type: 'session.ensure', requestId: 'req_ensure', nodeId: 'nd-abcdef123456',
      sessionId: 's_local_2', projectId: 't_2', projectTitle: '项目二',
      projectDir: 'projects/two',
    });
    await poll;
    const result = ws.frames('session.ensure.result').at(-1);
    assert.equal(result.ok, true);
    assert.equal(result.sessionId, 's_local_2');
    assert.equal(result.created, true);
  } finally {
    await agent.stop();
    fs.rmSync(runtimeDir, { recursive: true, force: true });
  }
});
