import assert from 'node:assert/strict'
import { mkdirSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

import { NodeLedger } from '../lib/ledger.mjs'
import {
  ENVELOPE_SCHEMA, PROTOCOL, isSafeId, isWithinAnyRoot, makeEnvelope,
  validateDispatch, validateEnvelope,
} from '../lib/protocol.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))

function validFrame(overrides = {}) {
  const ids = {
    messageId: 'msg-1', assignmentId: 'asg-1', requestId: 'req-1',
    nodeId: 'node-1', commandId: 'cmd-1', leaseId: 'lease-1',
  }
  const envelope = makeEnvelope({
    messageId: ids.messageId, assignmentId: ids.assignmentId,
    requestId: ids.requestId, nodeId: ids.nodeId, text: 'Reply with exactly: S1_TEST',
  })
  return {
    type: 'assignment.dispatch',
    protocol: PROTOCOL,
    ...ids,
    projectRoot: '/tmp/project-a',
    sessionId: null,
    envelope,
    ...overrides,
  }
}

test('envelope v1 validates required shape and returns text', () => {
  const frame = validFrame()
  assert.equal(frame.envelope.schema, ENVELOPE_SCHEMA)
  assert.equal(validateEnvelope(frame.envelope), 'Reply with exactly: S1_TEST')
  assert.equal(validateDispatch(frame), 'Reply with exactly: S1_TEST')
})

test('envelope v1 rejects wrong schema/kind and missing ids', () => {
  assert.throws(() => validateEnvelope({ ...validFrame().envelope, schema: 'moss.agent.v2' }), /schema/)
  assert.throws(() => validateEnvelope({ ...validFrame().envelope, kind: 'REPORT' }), /kind/)
  const noText = validFrame().envelope
  noText.parts = [{ type: 'image', text: '' }]
  assert.throws(() => validateEnvelope(noText), /no text/)
  assert.equal(isSafeId('asg_1:@/x'), true)
  assert.equal(isSafeId('has space'), false)
})

test('dispatch requires top-level ids to match envelope metadata', () => {
  const frame = validFrame()
  frame.nodeId = 'node-2'
  assert.throws(() => validateDispatch(frame), /do not match/)
  const wrongProto = validFrame({ protocol: 'moss.node.v2' })
  assert.throws(() => validateDispatch(wrongProto), /protocol/)
})

test('allowed roots are resolved and reject traversal/prefix tricks', () => {
  const root = '/tmp/project-a'
  assert.equal(isWithinAnyRoot('/tmp/project-a', [root]), true)
  assert.equal(isWithinAnyRoot('/tmp/project-a/sub', [root]), true)
  assert.equal(isWithinAnyRoot('/tmp/project-ab', [root]), false)
  assert.equal(isWithinAnyRoot('/tmp/project-a/../etc', [root]), false)
  assert.equal(isWithinAnyRoot('/etc', [root]), false)
  assert.equal(isWithinAnyRoot('relative/path', [root]), false)
})

test('ledger command duplicate is idempotent and probe reports state', () => {
  const runtime = path.join(here, '..', '.runtime', `unit-${process.pid}-${Date.now()}`)
  mkdirSync(runtime, { recursive: true })
  const ledger = new NodeLedger(path.join(runtime, 'ledger.sqlite'))
  try {
    const frame = validFrame()
    const first = ledger.recordCommand(frame)
    assert.equal(first.duplicate, false)
    const second = ledger.recordCommand(frame, 'session-should-not-replace')
    assert.equal(second.duplicate, true)
    assert.equal(ledger.stats().commands, 1)
    assert.equal(ledger.nextUndelivered()?.commandId, 'cmd-1')

    ledger.markDelivered('cmd-1')
    ledger.markCommandResult('cmd-1', { ok: true, sessionId: 'sess-1', accepted: true })
    ledger.markStarted('cmd-1', 'sess-1')
    const report = {
      type: 'assignment.report', assignmentId: 'asg-1', commandId: 'cmd-1',
      requestId: 'req-1', messageId: 'msg-1', nodeId: 'node-1',
      sessionId: 'sess-1', kind: 'ready', summary: 'S1_TEST',
    }
    ledger.enqueueEvent(report, `${report.assignmentId}:report`)
    ledger.enqueueEvent(report, `${report.assignmentId}:report`)
    const pending = ledger.pendingEvents()
    assert.equal(pending.length, 1)
    assert.equal(pending[0].eventId, 'asg-1:report')
    ledger.markEventSent(pending[0].eventId)
    assert.equal(ledger.pendingEvents().length, 1)
    ledger.ackEvent(pending[0].eventId)
    assert.equal(ledger.pendingEvents().length, 0)

    ledger.markReported('cmd-1', report)
    const entries = ledger.probeEntries(['asg-1', 'missing'])
    assert.equal(entries[0].state, 'reported')
    assert.equal(entries[0].executed, true)
    assert.equal(entries[0].eventCount, 1)
    assert.equal(entries[0].reportKind, 'ready')
    assert.equal(entries[1].state, 'UNKNOWN')

    const exported = ledger.exportForEvidence()
    assert.equal(exported.commands.length, 1)
    assert.equal(exported.commands[0].assignmentId, 'asg-1')
    assert.equal(exported.commands[0].envelopeMetadata.nodeId, 'node-1')
  } finally {
    ledger.close()
  }
})
