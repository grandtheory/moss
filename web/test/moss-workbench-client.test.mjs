import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(join(here, '../src/moss-workbench-client/client.js'), 'utf8')

function loadClient() {
  let definition
  const window = {
    __ModuleLoader__: {
      load(candidate) {
        definition = candidate
      },
    },
  }
  new Function('window', source)(window)
  assert.ok(definition, 'client bundle did not register a module')
  assert.equal(definition.id, '@moss/workbench-client')

  const react = {
    createElement: (type, props, ...children) => ({ type, props, children }),
    useState: value => [value, () => {}],
    useEffect: () => {},
    useMemo: factory => factory(),
    useRef: value => ({ current: value }),
    useSyncExternalStore: (_subscribe, getSnapshot) => getSnapshot(),
  }
  const noopIcon = () => null
  const primitives = {
    StateDot: noopIcon,
    IconAgentPresetOutlineRegular: noopIcon,
    IconChecklistOutlineRegular: noopIcon,
    IconEllipsisOutlineRegular: noopIcon,
    IconFolderOpenRegular: noopIcon,
    IconNewChatOutlineRegular: noopIcon,
  }
  const modules = {
    react,
    '@deepseek-ai/dsh-client-ui-primitives/client': primitives,
  }
  const module = definition.factory(name => {
    if (!(name in modules)) throw new Error(`unexpected require: ${name}`)
    return modules[name]
  })
  return { module, meta: definition.meta }
}

function fakeContext() {
  const registrations = []
  const effects = []
  const opened = []
  const panels = []
  const mounted = []
  const calls = []
  const ctx = {
    reflect: {
      get(name) {
        return name === 'remote.mossWorkbench' ? ctx.remote.mossWorkbench : undefined
      },
    },
    remote: {
      async $mount(contribution) {
        mounted.push(contribution)
        return async () => {}
      },
      mossWorkbench: {
        async getWorkbench() {
          calls.push('getWorkbench')
          return {
            ok: true,
            value: {
              mainSessionId: 's_main',
              tasks: [
                {
                  taskId: 't_1',
                  title: '竞品分析',
                  status: 'ACTIVE',
                  updatedAt: '2026-12-07T00:00:00Z',
                  sessions: [
                    { sessionId: 's_worker', subagentLabel: '定价收集', lastActiveAt: '2026-12-07T00:00:00Z' },
                  ],
                  results: [],
                },
              ],
              attention: [
                { attentionId: 'att_1', sessionId: 's_worker', taskId: 't_1', title: '等验收' },
              ],
            },
          }
        },
        async createTask(input) {
          calls.push(['createTask', input])
          return { ok: true, value: { taskId: 't_2' } }
        },
        async getTask(input) {
          calls.push(['getTask', input])
          return { ok: true, value: { taskId: 't_1', cwd: '/workspace/tasks/t_1', workspaceId: 'w_1' } }
        },
        async updateTask(input) {
          calls.push(['updateTask', input])
          return { ok: true, value: {} }
        },
        async linkTaskSession(input) {
          calls.push(['linkTaskSession', input])
          return { ok: true, value: {} }
        },
        async resolveAttention(input) {
          calls.push(['resolveAttention', input])
          return { ok: true, value: {} }
        },
      },
    },
    sessions: {
      async create(options) {
        calls.push(['sessionCreate', options])
        return 's_created'
      },
    },
    uiWorkspace: {
      openSession(sessionId) {
        opened.push(sessionId)
      },
      async archiveSession() {},
    },
    layout: {
      selectPanel(panelId) {
        panels.push(panelId)
      },
    },
    slots: {
      inject(_name, register) {
        const dispose = register()
        return typeof dispose === 'function' ? dispose : () => {}
      },
      register(options, component) {
        registrations.push({ options, component })
        return () => {}
      },
    },
    effect(factory) {
      const dispose = factory()
      effects.push(dispose)
      return typeof dispose === 'function' ? dispose : () => {}
    },
  }
  return { ctx, registrations, effects, opened, panels, mounted, calls }
}

async function settle() {
  await new Promise(resolve => setTimeout(resolve, 10))
}

test('mounts the Remote and registers the workbench surfaces', async () => {
  const { module, meta } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  assert.deepEqual(module.inject,
    ['slots', 'remote', 'uiWorkspace', 'layout', 'sessions', 'shortcuts'])
  assert.equal(fake.mounted.length, 1)
  assert.equal(fake.mounted[0].package, '@moss/workbench-client')
  assert.deepEqual(
    fake.mounted[0].descriptors.map(descriptor => descriptor.method).sort(),
    ['createTask', 'getResultPack', 'getTask', 'getWorkbench',
      'linkTaskSession', 'resolveAttention', 'updateTask'])

  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  assert.ok(workspace)
  assert.equal(workspace.options.priority, -1)
  for (const name of ['sidebar.brand.mark', 'sidebar.brand.name']) {
    const brand = fake.registrations.find(entry => entry.options.name === name)
    assert.ok(brand, `${name} was not registered`)
    assert.equal(brand.options.priority, -1)
  }
  assert.ok(fake.registrations.some(entry => entry.options.name === 'sidebar.session.action'))
  const mainKeys = fake.registrations
    .filter(entry => entry.options.name === 'main')
    .map(entry => entry.options.key)
    .sort()
  assert.deepEqual(mainKeys, ['moss-attention', 'moss-task-detail'])
  assert.ok(fake.registrations.some(entry =>
    entry.options.name === 'sidebar.panellist' && entry.options.id === 'moss-attention'))
  assert.ok(fake.registrations.some(entry =>
    entry.options.name === 'sidebar.panellist.trailing' && entry.options.id === 'moss-attention'))

  const injected = workspace.options.inject()
  const snapshot = injected.workbench.getSnapshot()
  assert.equal(snapshot.mainSessionId, 's_main')
  assert.equal(snapshot.tasks.length, 1)
  assert.equal(snapshot.attention.length, 1)
  assert.deepEqual(snapshot.expanded, ['t_1'])

  injected.actions.openSession('s_worker')
  assert.deepEqual(fake.opened, ['s_worker'])
  assert.deepEqual(fake.panels, [null])

  injected.actions.openAttention()
  assert.deepEqual(fake.panels, [null, 'moss-attention'])

  injected.actions.selectTask('t_1')
  assert.deepEqual(fake.panels, [null, 'moss-attention', 'moss-task-detail'])

  await injected.actions.createTask({ title: '新任务' })
  assert.deepEqual(fake.calls.filter(call => Array.isArray(call))[0],
    ['createTask', { title: '新任务' }])

  await injected.actions.updateTask('t_1', { goal: '把价格摸清', acceptance: '有一句话结论' })
  assert.deepEqual(fake.calls.filter(call => Array.isArray(call))[1],
    ['updateTask', { taskId: 't_1', goal: '把价格摸清', acceptance: '有一句话结论' }])

  await injected.actions.createTaskSession('t_1')
  const sessionCall = fake.calls.find(call => Array.isArray(call) && call[0] === 'sessionCreate')
  assert.deepEqual(sessionCall, ['sessionCreate', { workspaceId: 'w_1' }])
  const linkCall = fake.calls.find(call => Array.isArray(call) && call[0] === 'linkTaskSession')
  assert.deepEqual(linkCall, ['linkTaskSession', { taskId: 't_1', sessionId: 's_created' }])
  assert.ok(fake.opened.includes('s_created'))

  assert.ok(meta().stylesheets['moss-workbench.css'].text().includes('.mw-sidebar'))
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})
