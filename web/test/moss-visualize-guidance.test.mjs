import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  GUIDANCE, apply, inject, name,
} from '../src/moss-visualize-guidance.mjs'

test('the visualizer guidance is a system-prompt section, not a role prompt', () => {
  assert.equal(name, 'moss-visualize-guidance')
  assert.deepEqual(inject, ['systemPrompt'])
})

test('the guidance keeps the conclusion-first and multi-card rules', () => {
  for (const phrase of [
    '先给一句结论',
    '`visualize`',
    '2–3 张卡片',
    'mode: "page"',
    'action: "update"',
    'Mermaid',
    '不要向用户提工具名',
    '解释原理',
    '纯事实查询',
    'result_submit',
    '加载 `visualize` skill',
    '回答前自检',
    '静态卡片',
    '40 行',
    '写文档时',
    '图片路径代替聊天卡片',
    'files/figs',
    '不受聊天',
  ]) {
    assert.ok(GUIDANCE.includes(phrase), `missing: ${phrase}`)
  }
})

test('apply registers a moss:visualize section after the persona suffix', () => {
  const registered = []
  const ctx = {
    effect: run => run(),
    logger: { warn() {} },
    systemPrompt: {
      getSectionOrder: () => 10200,
      section: definition => {
        registered.push(definition)
        return () => {}
      },
    },
  }

  apply(ctx)

  assert.equal(registered.length, 1)
  assert.equal(registered[0].name, 'moss:visualize')
  assert.equal(registered[0].order, 10440)
  assert.equal(registered[0].interpolate, false)
  assert.equal(registered[0].text, GUIDANCE)
})
