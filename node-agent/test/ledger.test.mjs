import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { Ledger } from '../src/ledger.mjs';

function tempLedger() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'moss-node-ledger-'));
  return { dir, ledger: new Ledger(path.join(dir, 'ledger.sqlite')) };
}

test('commands are persisted idempotently and survive reopening', () => {
  const { dir, ledger } = tempLedger();
  try {
    const frame = {
      type: 'assignment.dispatch', commandId: 'cmd_1', assignmentId: 'asg_1',
      requestId: 'req_1', messageId: 'msg_1', sessionId: 's_1', envelope: {},
    };
    const first = ledger.insertCommand(frame);
    assert.equal(first.duplicate, false);
    const duplicate = ledger.insertCommand(frame);
    assert.equal(duplicate.duplicate, true);
    assert.equal(ledger.command('cmd_1').state, 'PERSISTED');
    ledger.markDelivered('cmd_1', '2026-12-24T00:00:01Z');
    ledger.markStarted('cmd_1', '2026-12-24T00:00:02Z');
    ledger.markFinished('cmd_1', 'REPORTED', null, '2026-12-24T00:00:03Z');
    ledger.close();
    const reopened = new Ledger(path.join(dir, 'ledger.sqlite'));
    const command = reopened.commandByAssignment('asg_1');
    assert.equal(command.state, 'REPORTED');
    assert.equal(command.startedAt, '2026-12-24T00:00:02Z');
    reopened.close();
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});

test('events stay pending until event.ack', () => {
  const { dir, ledger } = tempLedger();
  try {
    const event = { type: 'assignment.report', eventId: 'evt_1', assignmentId: 'asg_1', kind: 'ready' };
    assert.equal(ledger.addEvent(event).duplicate, false);
    assert.equal(ledger.addEvent(event).duplicate, true);
    assert.equal(ledger.pendingEvents().length, 1);
    ledger.markEventSent('evt_1');
    assert.equal(ledger.pendingEvents().length, 1);
    ledger.ackEvent('evt_1');
    assert.equal(ledger.pendingEvents().length, 0);
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});

test('probe result reports known/unknown states and events', () => {
  const { dir, ledger } = tempLedger();
  try {
    ledger.insertCommand({
      commandId: 'cmd_1', assignmentId: 'asg_1', requestId: 'req_1',
      messageId: 'msg_1', sessionId: 's_1',
    });
    ledger.markDelivered('cmd_1');
    ledger.addEvent({ type: 'assignment.report', eventId: 'evt_r', assignmentId: 'asg_1', kind: 'ready' });
    const result = ledger.buildProbeResult({
      probeId: 'pr_1',
      assignments: [
        { assignmentId: 'asg_1', requestId: 'req_1', commandId: 'cmd_1' },
        { assignmentId: 'asg_missing' },
      ],
    }, 'nd-test');
    assert.equal(result.type, 'probe.result');
    assert.equal(result.nodeId, 'nd-test');
    assert.equal(result.entries[0].known, true);
    assert.equal(result.entries[0].executed, true);
    assert.equal(result.entries[0].eventCount, 1);
    assert.equal(result.entries[0].reportKind, 'ready');
    assert.equal(result.entries[1].known, false);
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});
