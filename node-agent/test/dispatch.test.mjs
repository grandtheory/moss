import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { NodeAgent } from '../src/node-agent.mjs';

test('dispatch persists sessionDir and hands the assignment to the bridge', async () => {
  const mossHome = fs.mkdtempSync(path.join(os.tmpdir(), 'moss-node-dispatch-'));
  fs.mkdirSync(path.join(mossHome, 'projects', 'demo'), { recursive: true });
  const meta = new Map();
  const inserted = [];
  const sent = [];
  const submitted = [];
  try {
    const agent = new NodeAgent({
      runtimeDir: path.join(os.tmpdir(), 'moss-node-dispatch-runtime'),
      config: { mossHome, portalUrl: 'http://localhost' },
      skipDsh: true,
      startDshProcess: false,
      ledger: {
        command: () => null,
        insertCommand: frame => {
          inserted.push(frame);
          return { duplicate: false, persistedAt: '2026-12-28T00:00:00Z' };
        },
        setMeta: (key, value) => meta.set(key, value),
      },
      bridge: {
        submitCommand: async command => { submitted.push(command); return { ok: true }; },
      },
    });
    agent.nodeId = 'nd_test';
    agent.send = frame => sent.push(frame);
    const frame = {
      protocol: 'moss.node.v1',
      type: 'assignment.dispatch',
      commandId: 'cmd_1',
      assignmentId: 'asg_1',
      requestId: 'req_1',
      messageId: 'msg_1',
      nodeId: 'nd_test',
      sessionId: 's_1',
      projectDir: 'projects/demo',
      projectTitle: 'demo',
      envelope: {
        schema: 'moss.agent.v1',
        kind: 'ASSIGNMENT',
        parts: [{ type: 'text', text: 'hello' }],
        metadata: {
          assignmentId: 'asg_1',
          requestId: 'req_1',
          messageId: 'msg_1',
          nodeId: 'nd_test',
        },
      },
    };
    await agent.handleDispatch(frame);
    assert.equal(inserted.length, 1);
    assert.equal(sent.at(-1)?.type, 'assignment.accepted');
    assert.equal(meta.get('session:s_1'), '1');
    assert.equal(meta.get('sessionDir:s_1'), 'projects/demo');
    assert.equal(submitted.length, 1);
    assert.equal(submitted[0].type, 'assignment.dispatch');
    assert.equal(submitted[0].payload.projectDir, 'projects/demo');
  } finally {
    fs.rmSync(mossHome, { recursive: true, force: true });
  }
});
