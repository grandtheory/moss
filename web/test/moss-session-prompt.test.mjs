import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import { apply, inject, name, PROMPT_TEXTS } from '../src/moss-session-prompt.mjs'

function fakeContext({
  role,
  roleThrows = false,
  sectionThrows = false,
  orderThrows = false,
  base = 10200,
} = {}) {
  const sections = []
  const logs = []
  const ctx = {
    logger: {
      warn: message => logs.push(message),
      debug: message => logs.push(message),
    },
    systemPrompt: {
      getSectionOrder(section) {
        if (orderThrows) throw new Error('order unavailable')
        return section === 'DEPLOYMENT_PERSONA_SUFFIX' ? base : 0
      },
      section(definition) {
        if (sectionThrows) throw new Error('section unavailable')
        sections.push(definition)
        return () => {}
      },
    },
    get(service) {
      if (service !== 'mossRole') return undefined
      return {
        roleOfSession() {
          if (roleThrows) throw new Error('role lookup failed')
          return role
        },
      }
    },
    effect(factory) {
      return factory()
    },
  }
  return { ctx, sections, logs }
}

function applyWith(options) {
  const fake = fakeContext(options)
  apply(fake.ctx)
  return fake
}

function section(fake, sectionName) {
  const found = fake.sections.find(entry => entry.name === sectionName)
  assert.ok(found, `${sectionName} registered`)
  return found
}

test('registers as a Moss plugin with systemPrompt only', () => {
  assert.equal(name, 'moss-session-prompt')
  assert.deepEqual(inject, ['systemPrompt'])
})

test('registers common and role sections after the stock persona', () => {
  const fake = applyWith({ role: 'MAIN' })
  assert.equal(fake.sections.length, 2)
  assert.deepEqual(fake.sections.map(entry => entry.name).sort(),
    ['moss:session-common', 'moss:session-role'])
  for (const entry of fake.sections) {
    assert.equal(entry.interpolate, false)
  }
  assert.equal(section(fake, 'moss:session-common').order, 10300)
  assert.equal(section(fake, 'moss:session-role').order, 10400)
})

test('falls back to the default persona order when placement is unavailable', () => {
  const fake = applyWith({ role: 'MAIN', orderThrows: true })
  assert.equal(section(fake, 'moss:session-common').order, 10300)
  assert.equal(section(fake, 'moss:session-role').order, 10400)
})

test('common layer carries language, answer contract, exceptions, and delivery rules', () => {
  const fake = applyWith({ role: 'MAIN' })
  const text = section(fake, 'moss:session-common').text
  assert.match(text, /跟随用户最新一条消息的语言/)
  assert.match(text, /第一句就是结论/)
  assert.match(text, /简单问题 1–3 句/)
  assert.match(text, /复杂任务不超过 8 行/)
  assert.match(text, /最多 3 条依据/)
  assert.match(text, /例外（保留完整内容）/)
  assert.match(text, /报错或失败测试/)
  assert.match(text, /结束前自检/)
  assert.match(text, /未验证/)
  assert.match(text, /不要绕过授权/)
})

test('MAIN layer covers projects, delegation, and self-containment', () => {
  const fake = applyWith({ role: 'MAIN' })
  const text = section(fake, 'moss:session-role').text({ session: {} })
  assert.match(text, /你的角色：主会话（MAIN）/)
  assert.match(text, /task_get/)
  assert.match(text, /task_spawn/)
  assert.match(text, /agent_spawn/)
  assert.match(text, /brief 必须自包含/)
  assert.match(text, /先判断形态/)
  assert.match(text, /直接回答，不建项目/)
  assert.match(text, /不值得建项目/)
  assert.match(text, /拿不准时先问用户/)
  assert.match(text, /没有 result_submit/)
  assert.doesNotMatch(text, /调用 result_submit/)
  assert.doesNotMatch(text, /(使用|调用|通过)\s*(subagent(_fork)?|workflow)/)
})

test('WORKER layer requires the result pack and hides project management', () => {
  const fake = applyWith({ role: 'WORKER' })
  const text = section(fake, 'moss:session-role').text({ session: {} })
  assert.match(text, /你的角色：项目会话（WORKER）/)
  assert.match(text, /调用 result_submit/)
  assert.match(text, /不超过 100 字/)
  assert.match(text, /看不到 task_create/)
  assert.match(text, /拆成若干边界清楚的并行子任务/)
  assert.match(text, /汇总并写进结果包/)
  assert.match(text, /每个子任务的 brief 必须自包含/)
  assert.match(text, /不能把整件事原样转给一个子代理/)
  assert.doesNotMatch(text, /(使用|调用|通过)\s*(subagent(_fork)?|workflow)/)
  const taskMentions = text.split('\n')
    .filter(line => /task_(create|update|spawn)/.test(line))
  assert.equal(taskMentions.length, 1)
  assert.match(taskMentions[0], /^\- 项目会话不做项目管理：看不到/)
})

test('SUBAGENT layer has an output contract and no Moss management tools', () => {
  const fake = applyWith({ role: 'SUBAGENT' })
  const text = section(fake, 'moss:session-role').text({ session: {} })
  assert.match(text, /你的角色：子代理（SUBAGENT）/)
  assert.match(text, /做了什么 \/ 关键证据 \/ 未决问题/)
  assert.match(text, /不要向用户提问/)
  assert.doesNotMatch(text, /agent_spawn|task_spawn|result_submit/)
})

test('an unknown role leaves only the common layer', () => {
  const fake = applyWith({ role: undefined })
  assert.equal(section(fake, 'moss:session-role').text({ session: {} }), '')
  assert.ok(section(fake, 'moss:session-common').text.length > 0)
})

test('a missing role service degrades to the common layer and warns once', () => {
  const fake = applyWith({ role: 'MAIN' })
  fake.ctx.get = () => undefined
  assert.equal(section(fake, 'moss:session-role').text({ session: {} }), '')
  assert.match(fake.logs.join('\n'), /mossRole 不可用/)
  section(fake, 'moss:session-role').text({ session: {} })
  assert.equal(fake.logs.filter(line => /mossRole 不可用/.test(line)).length, 1)
})

test('prototype keys are not treated as roles', () => {
  const fake = applyWith({ role: 'constructor' })
  assert.equal(section(fake, 'moss:session-role').text({ session: {} }), '')
})

test('prompt texts stay byte-for-byte in sync with prompts.md', () => {
  const doc = readFileSync(
    new URL('../../docs/versions/v24-prompt-layers/prompts.md', import.meta.url),
    'utf8')
  const blocks = [...doc.matchAll(/```text\n([\s\S]*?)\n```/g)]
    .map(match => match[1])
  for (const [key, text] of Object.entries(PROMPT_TEXTS)) {
    const heading = text.split('\n')[0]
    const matches = blocks.filter(block => block.startsWith(heading))
    assert.equal(matches.length, 1, `${key} block count in prompts.md`)
    assert.equal(matches[0], text, `${key} block differs from prompts.md`)
  }
})

test('a failing role lookup does not escape the assembly', () => {
  const fake = applyWith({ role: 'MAIN', roleThrows: true })
  assert.equal(section(fake, 'moss:session-role').text({ session: {} }), '')
  assert.match(fake.logs.join('\n'), /role lookup failed/)
})

test('a failing section registration is logged and does not throw', () => {
  const fake = applyWith({ role: 'MAIN', sectionThrows: true })
  assert.equal(fake.sections.length, 0)
  assert.match(fake.logs.join('\n'), /section unavailable/)
})
