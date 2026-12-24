import assert from 'node:assert/strict'
import { dirname, join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { test } from 'node:test'

const here = dirname(fileURLToPath(import.meta.url))

let module
let spec
const rendered = []
globalThis.window = {
  __ModuleLoader__: {
    load(loaded) {
      spec = loaded
    },
  },
}
try {
  await import(`${pathToFileURL(join(here, '../src/moss-skillmaster-cards/client.js')).href}?t=${Date.now()}`)
  module = spec.factory(name => {
    assert.equal(name, 'react')
    return {
      createElement: (...args) => {
        rendered.push(args)
        return null
      },
    }
  })
} finally {
  delete globalThis.window
}

function applyWithCapture() {
  const state = { definition: undefined, slot: undefined }
  const ctx = {
    uiConversation: {
      events: {
        register(definition) {
          state.definition = definition
        },
      },
    },
    slots: {
      inject: (_name, create) => create(),
      register: (options, component) => {
        state.slot = { options, component }
        return () => {}
      },
    },
  }
  module.apply(ctx)
  return state
}

function callEvent(callId, command, seq = 10) {
  return {
    type: 'tool/call',
    seq,
    data: { callId, name: 'bash', arguments: JSON.stringify({ command }) },
  }
}

function resultEvent(callId, seq = 11, isError = false, text = 'ok') {
  return {
    type: 'tool/result',
    seq,
    data: { message: { source: { callId }, isError, content: [{ type: 'text', text }] } },
  }
}

function startState(definition, event) {
  const match = definition.match(event)
  assert.deepEqual(match, { id: String(event.data.callId), role: 'start' })
  const context = { key: `card:${match.id}`, id: match.id, start: { event } }
  context.state = definition.start(context, { event, location: { kind: 'unresolved' } })
  return context
}

test('registers one chat node definition and its slot', () => {
  const state = applyWithCapture()
  assert.equal(state.definition?.kind, 'moss-skillmaster-card')
  assert.equal(state.definition?.target, 'chat')
  assert.equal(state.slot?.options.name, 'conversation.chat.node')
  assert.equal(state.slot.options.key, 'moss-skillmaster-card')
  assert.equal(typeof state.slot.component, 'function')
  assert.deepEqual(module.inject, ['uiConversation', 'slots'])
})

test('skmr skills search becomes a search card with the query', () => {
  const { definition } = applyWithCapture()
  const context = startState(definition, callEvent('c1', 'skmr skills search "开发规范" --limit 5'))
  assert.equal(context.state.kind, 'search')
  assert.equal(context.state.target, '开发规范')
  assert.equal(context.state.status, 'running')

  const state = definition.update(context, { event: resultEvent('c1', 12) })
  assert.equal(state.status, 'done')
  assert.equal(state.resultSeq, 12)
  context.state = state

  const node = definition.buildViewNode(context)
  assert.equal(node.kind, 'moss-skillmaster-card')
  assert.equal(node.anchorSeq, 12)
  assert.equal(node.visibility, 'visible')
  assert.equal(node.data.target, '开发规范')
})

test('skmr skill invoke becomes a skill card with the address', () => {
  const { definition } = applyWithCapture()
  const context = startState(definition, callEvent('c2', 'skmr skill invoke lijinzhao/code-dev-sop@1.3.0 --yes'))
  assert.equal(context.state.kind, 'invoke')
  assert.equal(context.state.target, 'lijinzhao/code-dev-sop@1.3.0')

  context.state = definition.update(context, { event: resultEvent('c2', 13, true) })
  assert.equal(context.state.status, 'error')
})

test('the invoke card title says SkillMaster, not Skill', () => {
  const state = applyWithCapture()
  const context = startState(state.definition, callEvent('c10', 'skmr skill invoke lijinzhao/web-design'))
  const node = state.definition.buildViewNode(context)
  rendered.length = 0
  state.slot.component({ node })
  // React 先求值子元素再求值父元素；按 className 找到标题那个 span。
  const title = rendered.find(args => args[1]?.className === 'msc-title')
  assert.ok(title)
  assert.equal(title[2], 'SkillMaster')
})

test('flags and quoted separators do not break the card target', () => {
  const { definition } = applyWithCapture()
  const search = startState(definition,
    callEvent('c5', 'skmr skills search --limit 5 "开发规范"'))
  assert.equal(search.state.target, '开发规范')
  const invoke = startState(definition,
    callEvent('c6', 'skmr skill invoke --offset 40 lijinzhao/web-design@1.1.0'))
  assert.equal(invoke.state.target, 'lijinzhao/web-design@1.1.0')
  // 引号里的 & 不能被当成 shell 分隔符；--exclude 的值不是目标。
  const amp = startState(definition, callEvent('c11', 'skmr skills search "R&D 规范"'))
  assert.equal(amp.state.target, 'R&D 规范')
  const excluded = startState(definition,
    callEvent('c12', 'skmr skills search --exclude "旧/名" "开发规范"'))
  assert.equal(excluded.state.target, '开发规范')
})

test('a non-zero bash exit is shown as a failed card', () => {
  const { definition } = applyWithCapture()
  const context = startState(definition, callEvent('c7', 'skmr skills search "开发规范"'))
  context.state = definition.update(context, {
    event: resultEvent('c7', 15, false, '(no output)\n[exit code: 4]'),
  })
  assert.equal(context.state.status, 'error')

  const timedOut = startState(definition, callEvent('c8', 'skmr skill invoke lijinzhao/web-design'))
  timedOut.state = definition.update(timedOut, {
    event: resultEvent('c8', 16, false, '[timed out after 60000ms]'),
  })
  assert.equal(timedOut.state.status, 'error')
})

test('promoted, stopped, and mid-text markers are not reported as failures', () => {
  const { definition } = applyWithCapture()
  const promoted = startState(definition, callEvent('c13', 'skmr skill invoke lijinzhao/web-design'))
  promoted.state = definition.update(promoted, {
    event: resultEvent('c13', 17, false, 'partial output\n[still running after 60000ms; moved to background job j1]'),
  })
  assert.equal(promoted.state.status, 'background')

  const stopped = startState(definition, callEvent('c14', 'skmr skill invoke lijinzhao/web-design'))
  stopped.state = definition.update(stopped, {
    event: resultEvent('c14', 18, false, '[stopped: user]'),
  })
  assert.equal(stopped.state.status, 'stopped')

  // 技能正文里出现示例标记，但真实结果末尾没有标记 → 完成。
  const example = startState(definition, callEvent('c15', 'skmr skill invoke lijinzhao/ci-debug'))
  example.state = definition.update(example, {
    event: resultEvent('c15', 19, false, '失败时会看到 [exit code: 1]\n正文结束'),
  })
  assert.equal(example.state.status, 'done')
})

test('other bash commands and non-bash calls are ignored', () => {
  const { definition } = applyWithCapture()
  assert.equal(definition.match(callEvent('c3', 'ls -la')), null)
  assert.equal(definition.match({
    type: 'tool/call',
    seq: 1,
    data: { callId: 'c4', name: 'read', arguments: '{}' },
  }), null)
  // tool/result is matched by callId only; the projection pairs it with a start.
  // Keeping this permissive lets a result loaded before its call (paged history)
  // still update the card once the call arrives.
  assert.deepEqual(definition.match(resultEvent('c1', 14)), { id: 'c1', role: 'update' })
  assert.deepEqual(definition.match(resultEvent('c99', 14)), { id: 'c99', role: 'update' })
})
