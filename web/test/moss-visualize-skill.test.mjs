import assert from 'node:assert/strict'
import { test } from 'node:test'

import { apply, inject, name } from '../src/moss-visualize-skill/index.mjs'

test('the Moss visualize skill is a skill provider, not a system prompt section', () => {
  assert.equal(name, 'moss-visualize-skill')
  assert.deepEqual(inject, ['skills'])
})

test('the provider overrides the bundled visualize skill and keeps the static contract', async () => {
  let provider
  const ctx = {
    skills: {
      registerProvider: create => {
        provider = create({})
        return () => {}
      },
    },
  }

  apply(ctx)

  assert.equal(provider.name, 'moss-visualize')
  const candidates = await provider.list({})
  assert.equal(candidates.length, 1)
  const [candidate] = candidates
  assert.equal(candidate.name, 'visualize')
  assert.ok(candidate.rank < 600, 'must outrank the bundled skill')
  assert.match(candidate.description, /静态优先/)

  const definition = await provider.get(candidate, {})
  assert.equal(definition.name, 'visualize')
  assert.match(definition.content, /默认静态/)
  assert.match(definition.content, /静态流程图、时序图、架构图、对比图都用卡片/)
  assert.match(definition.content, /fragment 目标 40 行/)
  assert.match(definition.content, /不要用卡片代替文件/)
  assert.doesNotMatch(definition.content, /references\/design\.md/)
  assert.doesNotMatch(definition.content, /emit a fenced Mermaid block and skip the tool/)
})
