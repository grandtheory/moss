import assert from 'node:assert/strict'
import { test } from 'node:test'

import { promptContent } from '../plugins/moss-node-bridge.mjs'

test('promptContent returns DSH content parts array with readable text and envelope', () => {
  const envelope = {
    schema: 'moss.agent.v1',
    kind: 'ASSIGNMENT',
    messageId: 'msg_1',
    parts: [{ type: 'text', text: '第一段' }, { type: 'text', text: '第二段' }],
    metadata: { assignmentId: 'asg_1' },
  }
  const content = promptContent(envelope)
  assert.equal(Array.isArray(content), true)
  assert.equal(content.length, 2)
  assert.deepEqual(content[0], { type: 'text', text: '第一段\n\n第二段' })
  assert.equal(content[1].type, 'text')
  assert.deepEqual(JSON.parse(content[1].text), envelope)
})

test('promptContent always returns an array even for empty envelope', () => {
  assert.deepEqual(promptContent(undefined), [{ type: 'text', text: '' }])
})
