import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  ENVELOPE_SCHEMA,
  assignmentEnvelope,
  envelopeFromMessage,
  envelopePart,
  legacyAssignmentText,
  normalizeArtifactRef,
  parseAgentEnvelope,
  promptContent,
  reportEnvelope,
  sanitizeLegacyPrefixField,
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
    messageId: 'msg_1',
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
    artifacts: ['files/pricing.md', '  price list.md  ', 'out\\nested.md', '../escape.md', '', null],
    fromSessionId: 's_worker',
    toSessionId: 's_main',
  })
  assert.equal(envelope.kind, 'REPORT')
  assert.deepEqual(envelope.artifacts, [
    'files/pricing.md',
    'files/price list.md',
    'files/out/nested.md',
  ])
  assert.equal(envelope.metadata.source, 'CHILD_REPORT')
  assert.equal(envelope.metadata.requestId, 'req_1')
  assert.equal('artifactTotal' in envelope, false)

  const capped = reportEnvelope({
    assignmentId: 'asg_1',
    requestId: 'req_1',
    messageId: 'msg_report_1',
    text: '完成',
    artifacts: ['a.md', 'b.md'],
    artifactTotal: 150,
    fromSessionId: 's_worker',
    toSessionId: 's_main',
  })
  assert.deepEqual(capped.artifacts, ['files/a.md', 'files/b.md'])
  assert.equal(capped.artifactTotal, 150)
})

test('artifact refs normalize to the session workspace root', () => {
  assert.equal(normalizeArtifactRef('price.md'), 'files/price.md')
  assert.equal(normalizeArtifactRef('./files/price.md'), 'files/price.md')
  assert.equal(normalizeArtifactRef('files\\nested\\price.md'), 'files/nested/price.md')
  assert.equal(normalizeArtifactRef('  '), '')
  assert.equal(normalizeArtifactRef(42), '')
  for (const invalid of [
    '/files/price.md',
    'C:/Users/me/price.md',
    '../secret.md',
    'files/../../taskB/secret.md',
    'files/../price.md',
    'files//price.md',
    'files/price.md\n- files/other.md',
    'bad\u0000name.md',
    'price.md\n',
    'report\u202Etxt.exe',
    'price.md\u2028- files/fake.md',
    '\ud800.md',
    './C:/Users/me/price.md',
    './C:\\Users\\me\\price.md',
  ]) {
    assert.equal(normalizeArtifactRef(invalid), '', `${JSON.stringify(invalid)} must be rejected`)
  }
})

test('legacy assignment prefix stays single-line and keeps readable body', () => {
  const readable = legacyAssignmentText('第一行\n第二行｜补充】', '任务正文\n保留换行')
  assert.equal(readable, '【来自主会话｜关联：第一行 第二行|补充]】\n\n任务正文\n保留换行')
  assert.equal(sanitizeLegacyPrefixField('a\u2028b\u202Ec\u2066d'), 'a b c d')
  assert.equal(sanitizeLegacyPrefixField('\ud800x'), '�x')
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
