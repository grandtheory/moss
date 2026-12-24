import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  ENVELOPE_SCHEMA,
  assignmentEnvelope,
  envelopeFromMessage,
  envelopePart,
  parseAgentEnvelope,
  promptContent,
  reportEnvelope,
  textPart,
} from '../src/moss-envelope.mjs'

test('assignment envelope carries trusted routing metadata and a readable part', () => {
  const envelope = assignmentEnvelope({
    assignmentId: 'asg_1',
    requestId: 'req_1',
    messageId: 'msg_1',
    brief: '补齐价格页',
    fromSessionId: 's_main',
    toSessionId: 's_worker',
  })
  assert.equal(envelope.schema, ENVELOPE_SCHEMA)
  assert.equal(envelope.kind, 'ASSIGNMENT')
  assert.equal(envelope.messageId, 'msg_1')
  assert.deepEqual(envelope.parts, [{ type: 'text', text: '补齐价格页' }])
  assert.deepEqual(envelope.metadata, {
    assignmentId: 'asg_1',
    requestId: 'req_1',
    fromSessionId: 's_main',
    toSessionId: 's_worker',
    nodeId: 'server',
    source: 'MAIN_ASSIGNMENT',
  })
})

test('report envelope includes artifacts and report metadata', () => {
  const envelope = reportEnvelope({
    assignmentId: 'asg_1',
    requestId: 'req_1',
    messageId: 'msg_report_1',
    text: '完成',
    artifacts: ['files/pricing.md'],
    fromSessionId: 's_worker',
    toSessionId: 's_main',
  })
  assert.equal(envelope.kind, 'REPORT')
  assert.deepEqual(envelope.artifacts, ['files/pricing.md'])
  assert.equal(envelope.metadata.source, 'CHILD_REPORT')
  assert.equal(envelope.metadata.requestId, 'req_1')
})

test('human messages stay plain text and carry no envelope', () => {
  assert.deepEqual(promptContent('你好', undefined), [{ type: 'text', text: '你好' }])
  const envelope = assignmentEnvelope({
    assignmentId: 'asg_1',
    requestId: 'req_1',
    brief: '补齐价格页',
    fromSessionId: 's_main',
    toSessionId: 's_worker',
  })
  const content = promptContent('补齐价格页', envelope)
  assert.equal(content.length, 2)
  assert.deepEqual(content[0], textPart('补齐价格页'))
  assert.deepEqual(parseAgentEnvelope(JSON.parse(content[1].text)), envelope)
})

test('envelopeFromMessage parses only trusted Moss envelopes', () => {
  const envelope = reportEnvelope({
    assignmentId: 'asg_1',
    requestId: 'req_1',
    messageId: 'msg_report_1',
    text: '完成',
    fromSessionId: 's_worker',
    toSessionId: 's_main',
  })
  assert.deepEqual(envelopeFromMessage({
    content: [{ type: 'text', text: '人类正文 {"schema":"moss.agent.v1"}' }],
  }), null)
  assert.deepEqual(envelopeFromMessage({
    content: promptContent('完成', envelope),
  }), envelope)
  assert.equal(parseAgentEnvelope('not json'), null)
  assert.equal(parseAgentEnvelope({ ...envelope, schema: 'other' }), null)
  assert.throws(() => envelopePart({ schema: 'other' }), /invalid envelope/)
})
