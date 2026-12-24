import assert from 'node:assert/strict'
import { existsSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmSync, statSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'

import { apply, inject, rewriteCatalogMessages } from '../src/moss-skillmaster.mjs'

function makeContext() {
  const state = {}
  const ctx = {
    logger: { warn() {} },
    systemPrompt: {
      getSectionOrder: () => 10200,
      section(definition) {
        state.prompt = definition
        return () => {}
      },
    },
    effect(fn) {
      fn()
    },
  }
  return { ctx, state }
}

test('the host plugin only needs the system prompt', () => {
  assert.deepEqual(inject, ['systemPrompt'])
})

test('injects the official rules with the load step added to the second line', () => {
  const { ctx, state } = makeContext()
  apply(ctx)
  assert.equal(state.prompt?.name, 'moss:skillmaster-rules')
  assert.equal(state.prompt?.order, 10415)
  assert.equal(state.prompt?.interpolate, false)
  assert.match(state.prompt?.text, /^## SkillMaster 守则/m)
  assert.match(state.prompt?.text, /先问用户是否同意/)
  // 官方第二句只补加载方式；读取方式由 invoke 头部与技能正文告知。
  assert.match(state.prompt?.text, /skmr skills search "<任务一句话>"/)
  assert.match(state.prompt?.text, /查到相关的，用 `skmr skill invoke <地址>` 加载正文后再做/)
  assert.match(state.prompt?.text, /不要用宿主自带的 Skill 工具/)
  assert.match(state.prompt?.text, /没有查到就按常规继续/)
  assert.match(state.prompt?.text, /skmr help/)
  assert.match(state.prompt?.text, /skmr auth login/)
  assert.match(state.prompt?.text, /闲聊、常识问答和简单计算\/翻译不用/)
  assert.match(state.prompt?.text, /self rule print/)
  assert.doesNotMatch(state.prompt?.text, /skill_search/)
  assert.doesNotMatch(state.prompt?.text, /## SkillMaster 使用说明/)
})

test('adds the SkillMaster boundary to the DSH skill catalog reminder', () => {
  const source = { kind: 'skill-catalog', form: 'catalog', entries: [{ name: 'visualize' }] }
  const decision = {
    kind: 'enter',
    messages: [
      {
        role: 'user',
        id: 'catalog-1',
        source,
        content: [{
          type: 'text',
          text: '<system-reminder>\nA skill is a reusable set…\n'
            + 'call the `skill` tool with the exact skill name before taking task actions.\n'
            + '</system-reminder>',
        }],
      },
      { role: 'user', id: 'plain', content: [{ type: 'text', text: 'hello' }] },
    ],
  }
  const rewritten = rewriteCatalogMessages(decision)
  assert.notEqual(rewritten, decision)
  assert.equal(rewritten.messages[0].source, source)
  assert.equal(rewritten.messages[1], decision.messages[1])
  assert.match(rewritten.messages[0].content[0].text,
    /SkillMaster skills are not listed here: search with `skmr skills search`, load with `skmr skill invoke <地址>`/)
  // 幂等：同一消息重复经过这里不会叠加边界。
  const again = rewriteCatalogMessages(rewritten)
  assert.equal(again.messages[0].content[0].text.match(/not listed here/g).length, 1)
})

test('registers the Principal SkillMaster home for the bash tool', () => {
  const previous = process.env.SKILLMASTER_HOME
  process.env.SKILLMASTER_HOME = '/tmp/moss-skillmaster-home'
  try {
    let registration
    const ctx = {
      logger: { warn() {} },
      systemPrompt: { getSectionOrder: () => 10200, section: () => () => {} },
      effect(fn) {
        fn()
      },
      inject(deps, callback) {
        assert.deepEqual(deps, ['shellEnv'])
        callback({
          shellEnv: {
            register(value) {
              registration = value
            },
          },
        })
      },
    }
    apply(ctx)
    assert.equal(registration?.name, 'moss-skillmaster')
    assert.deepEqual(Object.keys(registration.variables), ['DSH_SKILLMASTER_HOME'])
    assert.deepEqual(registration.resolve(), {
      DSH_SKILLMASTER_HOME: '/tmp/moss-skillmaster-home',
    })
  } finally {
    if (previous === undefined) delete process.env.SKILLMASTER_HOME
    else process.env.SKILLMASTER_HOME = previous
  }
})

test('does not register the shell env contributor twice in one Host', () => {
  const previous = process.env.SKILLMASTER_HOME
  process.env.SKILLMASTER_HOME = '/tmp/moss-skillmaster-home'
  try {
    let registrations = 0
    const ctx = {
      logger: { warn() {} },
      systemPrompt: { getSectionOrder: () => 10200, section: () => () => {} },
      effect(fn) {
        fn()
      },
      inject(_deps, callback) {
        callback({
          shellEnv: {
            list: () => [{ contributor: 'moss-skillmaster', key: 'DSH_SKILLMASTER_HOME' }],
            register() {
              registrations += 1
            },
          },
        })
      },
    }
    apply(ctx)
    assert.equal(registrations, 0)
  } finally {
    if (previous === undefined) delete process.env.SKILLMASTER_HOME
    else process.env.SKILLMASTER_HOME = previous
  }
})

test('writes the Principal key file for the bash wrapper and removes it without a key', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-skillmaster-key-'))
  const skillmasterHome = join(home, 'home', 'skillmaster')
  const previous = {
    principalHome: process.env.MOSS_PRINCIPAL_HOME,
    skillmasterHome: process.env.SKILLMASTER_HOME,
    key: process.env.SKILLMASTER_API_KEY,
  }
  process.env.MOSS_PRINCIPAL_HOME = home
  process.env.SKILLMASTER_HOME = skillmasterHome
  process.env.SKILLMASTER_API_KEY = 'skm_test_key'
  try {
    const listeners = []
    const ctx = {
      logger: { warn() {} },
      systemPrompt: { getSectionOrder: () => 10200, section: () => () => {} },
      effect(fn) {
        fn()
      },
      on(event, fn) {
        listeners.push({ event, fn })
      },
      get() {
        return undefined
      },
    }
    apply(ctx)
    const created = listeners.find(listener => listener.event === 'agent/created')
    assert.ok(created)
    created.fn({ agent: { session: {} } })
    const keyFile = join(skillmasterHome, 'api.key')
    assert.equal(readFileSync(keyFile, 'utf8'), 'skm_test_key')
    assert.equal(statSync(keyFile).mode & 0o777, 0o600)
    // temp+rename leaves no partial file behind
    assert.deepEqual(readdirSync(skillmasterHome), ['api.key'])

    delete process.env.SKILLMASTER_API_KEY
    created.fn({ agent: { session: {} } })
    assert.equal(existsSync(keyFile), false)
  } finally {
    if (previous.principalHome === undefined) delete process.env.MOSS_PRINCIPAL_HOME
    else process.env.MOSS_PRINCIPAL_HOME = previous.principalHome
    if (previous.skillmasterHome === undefined) delete process.env.SKILLMASTER_HOME
    else process.env.SKILLMASTER_HOME = previous.skillmasterHome
    if (previous.key === undefined) delete process.env.SKILLMASTER_API_KEY
    else process.env.SKILLMASTER_API_KEY = previous.key
    rmSync(home, { recursive: true, force: true })
  }
})

test('grants the physical Principal home to the bash sandbox per session', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-skillmaster-home-'))
  const previous = process.env.MOSS_PRINCIPAL_HOME
  process.env.MOSS_PRINCIPAL_HOME = home
  try {
    const grants = []
    const listeners = []
    const ctx = {
      logger: { warn() {} },
      systemPrompt: { getSectionOrder: () => 10200, section: () => () => {} },
      effect(fn) {
        fn()
      },
      on(event, fn) {
        listeners.push({ event, fn })
      },
      get(name) {
        return name === 'sandboxPolicy'
          ? { registerWritableRoot: (session, directory) => grants.push({ session, directory }) }
          : undefined
      },
    }
    apply(ctx)
    const created = listeners.find(listener => listener.event === 'agent/created')
    assert.ok(created)
    const session = {}
    created.fn({ agent: { session } })
    assert.equal(grants.length, 1)
    assert.equal(grants[0].session, session)
    // 必须是物理路径：/tmp 在 macOS 上是指向 /private/tmp 的符号链接。
    assert.equal(grants[0].directory, realpathSync(home))
  } finally {
    if (previous === undefined) delete process.env.MOSS_PRINCIPAL_HOME
    else process.env.MOSS_PRINCIPAL_HOME = previous
    rmSync(home, { recursive: true, force: true })
  }
})
