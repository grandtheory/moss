import test from 'node:test';
import assert from 'node:assert/strict';
import { assistantText } from '../plugins/moss-node-bridge.mjs';

test('bridge assistant text only keeps text blocks, never reasoning', () => {
  const text = assistantText({
    content: [
      { type: 'reasoning', text: 'internal plan' },
      { type: 'tool-call', name: 'bash', arguments: {} },
      { type: 'text', text: '你好' },
      { type: 'text', text: '有什么可以帮你？' },
    ],
  });
  assert.equal(text, '你好有什么可以帮你？');
});

test('bridge assistant text falls back to string content', () => {
  assert.equal(assistantText({ content: '纯文本' }), '纯文本');
  assert.equal(assistantText({ content: [{ type: 'reasoning', text: 'only thought' }] }), undefined);
});
