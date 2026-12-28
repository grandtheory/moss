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

test('bridge assistant text also filters reasoning from parts arrays', () => {
  assert.equal(assistantText({
    parts: [
      { type: 'reasoning', text: 'hidden thought' },
      { type: 'text', text: '可见' },
      { type: 'text', text: '结果' },
    ],
  }), '可见结果');
  assert.equal(assistantText({ parts: [{ type: 'reasoning', text: 'hidden only' }] }), undefined);
  assert.equal(assistantText(null), undefined);
});
