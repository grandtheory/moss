import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  GUIDANCE, apply, inject, name,
} from '../src/moss-visualize-guidance.mjs'

test('the visualizer guidance is a system-prompt section, not a role prompt', () => {
  assert.equal(name, 'moss-visualize-guidance')
  assert.deepEqual(inject, ['systemPrompt'])
})

test('the guidance keeps the when and placement rules, not the tool contract', () => {
  for (const phrase of [
    '图放在结论之后',
    '`visualize`',
    '2–3 张卡片',
    '并排比较用 `wide`',
    '用 `page`',
    '解释原理',
    '纯事实查询',
    '项目提示词或用户明确要求纯文字',
    '文档是文件',
    '以 `visualize` skill 为准',
  ]) {
    assert.ok(GUIDANCE.includes(phrase), `missing: ${phrase}`)
  }
  // The fragment contract lives in the Moss visualize skill, not here.
  for (const phrase of ['mode: "page"', 'action: "update"', 'Mermaid', 'result_submit', '40 行']) {
    assert.ok(!GUIDANCE.includes(phrase), `should have moved to the skill: ${phrase}`)
  }
})

test('apply registers a role-aware moss:visualize section after the persona suffix', () => {
  const registered = []
  const ctx = {
    effect: run => run(),
    get: () => ({ roleOfSession: () => 'MAIN' }),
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
  assert.equal(typeof registered[0].text, 'function')
  assert.equal(registered[0].text({ session: { header: {} } }), GUIDANCE)
})

test('subagents get no card guidance', () => {
  const registered = []
  const ctx = {
    effect: run => run(),
    get: () => ({ roleOfSession: () => 'SUBAGENT' }),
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

  assert.equal(registered[0].text({ session: { header: {} } }), '')
  assert.equal(registered[0].text({ session: { header: { origin: 'subagent' } } }), '')
  assert.equal(registered[0].text({ session: { header: { agentPreset: 'moss-subagent' } } }), '')
})
