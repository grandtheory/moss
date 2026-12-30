import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { mock, test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(join(here, '../src/moss-workbench-client/client.js'), 'utf8')

function loadClient(overrides = {}, reactOverrides = {}) {
  let definition
  const window = {
    __ModuleLoader__: {
      load(candidate) {
        definition = candidate
      },
    },
    ...overrides,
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
    ...reactOverrides,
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
  return { module, meta: definition.meta, window }
}

function stateStore(initial) {
  let value = initial
  const listeners = new Set()
  return {
    getSnapshot: () => value,
    subscribe(listener) {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
    set(next) {
      value = next
      for (const listener of listeners) listener()
    },
  }
}

function fakeWindow({ online = true, href = 'http://127.0.0.1:18080/?token=abc' } = {}) {
  const listeners = new Map()
  const appended = []
  const document = {
    body: {
      appendChild(node) {
        appended.push(node)
        node.parentNode = document.body
      },
      removeChild(node) {
        const index = appended.indexOf(node)
        if (index >= 0) appended.splice(index, 1)
      },
    },
    createElement(tag) {
      return {
        tagName: tag,
        className: '',
        textContent: '',
        children: [],
        parentNode: null,
        appendChild(child) {
          this.children.push(child)
          child.parentNode = this
        },
        setAttribute() {},
        remove() {
          document.body.removeChild(this)
        },
      }
    },
  }
  const window = {
    document,
    navigator: { onLine: online },
    location: {
      href,
      reload() {
        window.reloads += 1
      },
    },
    sessionStorage: {
      values: new Map(),
      getItem(key) {
        return this.values.has(key) ? this.values.get(key) : null
      },
      setItem(key, value) {
        this.values.set(key, value)
      },
    },
    addEventListener(type, listener) {
      if (!listeners.has(type)) listeners.set(type, new Set())
      listeners.get(type).add(listener)
    },
    removeEventListener(type, listener) {
      listeners.get(type)?.delete(listener)
    },
    dispatch(type) {
      for (const listener of listeners.get(type) ?? []) listener()
    },
    reloads: 0,
    appended,
  }
  return window
}

function bannerText(window) {
  const banner = window.appended.find(node => node.className === 'mw-reconnect-banner')
  return banner?.children
    .find(child => child.className === 'mw-reconnect-banner-text')?.textContent ?? null
}

function fakeHead() {
  const nodes = []
  const head = {
    nodes,
    querySelector(selector) {
      const match = selector.match(/^(link|meta)\[([\w-]+)="([^"]+)"\]$/)
      if (match === null) return null
      return nodes.find(node => node.tagName === match[1]
        && node[match[2]] === match[3]) ?? null
    },
    appendChild(node) {
      nodes.push(node)
      node.parentNode = head
      return node
    },
    removeChild(node) {
      const index = nodes.indexOf(node)
      if (index >= 0) nodes.splice(index, 1)
    },
  }
  return head
}

async function withFakeDocument(run) {
  const head = fakeHead()
  const previous = globalThis.document
  globalThis.document = {
    head,
    createElement(tagName) {
      return {
        tagName,
        rel: '',
        href: '',
        name: '',
        content: '',
        parentNode: null,
        remove() {
          head.removeChild(this)
        },
      }
    },
  }
  try {
    await run(head)
  } finally {
    if (previous === undefined) delete globalThis.document
    else globalThis.document = previous
  }
}

function fakeContext(options = {}) {
  const registrations = []
  const userTextRules = []
  const effects = []
  const opened = []
  const archived = []
  const panels = []
  const mounted = []
  const calls = []
  const menus = []
  const contextMenuProviders = []
  const listed = new Set(options.listed ?? ['s_main', 's_worker', 's_created', 's_child'])
  const connection = options.connection ?? { state: stateStore('connected') }
  const ctx = {
    connection,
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
            value: options.workbenchValue ?? {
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
          return {
            ok: true,
            value: {
              taskId: 't_1',
              status: 'ACTIVE',
              cwd: '/workspace/tasks/t_1',
              workspaceId: 'w_1',
              // link 成功后 getTask 会看到这条 Worker；对账用。
              sessions: [{ sessionId: 's_created' }],
            },
          }
        },
        async updateTask(input) {
          calls.push(['updateTask', input])
          return { ok: true, value: {} }
        },
        async linkTaskSession(input) {
          calls.push(['linkTaskSession', input])
          return { ok: true, value: { sessionId: input.sessionId } }
        },
        async discardTaskSession(input) {
          calls.push(['discardTaskSession', input])
          return { ok: true, value: { discarded: true } }
        },
        async resolveAttention(input) {
          calls.push(['resolveAttention', input])
          return { ok: true, value: {} }
        },
        async getSessionProject(input) {
          calls.push(['getSessionProject', input])
          return {
            ok: true,
            value: {
              sessionId: input.sessionId,
              taskId: 't_1',
              taskTitle: '竞品分析',
              archived: false,
            },
          }
        },
        async linkSessionBranch(input) {
          calls.push(['linkSessionBranch', input])
          return { ok: true, value: { sessionId: input.childSessionId, taskId: 't_1' } }
        },
      },
    },
    sessions: {
      list: {
        getSnapshot: () => ({
          byId: Object.fromEntries([...listed].map(id => [id, { id }])),
        }),
      },
      async create(options) {
        calls.push(['sessionCreate', options])
        listed.add('s_created')
        return 's_created'
      },
      async fork(options) {
        calls.push(['sessionFork', options])
        listed.add('s_child')
        return 's_child'
      },
    },
    workspaces: {
      list: { getSnapshot: () => ({ archivedSessionIds: [] }) },
    },
    uiWorkspace: {
      openSession(sessionId) {
        opened.push(sessionId)
      },
      async archiveSession(sessionId) {
        archived.push(sessionId)
      },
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
    uiConversation: {
      userText: {
        register(rule) {
          userTextRules.push(rule)
          return () => {}
        },
      },
    },
    contextMenus: {
      register(provider) {
        contextMenuProviders.push(provider)
        return () => {}
      },
      open(target, point) {
        menus.push(['open', target, point])
      },
      notify(text) {
        menus.push(['notify', text])
      },
    },
    effect(factory) {
      const dispose = factory()
      effects.push(dispose)
      return typeof dispose === 'function' ? dispose : () => {}
    },
  }
  return {
    ctx, registrations, userTextRules, effects, opened, archived, panels, mounted, calls, menus,
    contextMenuProviders, connection,
  }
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
    ['slots', 'remote', 'uiWorkspace', 'layout', 'sessions', 'shortcuts',
      'contextMenus', 'workspaces', 'connection', 'uiConversation', 'sidebarRight'])
  assert.equal(fake.mounted.length, 1)
  assert.equal(fake.mounted[0].package, '@moss/workbench-client')
  assert.deepEqual(
    fake.mounted[0].descriptors.map(descriptor => descriptor.method).sort(),
    ['createLocalSession', 'createTask', 'discardTaskSession', 'getPreferences',
      'getPromptDefaults', 'getResultPack', 'getSessionProject', 'getTask', 'getWorkbench',
      'linkSessionBranch', 'linkTaskSession', 'listConfirmations', 'markSessionRead',
      'renameLocalSession', 'resolveAttention', 'savePreferences', 'updateTask'])

  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  assert.ok(workspace)
  assert.equal(workspace.options.priority, -1)
  for (const name of ['sidebar.brand.mark', 'sidebar.brand.name']) {
    const brand = fake.registrations.find(entry => entry.options.name === name)
    assert.ok(brand, `${name} was not registered`)
    assert.equal(brand.options.priority, -1)
  }
  assert.ok(fake.registrations.some(entry => entry.options.name === 'sidebar.session.action'))
  const preferences = fake.registrations.find(entry =>
    entry.options.name === 'settings.section' && entry.options.id === 'moss-preferences')
  assert.ok(preferences, 'preferences settings section was not registered')
  assert.equal(preferences.options.order, 20)
  assert.equal(preferences.options.label(), '偏好')
  assert.equal(typeof preferences.options.inject().defaults, 'function')
  const mainKeys = fake.registrations
    .filter(entry => entry.options.name === 'main')
    .map(entry => entry.options.key)
    .sort()
  assert.deepEqual(mainKeys, ['moss-attention', 'moss-local-session', 'moss-task-detail'])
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

  await injected.actions.updateTask('t_1', { description: '把价格摸清，有一句话结论' })
  assert.deepEqual(fake.calls.filter(call => Array.isArray(call))[1],
    ['updateTask', { taskId: 't_1', description: '把价格摸清，有一句话结论' }])

  const css = meta().stylesheets['moss-workbench.css'].text()
  assert.ok(css.includes('.mw-sidebar'))
  assert.ok(css.includes('data-moss-no-branch'))
  assert.ok(css.includes('.mw-reconnect-banner'))
  assert.ok(css.includes('--dsw-alias-state-warn-primary'))
  assert.ok(!css.includes('--dsw-alias-state-warning-primary'))
  for (const label of [
    '在新对话中分支',
    'Branch into a new conversation',
    '新しい会話に分岐',
    'Pasar a una nueva conversación',
    'Lancez-vous dans une nouvelle conversation',
    'Verzweigen Sie in ein neues Gespräch',
    'Перейти к новому разговору',
    'Ramifique para uma nova conversa',
  ]) {
    assert.ok(css.includes(label), `branch label not hidden: ${label}`)
  }
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('creates a project Worker through DSH and links it to the task', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const sessionId = await injected.actions.createTaskSession('t_1')

  assert.equal(sessionId, 's_created')
  assert.deepEqual(
    fake.calls.filter(call => Array.isArray(call)
      && (call[0] === 'sessionCreate' || call[0] === 'linkTaskSession')),
    [
      ['sessionCreate', { workspaceId: 'w_1' }],
      ['linkTaskSession', {
        taskId: 't_1',
        sessionId: 's_created',
        cwd: '/workspace/tasks/t_1',
      }],
    ])
  const snapshot = injected.workbench.getSnapshot()
  assert.equal(snapshot.creatingTaskId, null)
  assert.equal(snapshot.createError, null)
  assert.ok(snapshot.expanded.includes('t_1'))
  assert.deepEqual(fake.opened, ['s_created'])
  assert.deepEqual(fake.archived, [])
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('archives and discards the blank session when linking fails', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  fake.ctx.remote.mossWorkbench.linkTaskSession = async input => {
    fake.calls.push(['linkTaskSession', input])
    throw new Error('E_TASK_CWD')
  }
  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const sessionId = await injected.actions.createTaskSession('t_1')

  assert.equal(sessionId, null)
  assert.deepEqual(fake.archived, ['s_created'])
  assert.ok(fake.calls.some(call => Array.isArray(call)
    && call[0] === 'discardTaskSession'
    && call[1].sessionId === 's_created'))
  const snapshot = injected.workbench.getSnapshot()
  assert.equal(snapshot.creatingTaskId, null)
  assert.deepEqual(snapshot.createError, {
    taskId: 't_1',
    message: '项目目录还没有准备好，请刷新后重试。',
  })
  assert.deepEqual(fake.opened, [])
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('does not create a session without a main session', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  fake.ctx.remote.mossWorkbench.getWorkbench = async () => ({
    ok: true,
    value: {
      mainSessionId: null,
      tasks: [{
        taskId: 't_1',
        title: '竞品分析',
        status: 'ACTIVE',
        updatedAt: '2026-12-07T00:00:00Z',
        sessions: [],
        results: [],
      }],
      attention: [],
    },
  })
  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()
  await injected.actions.refresh()

  const sessionId = await injected.actions.createTaskSession('t_1')

  assert.equal(sessionId, null)
  assert.ok(!fake.calls.some(call => Array.isArray(call) && call[0] === 'sessionCreate'))
  assert.deepEqual(injected.workbench.getSnapshot().createError, {
    taskId: 't_1',
    message: '主会话还没有准备好，请先打开主会话。',
  })

  // 主会话不可用时「回主会话」不能静默无动作。
  injected.actions.openMain()
  assert.deepEqual(fake.menus.at(-1), ['notify', '主会话还没有准备好，请稍后重试'])
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('gates fork by source project and links the child', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  const child = await fake.ctx.sessions.fork({ sessionId: 's_worker' })
  assert.equal(child, 's_child')
  assert.deepEqual(
    fake.calls.filter(call => Array.isArray(call)
      && ['getSessionProject', 'sessionFork', 'linkSessionBranch'].includes(call[0])),
    [
      ['getSessionProject', { sessionId: 's_worker' }],
      ['sessionFork', { sessionId: 's_worker' }],
      ['linkSessionBranch', { sourceSessionId: 's_worker', childSessionId: 's_child' }],
    ])

  // 主会话没有项目：在 DSH fork 之前就拒绝。
  fake.ctx.remote.mossWorkbench.getSessionProject = async input => ({
    ok: true,
    value: { sessionId: input.sessionId, taskId: null, taskTitle: null, archived: false },
  })
  await assert.rejects(
    () => fake.ctx.sessions.fork({ sessionId: 's_main' }),
    /E_SESSION_IS_MAIN/)
  assert.equal(
    fake.calls.filter(call => Array.isArray(call) && call[0] === 'sessionFork').length, 1)

  // 归档项目：也在 fork 之前拒绝。
  fake.ctx.remote.mossWorkbench.getSessionProject = async input => ({
    ok: true,
    value: { sessionId: input.sessionId, taskId: 't_1', taskTitle: '竞品分析', archived: true },
  })
  await assert.rejects(
    () => fake.ctx.sessions.fork({ sessionId: 's_worker' }),
    /E_TASK_ARCHIVED/)
  assert.equal(
    fake.calls.filter(call => Array.isArray(call) && call[0] === 'sessionFork').length, 1)

  // DSH 原生已归档会话：同样拒绝。
  fake.ctx.workspaces.list.getSnapshot = () => ({ archivedSessionIds: ['s_worker'] })
  fake.ctx.remote.mossWorkbench.getSessionProject = async input => ({
    ok: true,
    value: { sessionId: input.sessionId, taskId: 't_1', taskTitle: '竞品分析', archived: false },
  })
  await assert.rejects(
    () => fake.ctx.sessions.fork({ sessionId: 's_worker' }),
    /E_SESSION_ARCHIVED/)
  assert.equal(
    fake.calls.filter(call => Array.isArray(call) && call[0] === 'sessionFork').length, 1)

  // link 失败：归档 child 并把错误抛给原生 fork 调用方。
  fake.ctx.workspaces.list.getSnapshot = () => ({ archivedSessionIds: [] })
  fake.ctx.remote.mossWorkbench.getSessionProject = async input => ({
    ok: true,
    value: { sessionId: input.sessionId, taskId: 't_1', taskTitle: '竞品分析', archived: false },
  })
  fake.ctx.remote.mossWorkbench.linkSessionBranch = async () => { throw new Error('E_LINK') }
  await assert.rejects(
    () => fake.ctx.sessions.fork({ sessionId: 's_worker' }),
    /E_LINK/)
  assert.deepEqual(fake.archived, ['s_child'])
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('leaves non-branch forks such as side chat untouched', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  const child = await fake.ctx.sessions.fork({ sessionId: 's_worker', origin: 'side' })

  assert.equal(child, 's_child')
  assert.deepEqual(
    fake.calls.filter(call => Array.isArray(call)
      && ['getSessionProject', 'sessionFork', 'linkSessionBranch'].includes(call[0])),
    [['sessionFork', { sessionId: 's_worker', origin: 'side' }]])
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('normalizes a fork result object before linking', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  fake.ctx.sessions.fork = async options => {
    fake.calls.push(['sessionFork', options])
    return { sessionId: 's_child_object' }
  }
  await module.apply(fake.ctx)
  await settle()

  const child = await fake.ctx.sessions.fork({ sessionId: 's_worker' })
  assert.equal(child, 's_child_object')
  assert.ok(fake.calls.some(call => Array.isArray(call)
    && call[0] === 'linkSessionBranch'
    && call[1].childSessionId === 's_child_object'))
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('a refresh requested while one is in flight runs again before resolving', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()
  const original = fake.ctx.remote.mossWorkbench.getWorkbench
  let calls = 0
  let release
  const gate = new Promise(resolve => { release = resolve })
  fake.ctx.remote.mossWorkbench.getWorkbench = async () => {
    calls += 1
    if (calls === 1) await gate
    return original()
  }

  const first = injected.actions.refresh()
  const second = injected.actions.refresh()
  release()
  await Promise.all([first, second])

  assert.equal(calls, 2, 'queued refresh must fetch again after the in-flight fetch')
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('repeated clicks create only one session', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const first = injected.actions.createTaskSession('t_1')
  const second = injected.actions.createTaskSession('t_1')
  assert.equal(await second, null)
  assert.equal(await first, 's_created')
  assert.equal(
    fake.calls.filter(call => Array.isArray(call) && call[0] === 'sessionCreate').length,
    1)
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('does not archive a session that became the main session', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  fake.ctx.remote.mossWorkbench.linkTaskSession = async () => {
    throw new Error('E_SESSION_BECAME_MAIN')
  }
  fake.ctx.remote.mossWorkbench.discardTaskSession = async () => {
    throw new Error('E_SESSION_IS_MAIN')
  }
  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const sessionId = await injected.actions.createTaskSession('t_1')

  assert.equal(sessionId, null)
  assert.deepEqual(fake.archived, [])
  assert.deepEqual(fake.opened, [])
  assert.deepEqual(injected.workbench.getSnapshot().createError, {
    taskId: 't_1',
    message: '当前没有可用的主会话，刚创建的会话已成为主会话，请刷新后从主会话进入。',
  })
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('does not archive when discard itself fails', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  fake.ctx.remote.mossWorkbench.linkTaskSession = async () => {
    throw new Error('E_TASK_CWD')
  }
  fake.ctx.remote.mossWorkbench.discardTaskSession = async () => {
    throw new Error('E_UNAVAILABLE')
  }
  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const sessionId = await injected.actions.createTaskSession('t_1')

  assert.equal(sessionId, null)
  assert.deepEqual(fake.archived, [])
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

test('highlights only the focused session row, like DSH', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()
  const tree = workspace.component({
    workbench: injected.workbench,
    actions: injected.actions,
    useSessions: selector => selector({
      byId: { s_worker: { id: 's_worker', retainedBy: { mainView: 1 } } },
    }),
    useSessionStatus: selector => selector(new Map()),
    usePanelInfo: selector => selector(null),
  })

  try {
    const elements = []
    const walk = node => {
      if (node === null || typeof node !== 'object') return
      if (Array.isArray(node)) {
        for (const child of node) walk(child)
        return
      }
      if (node.type !== undefined) elements.push(node)
      for (const child of node.children ?? []) walk(child)
    }
    walk(tree)

    const hasClass = (node, name) =>
      typeof node.props?.className === 'string' && node.props.className.split(/\s+/).includes(name)
    const selected = elements.filter(node => hasClass(node, 'selected'))
    assert.equal(selected.length, 1)
    assert.equal(selected[0].props['data-session-id'], 's_worker')

    const taskRow = elements.find(node => hasClass(node, 'mw-task-row'))
    assert.ok(taskRow, 'task row was not rendered')
    assert.ok(!hasClass(taskRow, 'selected'), 'task row must not share the session highlight')
    const activeIcon = elements.find(node => hasClass(node, 'mw-icon-active'))
    assert.ok(activeIcon, 'task row icon should mark the project of the focused session')
  } finally {
    for (const dispose of fake.effects) {
      if (typeof dispose === 'function') await dispose()
    }
  }
})

function collectStatusNodes(tree) {
  const elements = []
  const walk = node => {
    if (node === null || typeof node !== 'object') return
    if (Array.isArray(node)) {
      for (const child of node) walk(child)
      return
    }
    if (node.props !== undefined) elements.push(node)
    for (const child of node.children ?? []) walk(child)
  }
  walk(tree)
  return elements
}

function hasStatusClass(node, name) {
  return typeof node.props?.className === 'string'
    && node.props.className.split(/\s+/).includes(name)
}

async function applyWorkbench(options = {}) {
  const { module } = loadClient()
  const fake = fakeContext()
  fake.ctx.remote.mossWorkbench.getWorkbench = async () => ({
    ok: true,
    value: {
      mainSessionId: 's_main',
      tasks: [{
        taskId: 't_1',
        title: '竞品分析',
        status: 'ACTIVE',
        updatedAt: '2026-12-07T00:00:00Z',
        sessions: [{
          sessionId: 's_worker',
          subagentLabel: '定价收集',
          lastActiveAt: '2026-12-07T00:00:00Z',
        }],
        results: [],
      }],
      attention: options.attention ?? [],
    },
  })
  await module.apply(fake.ctx)
  await settle()
  return fake
}

test('keeps a session running while its subagent is still running', async () => {
  const fake = await applyWorkbench()
  try {
    const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
    const injected = workspace.options.inject()
    const tree = workspace.component({
      workbench: injected.workbench,
      actions: injected.actions,
      useSessions: selector => selector({
        byId: {
          s_worker: { id: 's_worker', running: false },
          s_sub: { id: 's_sub', origin: 'subagent', parentId: 's_worker', running: false },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_worker', { running: false, completionUnread: true }],
        ['s_sub', { running: true }],
      ])),
      usePanelInfo: selector => selector(null),
    })

    const row = collectStatusNodes(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    assert.ok(row, 'session row was not rendered')
    const dot = collectStatusNodes(row).find(node => hasStatusClass(node, 'mw-status-dot'))
    assert.ok(dot, 'session status dot was not rendered')
    assert.ok(hasStatusClass(dot, 'is-ongoing'), 'subagent running should keep the parent row ongoing')
    assert.equal(dot.props.title, '进行中')
  } finally {
    await disposeEffects(fake)
  }
})

test('a finished subagent returns the parent session to done', async () => {
  const fake = await applyWorkbench()
  try {
    const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
    const injected = workspace.options.inject()
    const tree = workspace.component({
      workbench: injected.workbench,
      actions: injected.actions,
      useSessions: selector => selector({
        byId: {
          s_worker: { id: 's_worker', running: false },
          s_sub: { id: 's_sub', origin: 'subagent', parentId: 's_worker', running: false },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_worker', { running: false, completionUnread: true }],
        ['s_sub', { running: false }],
      ])),
      usePanelInfo: selector => selector(null),
    })

    const row = collectStatusNodes(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    const dot = collectStatusNodes(row).find(node => hasStatusClass(node, 'mw-status-dot'))
    assert.ok(dot, 'session status dot was not rendered')
    assert.ok(hasStatusClass(dot, 'is-done'), 'parent should show completion once subagents finish')
  } finally {
    await disposeEffects(fake)
  }
})

test('does not treat a running side conversation as a subagent', async () => {
  const fake = await applyWorkbench()
  try {
    const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
    const injected = workspace.options.inject()
    const tree = workspace.component({
      workbench: injected.workbench,
      actions: injected.actions,
      useSessions: selector => selector({
        byId: {
          s_worker: { id: 's_worker', running: false },
          s_side: { id: 's_side', origin: 'side', parentId: 's_worker', running: true },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_worker', { running: false, completionUnread: true }],
        ['s_side', { running: true }],
      ])),
      usePanelInfo: selector => selector(null),
    })

    const row = collectStatusNodes(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    const dot = collectStatusNodes(row).find(node => hasStatusClass(node, 'mw-status-dot'))
    assert.ok(dot, 'session status dot was not rendered')
    assert.ok(!hasStatusClass(dot, 'is-ongoing'), 'non-subagent descendants must not mark the parent running')
    assert.ok(hasStatusClass(dot, 'is-done'))
  } finally {
    await disposeEffects(fake)
  }
})

test('keeps the main session light blue while a nested subagent is running', async () => {
  const fake = await applyWorkbench()
  try {
    const entry = fake.registrations.find(registered => registered.options.name === 'sidebar.session.action')
    const injected = entry.options.inject()
    const tree = entry.component({
      workbench: injected.workbench,
      actions: injected.actions,
      wide: true,
      useSessions: selector => selector({
        byId: {
          s_main: { id: 's_main', running: false },
          s_child: { id: 's_child', origin: 'subagent', parentId: 's_main', running: false },
          s_grandchild: {
            id: 's_grandchild', origin: 'subagent', parentId: 's_child', running: true,
          },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_main', { running: false }],
      ])),
      usePanelInfo: selector => selector(null),
    })

    const light = collectStatusNodes(tree)
      .find(node => hasStatusClass(node, 'mw-main-session-light'))
    assert.ok(light, 'main session light was not rendered')
    assert.ok(hasStatusClass(light, 'is-running'), 'running descendant should keep the main light ongoing')

    const doneTree = entry.component({
      workbench: injected.workbench,
      actions: injected.actions,
      wide: true,
      useSessions: selector => selector({
        byId: {
          s_main: { id: 's_main', running: false },
          s_child: { id: 's_child', origin: 'subagent', parentId: 's_main', running: false },
          s_grandchild: {
            id: 's_grandchild', origin: 'subagent', parentId: 's_child', running: false,
          },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_main', { running: false, completionUnread: true }],
      ])),
      usePanelInfo: selector => selector(null),
    })
    const doneLight = collectStatusNodes(doneTree)
      .find(node => hasStatusClass(node, 'mw-main-session-light'))
    assert.ok(doneLight, 'done main session light was not rendered')
    assert.ok(hasStatusClass(doneLight, 'is-done'), 'main light returns to done once subagents finish')
  } finally {
    await disposeEffects(fake)
  }
})

test('hides the running dot on a focused session even while its subagent runs', async () => {
  const fake = await applyWorkbench()
  try {
    const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
    const injected = workspace.options.inject()
    const tree = workspace.component({
      workbench: injected.workbench,
      actions: injected.actions,
      useSessions: selector => selector({
        byId: {
          s_worker: { id: 's_worker', running: false, retainedBy: { mainView: 1 } },
          s_sub: { id: 's_sub', origin: 'subagent', parentId: 's_worker', running: false },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_worker', { running: false }],
        ['s_sub', { running: true }],
      ])),
      usePanelInfo: selector => selector(null),
    })

    const row = collectStatusNodes(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    assert.ok(row, 'session row was not rendered')
    const dot = collectStatusNodes(row).find(node => hasStatusClass(node, 'mw-status-dot'))
    assert.equal(dot, undefined, 'focused session must not show a status dot')
  } finally {
    await disposeEffects(fake)
  }
})

test('blocks archiving a task while its subagent is still running', async () => {
  const fake = await applyWorkbench()
  try {
    const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
    const injected = workspace.options.inject()
    const tree = workspace.component({
      workbench: injected.workbench,
      actions: injected.actions,
      useSessions: selector => selector({
        byId: {
          s_worker: { id: 's_worker', running: false },
          s_sub: { id: 's_sub', origin: 'subagent', parentId: 's_worker', running: false },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_worker', { running: false }],
        ['s_sub', { running: true }],
      ])),
      usePanelInfo: selector => selector(null),
    })

    const menu = collectStatusNodes(tree).find(node =>
      Array.isArray(node.props?.items)
      && node.props.items.some(item => item.id === 'archive'))
    assert.ok(menu, 'task archive menu was not rendered')
    await menu.props.onSelect('archive')
    assert.ok(fake.menus.some(entry => entry[0] === 'notify'
      && entry[1] === '有会话正在运行，先等它结束或停止后再归档。'))
    assert.ok(!fake.calls.some(call => Array.isArray(call) && call[0] === 'getTask'))
  } finally {
    await disposeEffects(fake)
  }
})

test('keeps the task detail session row dot blue while its subagent is running', async () => {
  const fake = await applyWorkbench()
  try {
    const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
    const sidebar = workspace.options.inject()
    sidebar.actions.selectTask('t_1')
    const detail = fake.registrations.find(entry =>
      entry.options.name === 'main' && entry.options.key === 'moss-task-detail')
    const tree = detail.component({
      workbench: sidebar.workbench,
      actions: sidebar.actions,
      useSessions: selector => selector({
        byId: {
          s_worker: { id: 's_worker', running: false },
          s_sub: { id: 's_sub', origin: 'subagent', parentId: 's_worker', running: false },
        },
      }),
      useSessionStatus: selector => selector(new Map([
        ['s_worker', { running: false, completionUnread: true }],
        ['s_sub', { running: true }],
      ])),
    })

    const card = collectStatusNodes(tree)
      .find(node => hasStatusClass(node, 'mw-card-row'))
    assert.ok(card, 'task detail session row was not rendered')
    const dot = collectStatusNodes(card).find(node => hasStatusClass(node, 'mw-status-dot'))
    assert.ok(dot, 'task detail status dot was not rendered')
    assert.ok(hasStatusClass(dot, 'is-ongoing'), 'task detail row should reflect running subagent')
  } finally {
    await disposeEffects(fake)
  }
})

test('treats a linked session as success when the link response was lost', async () => {
  const { module } = loadClient()
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()

  fake.ctx.remote.mossWorkbench.linkTaskSession = async () => {
    throw new Error('E_TASK_CWD')
  }
  fake.ctx.remote.mossWorkbench.discardTaskSession = async () => {
    throw new Error('E_SESSION_LINKED')
  }
  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const sessionId = await injected.actions.createTaskSession('t_1')

  assert.equal(sessionId, 's_created')
  assert.deepEqual(fake.archived, [])
  assert.deepEqual(fake.opened, ['s_created'])
  assert.equal(injected.workbench.getSnapshot().createError, null)
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
})

async function recoveryContext(initial = 'connected', options = {}) {
  const state = stateStore(initial)
  const window = fakeWindow(options)
  const { module } = loadClient(window)
  const fake = fakeContext({ connection: { state } })
  await module.apply(fake.ctx)
  return { fake, state, window }
}

async function disposeEffects(fake) {
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
}

test('reloads once after five seconds without a connection', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    // DSH 在已连接之后重试时发布 connecting，而不是 disconnected。
    state.set('connecting')

    mock.timers.tick(2000)
    assert.equal(bannerText(window), '连接已断开，正在尝试恢复…')

    mock.timers.tick(2200)
    assert.equal(bannerText(window), '正在重新进入工作台…')
    assert.equal(window.reloads, 0)

    mock.timers.tick(800)
    assert.equal(window.reloads, 1)
    assert.ok(window.sessionStorage.getItem('moss.workbench.lastAutoReloadAt'))
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('cancels the reload when the connection recovers within five seconds', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    state.set('disconnected')
    mock.timers.tick(2000)
    assert.equal(bannerText(window), '连接已断开，正在尝试恢复…')

    state.set('connected')
    mock.timers.tick(10000)

    assert.equal(window.reloads, 0)
    assert.equal(bannerText(window), null)

    // 恢复后再次断开：计时器必须从头开始，仍然 2 秒显示、5 秒刷新。
    state.set('disconnected')
    mock.timers.tick(1000)
    assert.equal(bannerText(window), null)
    mock.timers.tick(1000)
    assert.equal(bannerText(window), '连接已断开，正在尝试恢复…')
    mock.timers.tick(3000)
    assert.equal(window.reloads, 1)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('waits for the browser to come back online before reloading', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext('connected', { online: false })
    state.set('disconnected')
    mock.timers.tick(10000)

    assert.equal(window.reloads, 0)
    assert.equal(bannerText(window), '网络已断开，恢复后将自动重连')

    window.navigator.onLine = true
    window.dispatch('online')
    assert.equal(bannerText(window), '连接已断开，正在尝试恢复…')
    mock.timers.tick(5800)

    assert.equal(window.reloads, 1)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('honours the sixty second cooldown between automatic reloads', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    window.sessionStorage.setItem(
      'moss.workbench.lastAutoReloadAt', String(Date.now()))
    state.set('disconnected')

    mock.timers.tick(5000)
    assert.equal(window.reloads, 0)

    mock.timers.tick(55000)
    assert.equal(window.reloads, 1)

    mock.timers.tick(10000)
    assert.equal(window.reloads, 1)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('still waits five seconds when the cooldown ends inside the confirmation window', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    // 冷却只剩 1.5 秒：刷新时刻取 max(断开+5s, 冷却结束)，仍应等满 5 秒，
    // 提示条照常 2 秒出现、4.2 秒切文案，不提前刷新。
    window.sessionStorage.setItem(
      'moss.workbench.lastAutoReloadAt', String(Date.now() - 58500))
    state.set('disconnected')

    mock.timers.tick(2000)
    assert.equal(bannerText(window), '连接已断开，正在尝试恢复…')
    mock.timers.tick(2200)
    assert.equal(bannerText(window), '正在重新进入工作台…')
    mock.timers.tick(700)
    assert.equal(window.reloads, 0)
    mock.timers.tick(100)
    assert.equal(window.reloads, 1)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('cancels an already scheduled reload when the browser goes offline', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    state.set('connecting')
    mock.timers.tick(1000)
    window.navigator.onLine = false
    window.dispatch('offline')
    mock.timers.tick(6000)

    assert.equal(window.reloads, 0)
    assert.equal(bannerText(window), '网络已断开，恢复后将自动重连')

    window.navigator.onLine = true
    window.dispatch('online')
    mock.timers.tick(5000)
    assert.equal(window.reloads, 1)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('keeps the five second window when the state flaps from connecting to disconnected', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    state.set('connecting')
    mock.timers.tick(2000)
    state.set('disconnected')
    mock.timers.tick(3000)

    assert.equal(window.reloads, 1)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('retries after the cooldown when the browser blocks the reload', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext()
    window.location.reload = () => {
      window.reloads += 1
      throw new Error('reload blocked')
    }
    state.set('disconnected')
    mock.timers.tick(5000)
    assert.equal(window.reloads, 1)

    mock.timers.tick(10000)
    assert.equal(window.reloads, 1)
    assert.equal(bannerText(window), '连接已断开，正在尝试恢复…')

    mock.timers.tick(50000)
    assert.equal(window.reloads, 2)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('does not reload while the connection is healthy', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, window } = await recoveryContext('connected')
    mock.timers.tick(10000)

    assert.equal(window.reloads, 0)
    assert.equal(bannerText(window), null)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('does not reload while the first connection is still being established', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, window } = await recoveryContext('connecting')
    mock.timers.tick(10000)

    assert.equal(window.reloads, 0)
    assert.equal(bannerText(window), null)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('does not reload when the first snapshot is disconnected', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, window } = await recoveryContext('disconnected')
    mock.timers.tick(10000)

    assert.equal(window.reloads, 0)
    assert.equal(bannerText(window), null)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('shows the offline banner for a first disconnected snapshot without reloading', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, window } = await recoveryContext('disconnected', { online: false })
    assert.equal(bannerText(window), '网络已断开，恢复后将自动重连')
    mock.timers.tick(10000)
    assert.equal(window.reloads, 0)

    window.navigator.onLine = true
    window.dispatch('online')
    assert.equal(bannerText(window), null)
    mock.timers.tick(10000)
    assert.equal(window.reloads, 0)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('shows the offline banner when the first snapshot is connected but the browser is offline', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, window } = await recoveryContext('connected', { online: false })
    assert.equal(bannerText(window), '网络已断开，恢复后将自动重连')
    mock.timers.tick(10000)
    assert.equal(window.reloads, 0)

    window.navigator.onLine = true
    window.dispatch('online')
    assert.equal(bannerText(window), null)
    mock.timers.tick(10000)
    assert.equal(window.reloads, 0)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('shows and clears the offline banner even when DSH still reports connected', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, window } = await recoveryContext('connected')
    window.navigator.onLine = false
    window.dispatch('offline')
    assert.equal(bannerText(window), '网络已断开，恢复后将自动重连')

    window.navigator.onLine = true
    window.dispatch('online')
    assert.equal(bannerText(window), null)
    mock.timers.tick(10000)
    assert.equal(window.reloads, 0)
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})

test('mobile css is scoped to coarse narrow screens', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-workbench.css'].text()
  assert.match(css, /@media \(max-width: 1023px\) and \(pointer: coarse\)/)
  assert.match(css, /\.mw-page-actions-mobile\{display:flex/)
  assert.match(css, /\.mw-task-dialog\{width:100vw/)
  // 触屏没有 hover：项目行操作按钮必须常显，行高至少 44px。
  assert.match(css, /\.mw-task-row \.mw-actions\{opacity:1;visibility:visible\}/)
  assert.match(css, /\.mw-task-row\{min-height:44px\}/)
  assert.match(css, /\.mw-task-main\{height:44px\}/)
  // 长审批内容不撑破底部抽屉。
  assert.match(css, /\.mw-attention-body\{max-height:40dvh;overflow:auto\}/)
  // 搜索框/组头跟随 44px 触控目标，输入不再溢出。
  assert.match(css, /\.mw-search-box\{height:44px\}/)
  assert.match(css, /\.mw-group-head\{min-height:44px\}/)
  // 只给移动端补的新建入口在桌面默认隐藏（A9 桌面不变）。
  assert.match(css, /\.mw-mobile-only\{display:none\}/)
  assert.match(css, /\.mw-mobile-only\{display:flex\}/)
})

test('installs the PWA head on coarse narrow screens and cleans it up', async () => {
  await withFakeDocument(async head => {
    const { module } = loadClient({ matchMedia: () => ({ matches: true }) })
    const fake = fakeContext()
    await module.apply(fake.ctx)

    assert.equal(head.querySelector('link[rel="manifest"]').href, '/manifest.webmanifest')
    assert.equal(head.querySelector('link[rel="apple-touch-icon"]').href,
      '/icons/apple-touch-icon.png')
    assert.equal(head.querySelector('meta[name="apple-mobile-web-app-capable"]').content, 'yes')
    assert.equal(head.querySelector('meta[name="apple-mobile-web-app-title"]').content, 'Moss')
    // 主题色由 dsh-web-mobile 运行时管理，Moss 不重复声明。
    assert.equal(head.querySelector('meta[name="theme-color"]'), null)

    await disposeEffects(fake)
    assert.equal(head.nodes.length, 0)
  })
})

test('keeps an existing manifest link and only removes its own nodes', async () => {
  await withFakeDocument(async head => {
    const existing = {
      tagName: 'link',
      rel: 'manifest',
      href: '/custom.webmanifest',
      remove() {
        head.removeChild(this)
      },
    }
    head.appendChild(existing)
    const { module } = loadClient({ matchMedia: () => ({ matches: true }) })
    const fake = fakeContext()
    await module.apply(fake.ctx)

    assert.equal(head.nodes.filter(node => node.rel === 'manifest').length, 1)
    assert.equal(head.querySelector('link[rel="manifest"]').href, '/custom.webmanifest')

    await disposeEffects(fake)
    assert.equal(head.nodes.includes(existing), true)
    assert.equal(head.nodes.length, 1)
  })
})

test('leaves the desktop head untouched', async () => {
  await withFakeDocument(async head => {
    const { module } = loadClient({ matchMedia: () => ({ matches: false }) })
    const fake = fakeContext()
    await module.apply(fake.ctx)
    assert.equal(head.nodes.length, 0)
    await disposeEffects(fake)
  })
})

test('reloads the current address so the local token survives', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const { fake, state, window } = await recoveryContext('connected', {
      href: 'http://127.0.0.1:18080/?token=abc',
    })
    state.set('disconnected')
    mock.timers.tick(5800)

    assert.equal(window.reloads, 1)
    assert.equal(window.location.href, 'http://127.0.0.1:18080/?token=abc')
    await disposeEffects(fake)
  } finally {
    mock.timers.reset()
  }
})


function interactiveHooks() {
  const values = []
  let cursor = 0
  return {
    reset() { cursor = 0 },
    useState(initial) {
      const index = cursor
      cursor += 1
      if (!(index in values)) {
        values[index] = typeof initial === 'function' ? initial() : initial
      }
      return [values[index], next => {
        values[index] = typeof next === 'function' ? next(values[index]) : next
      }]
    },
  }
}

function collectElements(tree, found = []) {
  if (tree === null || typeof tree !== 'object') return found
  if (Array.isArray(tree)) {
    for (const child of tree) collectElements(child, found)
    return found
  }
  if (tree.type !== undefined) found.push(tree)
  for (const child of tree.children ?? []) collectElements(child, found)
  return found
}

function classHas(node, name) {
  return typeof node?.props?.className === 'string'
    && node.props.className.split(/\s+/).includes(name)
}

function textOf(node) {
  if (node === null || node === undefined || typeof node === 'boolean') return ''
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(textOf).join('')
  return textOf(node.children ?? [])
}

async function activeSidebarFixture({ workbenchValue, statuses = new Map(), sessions = {} } = {}) {
  const hooks = interactiveHooks()
  const { module } = loadClient({}, hooks)
  const listed = ['s_main', 's_needs', 's_run', 's_done', 's_done2', 's_idle']
  const fake = fakeContext({
    listed,
    workbenchValue: workbenchValue ?? {
      mainSessionId: 's_main',
      tasks: [
        {
          taskId: 't_1', title: '项目一', updatedAt: '2026-12-16T00:00:00Z',
          sessions: [
            { sessionId: 's_needs', subagentLabel: '待处理会话', lastActiveAt: '2026-12-16T03:00:00Z' },
            { sessionId: 's_run', subagentLabel: '运行中会话', lastActiveAt: '2026-12-16T02:00:00Z' },
            { sessionId: 's_done', subagentLabel: '完成会话', lastActiveAt: '2026-12-16T01:00:00Z' },
            { sessionId: 's_idle', subagentLabel: '空闲会话', lastActiveAt: '2026-12-16T04:00:00Z' },
          ],
          results: [],
        },
        {
          taskId: 't_2', title: '项目二', updatedAt: '2026-12-16T00:00:00Z',
          sessions: [
            { sessionId: 's_done2', subagentLabel: '完成二', lastActiveAt: '2026-12-16T02:30:00Z' },
          ],
          results: [],
        },
      ],
      attention: [
        { attentionId: 'att_1', refs: { sessionId: 's_needs', taskId: 't_1' } },
      ],
    },
  })
  await module.apply(fake.ctx)
  await settle()
  const workspace = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()
  const statusMap = statuses.size > 0
    ? statuses
    : new Map([
      ['s_run', { running: true }],
      ['s_done', { completionUnread: true }],
      ['s_done2', { completionUnread: true }],
    ])
  const sessionsById = Object.fromEntries(listed.map(id => [id, { id }]))
  if (sessions.byId !== undefined) Object.assign(sessionsById, sessions.byId)
  function render() {
    hooks.reset()
    return workspace.component({
      workbench: injected.workbench,
      actions: injected.actions,
      useSessions: selector => selector({ byId: sessionsById, phase: 'ready' }),
      useSessionStatus: selector => selector(statusMap),
      usePanelInfo: selector => selector(null),
      contextMenus: fake.ctx.contextMenus,
    })
  }
  return { fake, injected, render, statusMap, listed }
}

test('sidebar shows 全部/活跃 N toggle only when active sessions exist', async () => {
  const fixed = await activeSidebarFixture()
  const tree = fixed.render()
  const elements = collectElements(tree)
  const head = elements.find(node => classHas(node, 'mw-group-head'))
  const toggle = elements.find(node => classHas(node, 'mw-view-toggle'))
  assert.ok(toggle, 'active toggle missing')
  assert.ok(elements.indexOf(head) < elements.indexOf(toggle),
    'toggle must render after the project toolbar')
  const segmented = elements.find(node => classHas(node, 'mw-segmented')
    && node.props?.['aria-label'] === '会话视图')
  assert.equal(segmented.props.role, 'tablist')
  const buttons = collectElements(toggle).filter(node => node.type === 'button')
  assert.deepEqual(buttons.map(textOf), ['全部', '活跃 4'])
  assert.equal(buttons[0].props['aria-selected'], 'true')
  assert.equal(buttons[1].props['aria-selected'], 'false')
  assert.equal(buttons[1].props['aria-label'], '活跃会话 4')
  const count = collectElements(toggle).find(node => classHas(node, 'mw-count'))
  assert.equal(textOf(count), '4')
  assert.equal(classHas(count, 'has-warn'), true)
  await disposeEffects(fixed.fake)

  const empty = await activeSidebarFixture({
    workbenchValue: {
      mainSessionId: 's_main',
      tasks: [{
        taskId: 't_1', title: '项目一', updatedAt: '2026-12-16T00:00:00Z',
        sessions: [
          { sessionId: 's_idle', subagentLabel: '空闲会话', lastActiveAt: '2026-12-16T04:00:00Z' },
        ],
        results: [],
      }],
      attention: [],
    },
    statuses: new Map([['s_idle', {}]]),
  })
  const emptyTree = empty.render()
  assert.equal(collectElements(emptyTree).some(node => classHas(node, 'mw-view-toggle')), false)
  assert.ok(collectElements(emptyTree).some(node => classHas(node, 'mw-task-row')))
  await disposeEffects(empty.fake)
})

test('active view lists sorted flat rows, keeps dots on selected rows and opens sessions', async () => {
  const fixture = await activeSidebarFixture({
    sessions: { byId: { s_run: { id: 's_run', retainedBy: { mainView: 1 } } } },
  })
  const tree = fixture.render()
  const activeButton = collectElements(tree).find(node =>
    node.type === 'button' && textOf(node) === '活跃 4')
  assert.ok(activeButton)
  activeButton.props.onClick()
  const activeTree = fixture.render()
  const elements = collectElements(activeTree)
  assert.equal(elements.some(node => classHas(node, 'mw-task-row')), false,
    'active view replaces the project tree')
  const rows = elements.filter(node => classHas(node, 'mw-flat-session'))
  assert.deepEqual(rows.map(row => row.props['data-session-id']),
    ['s_needs', 's_run', 's_done2', 's_done'])
  assert.deepEqual(rows.map(row => row.props['data-active-state']),
    ['needs', 'running', 'done', 'done'])
  assert.equal(rows[0].props['aria-label'], undefined)
  assert.equal(rows[0].props.title, undefined)
  const dots = rows.map(row =>
    collectElements(row).find(node => classHas(node, 'mw-status-dot')))
  assert.deepEqual(dots.map(dot => dot.props.className), [
    'mw-status-dot is-warning',
    'mw-status-dot is-ongoing',
    'mw-status-dot is-done',
    'mw-status-dot is-done',
  ])
  assert.deepEqual(dots.map(dot => dot.props['aria-label']), [
    '待处理', '进行中', '本轮完成', '本轮完成',
  ])
  assert.equal(classHas(rows[1], 'selected'), true)
  assert.ok(dots[1], 'selected active row must keep its status dot')
  const titles = rows.map(row => collectElements(row).find(node => classHas(node, 'mw-title')))
  assert.deepEqual(titles.map(node => node.props.title),
    ['待处理会话', '运行中会话', '完成二', '完成会话'])
  const taskLabels = rows.map(row => collectElements(row).find(node => classHas(node, 'mw-flat-task')))
  assert.deepEqual(taskLabels.map(node => node.props.title), ['项目一', '项目一', '项目二', '项目一'])

  rows[0].props.onClick()
  assert.deepEqual(fixture.fake.opened, ['s_needs'])
  const menuEvent = { preventDefault() {}, stopPropagation() {}, clientX: 1, clientY: 2 }
  rows[0].props.onContextMenu(menuEvent)
  assert.deepEqual(fixture.fake.menus.at(-1), ['open', {
    kind: 'session', value: { sessionId: 's_needs', displayTitle: '待处理会话' },
  }, { x: 1, y: 2 }])

  const toggleButton = collectElements(activeTree).find(node =>
    node.type === 'button' && textOf(node) === '全部')
  toggleButton.props.onClick()
  const backTree = fixture.render()
  assert.ok(collectElements(backTree).some(node => classHas(node, 'mw-task-row')))
  assert.equal(collectElements(backTree).some(node => classHas(node, 'mw-flat-session')), false)
  await disposeEffects(fixture.fake)
})

test('active view falls back to 全部 when the active list empties', async () => {
  const fixture = await activeSidebarFixture()
  const tree = fixture.render()
  const activeButton = collectElements(tree).find(node =>
    node.type === 'button' && textOf(node) === '活跃 4')
  activeButton.props.onClick()
  assert.equal(collectElements(fixture.render())
    .filter(node => classHas(node, 'mw-flat-session')).length, 4)

  fixture.statusMap.clear()
  await fixture.injected.actions.refresh()
  // refresh reloads the same remote fixture; empty attention forces zero active entries.
  fixture.fake.ctx.remote.mossWorkbench.getWorkbench = async () => ({
    ok: true,
    value: {
      mainSessionId: 's_main',
      tasks: [{
        taskId: 't_1', title: '项目一', updatedAt: '2026-12-16T00:00:00Z',
        sessions: [{ sessionId: 's_idle', subagentLabel: '空闲会话', lastActiveAt: '2026-12-16T04:00:00Z' }],
        results: [],
      }],
      attention: [],
    },
  })
  await fixture.injected.actions.refresh()
  const fallback = fixture.render()
  const elements = collectElements(fallback)
  assert.equal(elements.some(node => classHas(node, 'mw-view-toggle')), false)
  assert.equal(elements.some(node => classHas(node, 'mw-flat-session')), false)
  assert.ok(elements.some(node => classHas(node, 'mw-task-row')))
  await disposeEffects(fixture.fake)
})

test('active view leaves the project tree expansion to the user', () => {
  assert.doesNotMatch(source, /actions\.expandTask\(/)
  assert.match(source, /\.mw-view-toggle\{/)
  assert.match(source, /\.mw-count\.has-warn\{/)
  assert.match(source, /if \(view === 'active' && activeEntries\.length === 0\) setView\('all'\)/)
})

test('ongoing status dots disable animation under reduced motion', () => {
  assert.match(source,
    /@media \(prefers-reduced-motion: reduce\)\{\.mw-status-dot\.is-ongoing\{animation:none\}\}/)
})

function effectHooks() {
  const states = []
  const refs = []
  const effects = []
  let stateCursor = 0
  let refCursor = 0
  let effectCursor = 0
  let pending = []
  const hooks = {
    reset() {
      stateCursor = 0
      refCursor = 0
      effectCursor = 0
      pending = []
    },
    useState(initial) {
      const index = stateCursor++
      if (!(index in states)) states[index] = typeof initial === 'function' ? initial() : initial
      return [states[index], next => {
        states[index] = typeof next === 'function' ? next(states[index]) : next
      }]
    },
    useRef(initial) {
      const index = refCursor++
      if (!(index in refs)) refs[index] = { current: initial }
      return refs[index]
    },
    useMemo(factory) {
      return factory()
    },
    useSyncExternalStore(_subscribe, getSnapshot) {
      return getSnapshot()
    },
    useEffect(fn, deps) {
      const index = effectCursor++
      const previous = effects[index]
      const changed = previous === undefined || deps === undefined
        || previous.deps === undefined
        || deps.length !== previous.deps.length
        || deps.some((value, position) => !Object.is(value, previous.deps[position]))
      if (changed) pending.push({ index, fn, deps })
    },
    async render(Component, props) {
      hooks.reset()
      const tree = Component(props)
      const queued = pending
      pending = []
      for (const entry of queued) {
        const previous = effects[entry.index]
        if (typeof previous?.cleanup === 'function') previous.cleanup()
        const cleanup = entry.fn()
        effects[entry.index] = { deps: entry.deps, cleanup }
      }
      return tree
    },
    async unmount() {
      for (const entry of effects) {
        if (typeof entry?.cleanup === 'function') entry.cleanup()
      }
      effects.length = 0
    },
  }
  return hooks
}

async function deepLinkFixture(href, {
  archivedSessionIds = [],
  sessionsPhase = 'ready',
  workbenchValue = undefined,
} = {}) {
  const location = { href }
  const history = {
    state: null,
    replacements: [],
    replaceState(state, _title, url) {
      this.state = state
      this.replacements.push(url)
      location.href = new URL(url, 'http://127.0.0.1:18080').href
    },
  }
  const hooks = effectHooks()
  const { module } = loadClient({ location, history }, hooks)
  const listed = ['s_main', 's_worker', 's_created', 's_child']
  const fake = fakeContext({ listed, workbenchValue })
  fake.ctx.workspaces.list.getSnapshot = () => ({ archivedSessionIds })
  await module.apply(fake.ctx)
  await new Promise(resolve => setImmediate(resolve))
  const workspace = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()
  const sessionsById = Object.fromEntries(listed.map(id => [id, { id }]))
  const render = () => hooks.render(workspace.component, {
    workbench: injected.workbench,
    actions: injected.actions,
    useSessions: selector => selector({ byId: sessionsById, phase: sessionsPhase }),
    useSessionStatus: selector => selector(new Map()),
    usePanelInfo: selector => selector(null),
    contextMenus: fake.ctx.contextMenus,
    useWorkspaces: selector => selector({ archivedSessionIds }),
    focusedSessionId: () => null,
  })
  async function cleanup() {
    await hooks.unmount()
    for (const dispose of fake.effects) {
      if (typeof dispose === 'function') await dispose()
    }
  }
  return { fake, injected, render, hooks, history, location, cleanup }
}

test('v35 deep link opens the target project session without default main navigation', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const fixture = await deepLinkFixture(
      'http://127.0.0.1:18080/?moss_open_session=s_worker&keep=1')
    await fixture.render()
    mock.timers.tick(70)
    assert.deepEqual(fixture.fake.opened, ['s_worker'])
    assert.equal(fixture.fake.menus.some(entry =>
      entry[0] === 'notify' && entry[1] === '目标会话不可用，已打开主会话。'), false)
    assert.equal(fixture.history.replacements.length, 1)
    assert.equal(fixture.history.replacements[0], '/?keep=1')
    assert.ok(!fixture.location.href.includes('moss_open_session'))
    assert.equal(fixture.fake.archived.length, 0)
    await fixture.cleanup()
  } finally {
    mock.timers.reset()
  }
})

test('v35 deep link to main opens main and missing or archived targets fall back with toast', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const mainFixture = await deepLinkFixture(
      'http://127.0.0.1:18080/?moss_open_session=s_main')
    await mainFixture.render()
    mock.timers.tick(70)
    assert.deepEqual(mainFixture.fake.opened, ['s_main'])
    await mainFixture.cleanup()

    const missing = await deepLinkFixture(
      'http://127.0.0.1:18080/?moss_open_session=s_missing')
    await missing.render()
    mock.timers.tick(70)
    assert.deepEqual(missing.fake.opened, ['s_main'])
    assert.ok(missing.fake.menus.some(entry =>
      entry[0] === 'notify' && entry[1] === '目标会话不可用，已打开主会话。'))
    assert.ok(!missing.location.href.includes('moss_open_session'))
    await missing.cleanup()

    const archived = await deepLinkFixture(
      'http://127.0.0.1:18080/?moss_open_session=s_worker',
      { archivedSessionIds: ['s_worker'] })
    await archived.render()
    mock.timers.tick(70)
    assert.deepEqual(archived.fake.opened, ['s_main'])
    assert.ok(archived.fake.menus.some(entry =>
      entry[0] === 'notify' && entry[1] === '目标会话不可用，已打开主会话。'))
    await archived.cleanup()

    const archivedTask = await deepLinkFixture(
      'http://127.0.0.1:18080/?moss_open_session=s_worker',
      {
        workbenchValue: {
          mainSessionId: 's_main',
          tasks: [{
            taskId: 't_1',
            title: '竞品分析',
            status: 'ACTIVE',
            archived: true,
            updatedAt: '2026-12-07T00:00:00Z',
            sessions: [{ sessionId: 's_worker', subagentLabel: '定价收集' }],
            results: [],
          }],
          attention: [],
        },
      })
    await archivedTask.render()
    mock.timers.tick(70)
    assert.deepEqual(archivedTask.fake.opened, ['s_main'])
    assert.ok(archivedTask.fake.menus.some(entry =>
      entry[0] === 'notify' && entry[1] === '目标会话不可用，已打开主会话。'))
    await archivedTask.cleanup()
  } finally {
    mock.timers.reset()
  }
})

test('v35 deep link waits for sessions then times out with fallback and clears the URL', async () => {
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    const fixture = await deepLinkFixture(
      'http://127.0.0.1:18080/?moss_open_session=s_worker',
      { sessionsPhase: 'loading' })
    await fixture.render()
    mock.timers.tick(1000)
    assert.deepEqual(fixture.fake.opened, [])
    mock.timers.tick(15000)
    assert.deepEqual(fixture.fake.opened, ['s_main'])
    assert.ok(fixture.fake.menus.some(entry =>
      entry[0] === 'notify' && entry[1] === '目标会话不可用，已打开主会话。'))
    assert.ok(!fixture.location.href.includes('moss_open_session'))
    await fixture.cleanup()
  } finally {
    mock.timers.reset()
  }
})

function v37EnvelopeMessage(kind, readable, options = {}) {
  const envelope = {
    schema: 'moss.agent.v1',
    messageId: options.messageId ?? `msg_${kind.toLowerCase()}_secret`,
    kind,
    parts: [{ type: 'text', text: readable }],
    ...(options.artifacts !== undefined ? { artifacts: options.artifacts } : {}),
    ...(options.artifactTotal !== undefined ? { artifactTotal: options.artifactTotal } : {}),
    metadata: {
      assignmentId: options.assignmentId ?? `asg_${kind.toLowerCase()}_secret`,
      requestId: options.requestId ?? 'req_v37_secret',
      fromSessionId: options.fromSessionId ?? (kind === 'REPORT' ? 's_worker_secret' : 's_main_secret'),
      toSessionId: options.toSessionId ?? (kind === 'REPORT' ? 's_main_secret' : 's_worker_secret'),
      nodeId: 'server',
      source: kind === 'REPORT' ? 'CHILD_REPORT' : 'MAIN_ASSIGNMENT',
      ...(options.metadata ?? {}),
    },
  }
  return { envelope, text: readable + JSON.stringify(envelope) }
}

function v37RuleMatch(rule, text) {
  return rule.match(text, 0, { read: () => undefined })
}

async function v37Fixture() {
  const hooks = effectHooks()
  const { module } = loadClient({}, hooks)
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()
  assert.equal(fake.userTextRules.length, 1)
  const rule = fake.userTextRules[0]
  assert.equal(rule.id, 'moss-agent-envelope')
  assert.equal(rule.order, 0)
  const block = fake.registrations.find(entry =>
    entry.options.name === 'conversation.user.text.node'
    && entry.options.key === 'moss-agent-envelope')
  assert.ok(block, 'envelope block renderer was not registered')
  assert.equal(block.options.priority, 100)
  const cleanup = () => {
    for (const dispose of fake.effects.splice(0)) {
      if (typeof dispose === 'function') dispose()
    }
    hooks.unmount?.()
  }
  return { hooks, fake, rule, block, cleanup }
}

function v37Find(tree, className) {
  return collectElements(tree).filter(node => classHas(node, className))
}

test('v37: envelope rule requires legacy prefix + canonical envelope and falls back on humans', async t => {
  const { rule, cleanup } = await v37Fixture()
  t.after(cleanup)

  const assignmentReadable = '【来自主会话｜关联：测试指派】\n\n第一行\n第二行'
  const assignment = v37EnvelopeMessage('ASSIGNMENT', assignmentReadable, {
    artifacts: ['files/report.md', '  files/outline with space.md  ', 'price\\list.md', '', 42, null],
  })
  const assignmentNode = v37RuleMatch(rule, assignment.text)
  assert.ok(assignmentNode)
  assert.equal(assignmentNode.id, 'moss-agent-envelope')
  assert.equal(assignmentNode.start, 0)
  assert.equal(assignmentNode.end, assignment.text.length)
  assert.equal(assignmentNode.data.kind, 'ASSIGNMENT')
  assert.equal(assignmentNode.data.title, '主会话指派')
  assert.equal(assignmentNode.data.meta, '关联：测试指派')
  assert.equal(assignmentNode.data.status, '')
  assert.equal(assignmentNode.data.statusKind, '')
  assert.equal(assignmentNode.data.body, '第一行\n第二行')
  assert.deepEqual(assignmentNode.data.artifacts,
    ['files/report.md', 'files/outline with space.md', 'files/price/list.md'])
  assert.equal(assignmentNode.data.artifactTotal, 3)
  assert.equal(assignmentNode.data.artifactSessionId, 's_main_secret')
  const displayData = JSON.stringify({ ...assignmentNode.data, artifactSessionId: undefined })
  for (const hidden of ['asg_assignment_secret', 'req_v37_secret', 'msg_assignment_secret', 's_main_secret', 's_worker_secret']) {
    assert.equal(displayData.includes(hidden), false, `${hidden} must stay hidden`)
  }

  const reportReadable = '【来自子会话｜项目：打招呼测试｜会话：回复你好｜状态：已完成】\n项目 id：t_830d49ecd7e2；会话 id：90d72ab9\n\n结论：\nv37-smoke-1'
  const report = v37EnvelopeMessage('REPORT', reportReadable)
  const reportNode = v37RuleMatch(rule, report.text)
  assert.ok(reportNode)
  assert.equal(reportNode.data.kind, 'REPORT')
  assert.equal(reportNode.data.title, '子会话回报')
  assert.equal(reportNode.data.status, '已完成')
  assert.equal(reportNode.data.statusKind, 'success')
  assert.equal(reportNode.data.reason, '')
  assert.equal(reportNode.data.meta, '项目：打招呼测试 · 会话：回复你好')
  assert.equal(reportNode.data.body, '结论：\nv37-smoke-1')

  const realReportReadable = [
    '【来自子会话｜项目：研究项目｜会话：调研会话｜状态：已完成】',
    '项目 id：t_830d49ecd7e2；会话 id：s_hidden_session',
    '关联：核验价格',
    '',
    '结论：',
    '整理完成',
    '',
    '产物：',
    '- price.md',
    '',
    '完整结果可用 task_get 查看项目 t_830d49ecd7e2。',
  ].join('\n')
  const realReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', realReportReadable, { artifacts: ['price.md'] }).text)
  assert.equal(realReport.data.body, '关联：核验价格\n\n结论：\n整理完成')
  for (const hidden of ['t_830d49ecd7e2', 's_hidden_session', '项目 id', '会话 id', 'task_get', '产物：']) {
    assert.equal(realReport.data.body.includes(hidden), false, `${hidden} must stay out of the clean body`)
  }

  // 失败报告没有生成产物段：最后输出里的产物列表是 Worker 正文，必须保留。
  const failedReportReadable = [
    '【来自子会话｜项目：研究项目｜会话：调研会话｜状态：失败｜原因：error】',
    '项目 id：t_830d49ecd7e2；会话 id：s_hidden_session',
    '',
    '失败原因：',
    '数据源不可达',
    '',
    '最后输出：',
    '部分结果',
    '',
    '产物：',
    '- files/partial.md',
    '',
    '完整结果可用 task_get 查看项目 t_830d49ecd7e2。',
  ].join('\n')
  const failedReport = v37RuleMatch(rule, v37EnvelopeMessage('REPORT', failedReportReadable).text)
  assert.ok(failedReport.data.body.includes('产物：\n- files/partial.md'))
  assert.equal(failedReport.data.body.includes('task_get'), false)

  // 总结内自带产物列表 + 发送方生成列表：只剥离最后生成的列表，保留 Worker 内容与多空行。
  const embeddedReportReadable = [
    '【来自子会话｜项目：研究项目｜会话：调研会话｜状态：已完成】',
    '项目 id：t_830d49ecd7e2；会话 id：s_hidden_session',
    '',
    '结论：',
    '第一段',
    '',
    '',
    '',
    '第二段',
    '',
    '产物：',
    '- 最终报告',
    '',
    '产物：',
    '- files/final.md',
    '',
    '完整结果可用 task_get 查看项目 t_830d49ecd7e2。',
  ].join('\n')
  const embeddedReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', embeddedReportReadable, { artifacts: ['final.md'] }).text)
  assert.equal(embeddedReport.data.body,
    '结论：\n第一段\n\n\n\n第二段\n\n产物：\n- 最终报告')
  assert.equal(embeddedReport.data.body.includes('files/final.md'), false)

  const idMetaReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT',
      '【来自子会话｜项目：t_830d49ecd7e2｜会话：s_worker_secret｜状态：已完成】\n结论').text)
  assert.equal(idMetaReport.data.meta, '')
  const legitMetaReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT',
      '【来自子会话｜项目：t_shirt｜会话：s_plan｜状态：已完成】\n结论').text)
  assert.equal(legitMetaReport.data.meta, '项目：t_shirt · 会话：s_plan')

  const bracketHeaderReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT',
      '【来自子会话｜项目：修复【登录】｜会话：S｜状态：已完成】\n\n结论').text)
  assert.equal(bracketHeaderReport.data.status, '已完成')
  assert.equal(bracketHeaderReport.data.meta, '项目：修复【登录】 · 会话：S')
  assert.equal(bracketHeaderReport.data.body, '结论')

  const preservedLinesReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', [
      '【来自子会话｜项目：研究项目｜会话：调研会话｜状态：已完成】',
      '项目 id：t_header；会话 id：s_header',
      '',
      '结论：',
      '项目 id：t_worker；会话 id：s_worker',
      '完整结果可用 task_get 查看项目 t_worker。',
      '保留',
      '完整结果可用 task_get 查看项目 t_header。',
    ].join('\n')).text)
  assert.ok(preservedLinesReport.data.body.includes('项目 id：t_worker；会话 id：s_worker'))
  assert.ok(preservedLinesReport.data.body.includes('完整结果可用 task_get 查看项目 t_worker。'))
  assert.equal(preservedLinesReport.data.body.includes('t_header'), false)

  const trailingBlankReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', [
      '【来自子会话｜项目：p｜会话：s｜状态：失败｜原因：error】',
      '项目 id：t；会话 id：s',
      '',
      '最后输出：',
      'line',
      '',
      '',
      '',
      '完整结果可用 task_get 查看项目 t。',
    ].join('\n')).text)
  assert.ok(trailingBlankReport.data.body.includes('line\n\n'))

  const invalidOnlyArtifactsReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', [
      '【来自子会话｜项目：p｜会话：s｜状态：已完成】',
      '项目 id：t；会话 id：s',
      '',
      '结论：',
      '完成',
      '',
      '产物：',
      '- ../secret.md',
      '',
      '完整结果可用 task_get 查看项目 t。',
    ].join('\n'), { artifacts: ['../secret.md'] }).text)
  assert.deepEqual(invalidOnlyArtifactsReport.data.artifacts, [])
  assert.equal(invalidOnlyArtifactsReport.data.body.includes('产物：'), false)
  assert.equal(invalidOnlyArtifactsReport.data.body.includes('../secret.md'), false)

  const trimmedSession = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT',
      '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n结论',
      { fromSessionId: ' s_worker ' }).text)
  assert.equal(trimmedSession.data.artifactSessionId, 's_worker')

  const unsafeArtifacts = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n结论', {
      artifacts: [
        '../secret.md', '/etc/passwd', 'C:/Users/me/x.md', './C:/Users/me/x.md',
        './C:\\Users\\me\\x.md', 'bad\nname.md', 'report\u202Etxt.exe',
        'price.md\u2028- files/fake.md', '\ud800.md', 'files/ok.md',
      ],
    }).text)
  assert.deepEqual(unsafeArtifacts.data.artifacts, ['files/ok.md'])
  assert.equal(unsafeArtifacts.data.artifactTotal, 1)

  const cappedArtifacts = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n结论', {
      artifacts: ['a.md', 'b.md'],
      artifactTotal: 150,
    }).text)
  assert.equal(cappedArtifacts.data.artifactTotal, 150)

  const sanitizedPrefix = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT',
      '【来自子会话｜项目：\u202eabc\u2066｜会话：s｜状态：已完成｜原因：e\u202ex】\n\n结论').text)
  assert.equal(sanitizedPrefix.data.meta, '项目： abc · 会话：s')
  assert.equal(sanitizedPrefix.data.status, '已完成')
  assert.equal(sanitizedPrefix.data.reason, '原因：e x')
  const sanitizedAssignment = v37RuleMatch(rule,
    v37EnvelopeMessage('ASSIGNMENT', '【来自主会话｜关联：\u202e关联\u2066】\n\n正文').text)
  assert.equal(sanitizedAssignment.data.meta, '关联： 关联')

  const failedWithArtifacts = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', [
      '【来自子会话｜项目：p｜会话：s｜状态：失败｜原因：error】',
      '项目 id：t；会话 id：s',
      '',
      '最后输出：',
      '部分',
      '',
      '产物：',
      '- files/partial.md',
      '',
      '完整结果可用 task_get 查看项目 t。',
    ].join('\n'), { artifacts: ['partial.md'] }).text)
  assert.ok(failedWithArtifacts.data.body.includes('产物：'))
  assert.ok(failedWithArtifacts.data.body.includes('- files/partial.md'))

  const trailingAfterTaskGet = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', [
      '【来自子会话｜项目：p｜会话：s｜状态：已完成】',
      '',
      '结论：',
      '完成',
      '',
      '完整结果可用 task_get 查看项目 t。',
      '',
      '',
    ].join('\n')).text)
  assert.equal(trailingAfterTaskGet.data.body, '结论：\n完成')

  const multilineAssignment = v37RuleMatch(rule,
    v37EnvelopeMessage('ASSIGNMENT', '【来自主会话｜关联：第一行\n第二行｜补充】\n\n\n保留前导\n正文').text)
  assert.equal(multilineAssignment.data.meta, '关联：第一行 第二行｜补充')
  assert.equal(multilineAssignment.data.body, '\n保留前导\n正文')
  const multilineReport = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT',
      '【来自子会话｜项目：第一行\n第二行｜会话：测试｜状态：失败｜原因：原因一\n原因二】\n\n失败正文').text)
  assert.equal(multilineReport.data.status, '失败')
  assert.equal(multilineReport.data.statusKind, 'error')
  assert.equal(multilineReport.data.reason, '原因：原因一 原因二')
  assert.equal(multilineReport.data.meta, '项目：第一行 第二行 · 会话：测试')
  assert.equal(multilineReport.data.body, '失败正文')

  const failedReadable = '【来自子会话｜项目：竞品分析｜会话：定价收集｜状态：失败｜原因：error】\n\n采集失败'
  const failedNode = v37RuleMatch(rule, v37EnvelopeMessage('REPORT', failedReadable).text)
  assert.ok(failedNode)
  assert.equal(failedNode.data.status, '失败')
  assert.equal(failedNode.data.statusKind, 'error')
  assert.equal(failedNode.data.reason, '原因：error')
  assert.equal(failedNode.data.meta, '项目：竞品分析 · 会话：定价收集')

  const neutralNode = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', '【来自子会话｜项目：p｜会话：s｜状态：等待中】\n正文').text)
  assert.equal(neutralNode.data.statusKind, 'neutral')

  const missingStatusNode = v37RuleMatch(rule,
    v37EnvelopeMessage('REPORT', '【来自子会话｜项目：p｜会话：s】\n正文').text)
  assert.equal(missingStatusNode.data.status, '')
  assert.equal(missingStatusNode.data.statusKind, '')

  // Human text / malformed / non-canonical forms stay plain text.
  assert.equal(v37RuleMatch(rule, '普通人类消息'), undefined)
  assert.equal(v37RuleMatch(rule, assignment.envelope === null ? '' : JSON.stringify(assignment.envelope)), undefined)
  assert.equal(v37RuleMatch(rule, `${assignmentReadable}${JSON.stringify(assignment.envelope)}\n`), undefined)
  assert.equal(v37RuleMatch(rule, `${assignmentReadable}${JSON.stringify(assignment.envelope, null, 2)}`), undefined)
  assert.equal(v37RuleMatch(rule, '【来自主会话｜关联：损坏】\n\n正文 {bad json'), undefined)
  assert.equal(v37RuleMatch(rule, `正文 ${JSON.stringify(v37EnvelopeMessage('REPORT', reportReadable).envelope)}`), undefined)
  assert.equal(v37RuleMatch(rule, '【来自主会话｜关联：错配】\n\n' + JSON.stringify(v37EnvelopeMessage('REPORT', reportReadable).envelope)), undefined)
  assert.equal(v37RuleMatch(rule, '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n正文' + JSON.stringify(v37EnvelopeMessage('ASSIGNMENT', assignmentReadable).envelope)), undefined)
  assert.equal(rule.match(assignment.text, 1, { read: () => undefined }), undefined)

  const brokenMetadata = v37EnvelopeMessage('REPORT', reportReadable, { metadata: { assignmentId: '' } })
  assert.equal(v37RuleMatch(rule, brokenMetadata.text), undefined)
  const missingFrom = v37EnvelopeMessage('REPORT', reportReadable, { metadata: { fromSessionId: '' } })
  assert.equal(v37RuleMatch(rule, missingFrom.text), undefined)
  const missingTo = v37EnvelopeMessage('REPORT', reportReadable, { metadata: { toSessionId: '   ' } })
  assert.equal(v37RuleMatch(rule, missingTo.text), undefined)
  const missingMessageId = v37EnvelopeMessage('REPORT', reportReadable, { messageId: '   ' })
  assert.equal(v37RuleMatch(rule, missingMessageId.text), undefined)
  const nonObjectEnvelope = '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n正文' + JSON.stringify([{ schema: 'moss.agent.v1' }])
  assert.equal(v37RuleMatch(rule, nonObjectEnvelope), undefined)
})

test('v37: renders Assignment/Report cards with copy action, full body and no internal ids', async t => {
  const { hooks, fake, rule, block, cleanup } = await v37Fixture()
  t.after(cleanup)
  const readable = [
    '【来自子会话｜项目：内容生产｜会话：周报整理｜状态：已完成】',
    '项目 id：t_secret_project；会话 id：s_secret_worker',
    '',
    '结论：',
    'v37-smoke-1',
    '',
    '产物：',
    '- v37-smoke.md',
    '',
    '完整结果可用 task_get 查看项目 t_secret_project。',
  ].join('\n')
  const message = v37EnvelopeMessage('REPORT', readable, { artifacts: ['v37-smoke.md'] })
  const node = v37RuleMatch(rule, message.text)
  const tree = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    openArtifact: () => {},
  })
  assert.equal(tree.type, 'span')
  assert.equal(tree.props.role, 'group')
  assert.equal(tree.props['aria-label'], '子会话回报')
  assert.equal(tree.props['data-moss-envelope'], 'REPORT')
  assert.ok(classHas(tree, 'mw-envelope-block'))
  assert.ok(classHas(tree, 'is-report'))
  const text = textOf(tree)
  assert.ok(text.includes('子会话回报'))
  assert.ok(text.includes('已完成'))
  assert.ok(text.includes('项目：内容生产 · 会话：周报整理'))
  assert.ok(text.includes('v37-smoke-1'))
  assert.ok(text.includes('files/v37-smoke.md'))
  for (const hidden of ['asg_report_secret', 'req_v37_secret', 'msg_report_secret',
    's_worker_secret', 's_main_secret', 's_current_secret', 'moss.agent.v1',
    't_secret_project', 's_secret_worker', '项目 id', '会话 id', 'task_get', '产物：']) {
    assert.equal(text.includes(hidden), false, `${hidden} must not be rendered`)
  }
  const copyButton = v37Find(tree, 'mw-envelope-copy')[0]
  assert.ok(copyButton)
  assert.equal(copyButton.props['aria-label'], '复制正文')
  assert.equal(copyButton.props.title, undefined)
  assert.equal(textOf(copyButton), '')
  assert.equal(v37Find(copyButton, 'copy-icon').length, 1)
  assert.equal(v37Find(copyButton, 'copy-check').length, 1)
  const artifactButton = v37Find(tree, 'mw-envelope-artifact')[0]
  assert.ok(artifactButton)
  assert.equal(artifactButton.props['aria-label'], '打开产物 files/v37-smoke.md')
  assert.equal(v37Find(tree, 'mw-envelope-toggle').length, 0)
  assert.equal(fake.opened.length, 0)

  const assignment = v37EnvelopeMessage('ASSIGNMENT',
    '【来自主会话｜关联：整理周报】\n\n汇总本周进展\n列出风险')
  const assignmentTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule, assignment.text),
    sessionId: 's_worker_secret',
    openArtifact: () => {},
  })
  assert.equal(assignmentTree.props['aria-label'], '主会话指派')
  assert.equal(v37Find(assignmentTree, 'mw-envelope-status').length, 0)
  const assignmentText = textOf(assignmentTree)
  assert.ok(assignmentText.includes('主会话指派'))
  assert.ok(assignmentText.includes('关联：整理周报'))
  assert.ok(assignmentText.includes('汇总本周进展\n列出风险'))
  for (const hidden of ['asg_assignment_secret', 'req_v37_secret', 'msg_assignment_secret',
    's_main_secret', 's_worker_secret', 'moss.agent.v1']) {
    assert.equal(assignmentText.includes(hidden), false, `${hidden} must not be rendered`)
  }

  const failed = v37EnvelopeMessage('REPORT', '【来自子会话｜项目：竞品分析｜会话：定价收集｜状态：失败｜原因：error】\n\n采集失败')
  const failedTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule, failed.text),
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.ok(classHas(failedTree, 'is-failed'))
  assert.ok(textOf(failedTree).includes('失败'))
  assert.ok(textOf(failedTree).includes('原因：error'))

  const neutral = v37EnvelopeMessage('REPORT',
    '【来自子会话｜项目：等待项目｜会话：等待会话｜状态：等待中】\n\n需要确认')
  const neutralTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule, neutral.text),
    sessionId: 's_current',
    openArtifact: () => {},
  })
  const neutralBadge = v37Find(neutralTree, 'mw-envelope-status')[0]
  assert.ok(neutralBadge)
  assert.ok(classHas(neutralBadge, 'is-neutral'))
  assert.equal(textOf(neutralBadge), '等待中')
  assert.equal(classHas(neutralTree, 'is-failed'), false)

  const longReportBody = Array.from({ length: 13 }, (_, index) => `第 ${index + 1} 行`).join('\n')
  const longReport = v37EnvelopeMessage('REPORT',
    `【来自子会话｜项目：内容生产｜会话：周报整理｜状态：已完成】\n${longReportBody}`)
  const longReportNode = v37RuleMatch(rule, longReport.text)
  let longReportTree = await hooks.render(block.component, {
    node: longReportNode,
    sessionId: 's_current',
    openArtifact: () => {},
  })
  let reportToggle = v37Find(longReportTree, 'mw-envelope-toggle')[0]
  assert.ok(reportToggle)
  assert.equal(reportToggle.props['aria-expanded'], false)
  const reportBodyId = v37Find(longReportTree, 'mw-envelope-body')[0].props.id
  assert.equal(reportToggle.props['aria-controls'], reportBodyId)
  assert.equal(v37Find(longReportTree, 'mw-envelope-body')[0].props['aria-hidden'], 'true')
  reportToggle.props.onClick()
  longReportTree = await hooks.render(block.component, {
    node: longReportNode,
    sessionId: 's_current',
    openArtifact: () => {},
  })
  reportToggle = v37Find(longReportTree, 'mw-envelope-toggle')[0]
  assert.equal(reportToggle.props['aria-expanded'], true)
  assert.equal(v37Find(longReportTree, 'mw-envelope-body')[0].props['aria-hidden'], undefined)
  assert.equal(textOf(reportToggle), '收起')
  reportToggle.props.onClick()
  longReportTree = await hooks.render(block.component, {
    node: longReportNode,
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.equal(v37Find(longReportTree, 'mw-envelope-toggle')[0].props['aria-expanded'], false)

  const longBody = Array.from({ length: 13 }, (_, index) => `第 ${index + 1} 行`).join('\n')
  const longAssignment = v37EnvelopeMessage('ASSIGNMENT', `【来自主会话｜关联：长指派】\n\n${longBody}`)
  const longNode = v37RuleMatch(rule, longAssignment.text)
  let longTree = await hooks.render(block.component, {
    node: longNode,
    sessionId: 's_current',
    openArtifact: () => {},
  })
  let toggle = v37Find(longTree, 'mw-envelope-toggle')[0]
  assert.ok(toggle)
  assert.equal(toggle.props['aria-expanded'], false)
  assert.equal(textOf(toggle), '展开全文')
  assert.ok(classHas(v37Find(longTree, 'mw-envelope-body-wrap')[0], 'is-collapsed'))
  toggle.props.onClick()
  longTree = await hooks.render(block.component, {
    node: longNode,
    sessionId: 's_current',
    openArtifact: () => {},
  })
  toggle = v37Find(longTree, 'mw-envelope-toggle')[0]
  assert.equal(toggle.props['aria-expanded'], true)
  assert.equal(textOf(toggle), '收起')
  assert.equal(classHas(v37Find(longTree, 'mw-envelope-body-wrap')[0], 'is-collapsed'), false)
  toggle.props.onClick()
  longTree = await hooks.render(block.component, {
    node: longNode,
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.equal(v37Find(longTree, 'mw-envelope-toggle')[0].props['aria-expanded'], false)

  const charLong = v37EnvelopeMessage('ASSIGNMENT', `【来自主会话｜关联：长字符】\n\n${'字'.repeat(1001)}`)
  const charLongTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule, charLong.text),
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.equal(v37Find(charLongTree, 'mw-envelope-toggle').length, 1)

  const charExact = v37EnvelopeMessage('ASSIGNMENT', `【来自主会话｜关联：刚好】\n\n${'字'.repeat(1000)}`)
  const charExactTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule, charExact.text),
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.equal(v37Find(charExactTree, 'mw-envelope-toggle').length, 0)

  const exactlyTwelveLines = Array.from({ length: 12 }, (_, index) => `第 ${index + 1} 行`).join('\n')
  const shortTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule,
      v37EnvelopeMessage('ASSIGNMENT', `【来自主会话｜关联：短】\n\n${exactlyTwelveLines}`).text),
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.equal(v37Find(shortTree, 'mw-envelope-toggle').length, 0)

  const trailingNewlineTree = await hooks.render(block.component, {
    node: v37RuleMatch(rule,
      v37EnvelopeMessage('ASSIGNMENT',
        `【来自主会话｜关联：尾换行】\n\n${exactlyTwelveLines}\n`).text),
    sessionId: 's_current',
    openArtifact: () => {},
  })
  assert.equal(v37Find(trailingNewlineTree, 'mw-envelope-toggle').length, 0)

  const compactTree = await hooks.render(block.component, {
    node: longReportNode,
    sessionId: 's_current',
    interactive: false,
    openArtifact: () => {},
  })
  assert.ok(classHas(compactTree, 'mw-envelope-compact'))
  assert.equal(v37Find(compactTree, 'mw-envelope-block').length, 0)
  assert.equal(v37Find(compactTree, 'mw-envelope-copy').length, 0)
  assert.equal(v37Find(compactTree, 'mw-envelope-artifact').length, 0)
  const compactText = textOf(compactTree)
  assert.ok(compactText.includes('子会话回报'))
  assert.ok(compactText.includes('已完成'))
  for (const hidden of ['s_worker_secret', 'asg_report_secret', 'moss.agent.v1']) {
    assert.equal(compactText.includes(hidden), false, `${hidden} must stay hidden in compact preview`)
  }
})

test('v37: copies only the full clean body and toggles the icon feedback', async t => {
  const { hooks, rule, block, cleanup } = await v37Fixture()
  t.after(cleanup)
  const bodyLines = Array.from({ length: 13 }, (_, index) => `正文第 ${index + 1} 行`).join('\n')
  const body = `结论：\n${bodyLines}`
  const message = v37EnvelopeMessage('REPORT',
    [
      '【来自子会话｜项目：项目甲｜会话：会话乙｜状态：已完成】',
      '项目 id：t_copy_secret；会话 id：s_copy_secret',
      '',
      body,
      '',
      '产物：',
      '- files/a.md',
      '',
      '完整结果可用 task_get 查看项目 t_copy_secret。',
    ].join('\n'),
    { artifacts: ['files/a.md'] })
  const node = v37RuleMatch(rule, message.text)
  const props = { node, sessionId: 's_current', openArtifact: () => {} }
  const copied = []
  const previousNavigator = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: { clipboard: { writeText: async value => { copied.push(value) } } },
  })
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    let tree = await hooks.render(block.component, props)
    const copy = () => v37Find(tree, 'mw-envelope-copy')[0]
    assert.equal(copy().props['aria-label'], '复制正文')
    copy().props.onClick()
    await Promise.resolve()
    await Promise.resolve()
    assert.deepEqual(copied, [body])
    tree = await hooks.render(block.component, props)
    assert.ok(classHas(copy(), 'is-copied'))
    assert.ok(v37Find(tree, 'mw-envelope-notice').length === 1)
    assert.equal(textOf(v37Find(tree, 'mw-envelope-notice')[0]), '已复制正文')
    mock.timers.tick(1600)
    tree = await hooks.render(block.component, props)
    assert.equal(classHas(copy(), 'is-copied'), false)
    assert.equal(v37Find(tree, 'mw-envelope-notice').length, 1)
    mock.timers.tick(200)
    tree = await hooks.render(block.component, props)
    assert.equal(v37Find(tree, 'mw-envelope-notice').length, 0)
    // Copy failure still leaves the card usable and announces the failure.
    Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { clipboard: {} } })
    copy().props.onClick()
    await Promise.resolve()
    await Promise.resolve()
    tree = await hooks.render(block.component, props)
    assert.equal(textOf(v37Find(tree, 'mw-envelope-notice')[0]), '无法复制正文')
    assert.ok(v37Find(tree, 'mw-envelope-copy').length === 1)
  } finally {
    mock.timers.reset()
    if (previousNavigator === undefined) delete globalThis.navigator
    else Object.defineProperty(globalThis, 'navigator', previousNavigator)
  }
})

test('v37: copies through the textarea fallback, cleans up and restores focus', async t => {
  const { hooks, rule, block, cleanup } = await v37Fixture()
  t.after(cleanup)
  const node = v37RuleMatch(rule,
    v37EnvelopeMessage('ASSIGNMENT', '【来自主会话｜关联：复制回退】\n\n回退正文').text)
  const props = { node, sessionId: 's_current', openArtifact: () => {} }
  const previousNavigator = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  const previousDocument = Object.getOwnPropertyDescriptor(globalThis, 'document')
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: {} })
  let focused = 0
  let appended = null
  let removed = null
  let copySucceeds = true
  const areaAttrs = []
  const area = {
    style: {},
    value: '',
    setAttribute(name, value) { areaAttrs.push([name, value]) },
    focus() {},
    select() {},
    remove() { removed = area },
  }
  Object.defineProperty(globalThis, 'document', {
    configurable: true,
    value: {
      activeElement: { focus() { focused += 1 } },
      body: {
        appendChild(element) { appended = element },
        removeChild(element) { removed = element },
      },
      createElement(tag) {
        assert.equal(tag, 'textarea')
        return area
      },
      execCommand(command) {
        assert.equal(command, 'copy')
        if (!copySucceeds) throw new Error('copy failed')
        return true
      },
    },
  })
  mock.timers.enable({ apis: ['setTimeout'] })
  try {
    let tree = await hooks.render(block.component, props)
    v37Find(tree, 'mw-envelope-copy')[0].props.onClick()
    await Promise.resolve()
    await Promise.resolve()
    assert.equal(appended, area)
    assert.equal(removed, area)
    assert.equal(area.value, '回退正文')
    assert.deepEqual(areaAttrs, [['readonly', '']])
    assert.equal(area.style.position, 'fixed')
    assert.equal(area.style.top, '0')
    assert.equal(area.style.left, '0')
    assert.equal(focused, 1)
    tree = await hooks.render(block.component, props)
    assert.equal(textOf(v37Find(tree, 'mw-envelope-notice')[0]), '已复制正文')
    mock.timers.tick(2000)
    tree = await hooks.render(block.component, props)
    assert.equal(v37Find(tree, 'mw-envelope-notice').length, 0)

    copySucceeds = false
    appended = null
    removed = null
    v37Find(tree, 'mw-envelope-copy')[0].props.onClick()
    await Promise.resolve()
    await Promise.resolve()
    assert.equal(appended, area)
    assert.equal(removed, area)
    assert.equal(focused, 2)
    tree = await hooks.render(block.component, props)
    assert.equal(textOf(v37Find(tree, 'mw-envelope-notice')[0]), '无法复制正文')
  } finally {
    mock.timers.reset()
    if (previousNavigator === undefined) delete globalThis.navigator
    else Object.defineProperty(globalThis, 'navigator', previousNavigator)
    if (previousDocument === undefined) delete globalThis.document
    else Object.defineProperty(globalThis, 'document', previousDocument)
  }
})

test('v37: opens artifacts through sidebarRight with sender-session authority and folds many', async t => {
  const { hooks, fake, rule, block, cleanup } = await v37Fixture()
  t.after(cleanup)
  const opened = []
  fake.ctx.get = name => name === 'sidebarRight'
    ? { openResource: address => { opened.push(address) } }
    : undefined
  const injected = block.options.inject()
  const artifacts = Array.from({ length: 25 }, (_, index) =>
    index === 0 ? 'price list.md' : `artifact-${index + 1}.md`)
  const message = v37EnvelopeMessage('REPORT',
    '【来自子会话｜项目：竞品分析｜会话：定价收集｜状态：已完成】\n\n结论',
    { artifacts })
  const node = v37RuleMatch(rule, message.text)
  const props = { node, sessionId: 's_current_secret', ...injected }
  let tree = await hooks.render(block.component, props)
  assert.equal(v37Find(tree, 'mw-envelope-artifact').length, 4)
  assert.equal(textOf(v37Find(tree, 'mw-envelope-artifact-more')[0]), '还有 21 项')
  const first = v37Find(tree, 'mw-envelope-artifact')[0]
  first.props.onClick()
  assert.deepEqual(opened, ['dsh-resource://file/session/s_worker_secret/files/price%20list.md'])

  const more = v37Find(tree, 'mw-envelope-artifact-more')[0]
  assert.equal(more.props['aria-expanded'], false)
  more.props.onClick()
  tree = await hooks.render(block.component, props)
  assert.equal(v37Find(tree, 'mw-envelope-artifact').length, 20)
  assert.equal(v37Find(tree, 'mw-envelope-artifact-more')[0].props['aria-expanded'], true)
  assert.equal(textOf(v37Find(tree, 'mw-envelope-artifact-more')[0]), '收起产物')
  assert.equal(textOf(v37Find(tree, 'mw-envelope-artifacts-overflow')[0]), '等共 25 项')
  v37Find(tree, 'mw-envelope-artifact-more')[0].props.onClick()
  tree = await hooks.render(block.component, props)
  assert.equal(v37Find(tree, 'mw-envelope-artifact').length, 4)

  const noSidebarTree = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
  })
  assert.equal(v37Find(noSidebarTree, 'mw-envelope-notice').length, 0)
  v37Find(noSidebarTree, 'mw-envelope-artifact')[0].props.onClick()
  const failedTree = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
  })
  assert.equal(textOf(v37Find(failedTree, 'mw-envelope-notice')[0]), '无法打开该产物')

  fake.ctx.sidebarRight = undefined
  fake.ctx.get = () => undefined
  const noServiceTree = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    ...block.options.inject(),
  })
  v37Find(noServiceTree, 'mw-envelope-artifact')[0].props.onClick()
  const noServiceFailed = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    ...block.options.inject(),
  })
  assert.equal(textOf(v37Find(noServiceFailed, 'mw-envelope-notice')[0]), '无法打开该产物')

  fake.ctx.get = () => ({})
  const noOpenResourceTree = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    ...block.options.inject(),
  })
  v37Find(noOpenResourceTree, 'mw-envelope-artifact')[0].props.onClick()
  const noOpenResourceFailed = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    ...block.options.inject(),
  })
  assert.equal(textOf(v37Find(noOpenResourceFailed, 'mw-envelope-notice')[0]), '无法打开该产物')

  fake.ctx.get = name => name === 'sidebarRight'
    ? { openResource: () => { throw new Error('gone') } }
    : undefined
  const throwingTree = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    ...block.options.inject(),
  })
  v37Find(throwingTree, 'mw-envelope-artifact')[0].props.onClick()
  const thrownNotice = await hooks.render(block.component, {
    node,
    sessionId: 's_current_secret',
    ...block.options.inject(),
  })
  assert.equal(textOf(v37Find(thrownNotice, 'mw-envelope-notice')[0]), '无法打开该产物')

  // 5–20 项：前 4 项 + 还有 N 项；展开后全部可见且无 overflow。
  const fiveMessage = v37EnvelopeMessage('REPORT',
    '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n\n结论',
    { artifacts: ['a.md', 'b.md', 'c.md', 'd.md', 'e.md'] })
  const fiveNode = v37RuleMatch(rule, fiveMessage.text)
  let fiveTree = await hooks.render(block.component, {
    node: fiveNode, sessionId: 's_current', ...block.options.inject(),
  })
  assert.equal(v37Find(fiveTree, 'mw-envelope-artifact').length, 4)
  assert.equal(textOf(v37Find(fiveTree, 'mw-envelope-artifact-more')[0]), '还有 1 项')
  v37Find(fiveTree, 'mw-envelope-artifact-more')[0].props.onClick()
  fiveTree = await hooks.render(block.component, {
    node: fiveNode, sessionId: 's_current', ...block.options.inject(),
  })
  assert.equal(v37Find(fiveTree, 'mw-envelope-artifact').length, 5)
  assert.equal(textOf(v37Find(fiveTree, 'mw-envelope-artifact-more')[0]), '收起产物')
  assert.equal(v37Find(fiveTree, 'mw-envelope-artifacts-overflow').length, 0)
  assert.deepEqual(
    v37Find(fiveTree, 'mw-envelope-artifact').map(button => button.props['aria-label']),
    ['打开产物 files/a.md', '打开产物 files/b.md', '打开产物 files/c.md',
      '打开产物 files/d.md', '打开产物 files/e.md'])
  v37Find(fiveTree, 'mw-envelope-artifact-more')[0].props.onClick()
  fiveTree = await hooks.render(block.component, {
    node: fiveNode, sessionId: 's_current', ...block.options.inject(),
  })
  assert.equal(v37Find(fiveTree, 'mw-envelope-artifact').length, 4)
  assert.equal(textOf(v37Find(fiveTree, 'mw-envelope-artifact-more')[0]), '还有 1 项')

  const twentyMessage = v37EnvelopeMessage('REPORT',
    '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n\n结论',
    { artifacts: Array.from({ length: 20 }, (_, index) => `item-${index + 1}.md`) })
  const twentyNode = v37RuleMatch(rule, twentyMessage.text)
  let twentyTree = await hooks.render(block.component, {
    node: twentyNode, sessionId: 's_current', ...block.options.inject(),
  })
  assert.equal(textOf(v37Find(twentyTree, 'mw-envelope-artifact-more')[0]), '还有 16 项')
  v37Find(twentyTree, 'mw-envelope-artifact-more')[0].props.onClick()
  twentyTree = await hooks.render(block.component, {
    node: twentyNode, sessionId: 's_current', ...block.options.inject(),
  })
  assert.equal(v37Find(twentyTree, 'mw-envelope-artifact').length, 20)
  assert.equal(v37Find(twentyTree, 'mw-envelope-artifacts-overflow').length, 0)

  // Missing routing metadata falls back to the current session.
  fake.ctx.get = name => name === 'sidebarRight'
    ? { openResource: address => { opened.push(address) } }
    : undefined
  const fallbackNode = { ...node, data: { ...node.data, artifactSessionId: '' } }
  const fallbackTree = await hooks.render(block.component, {
    node: fallbackNode,
    sessionId: 's_fallback',
    ...block.options.inject(),
  })
  v37Find(fallbackTree, 'mw-envelope-artifact')[0].props.onClick()
  assert.equal(opened.at(-1),
    'dsh-resource://file/session/s_fallback/files/price%20list.md')
})

test('v37: async artifact open rejection announces failure', async t => {
  const { hooks, rule, block, cleanup } = await v37Fixture()
  t.after(cleanup)
  const node = v37RuleMatch(rule, v37EnvelopeMessage('REPORT',
    '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n\n结论',
    { artifacts: ['note.md'] }).text)
  const props = {
    node,
    sessionId: 's_current',
    openArtifact: () => Promise.reject(new Error('preview failed')),
  }
  let tree = await hooks.render(block.component, props)
  v37Find(tree, 'mw-envelope-artifact')[0].props.onClick()
  await Promise.resolve()
  await Promise.resolve()
  tree = await hooks.render(block.component, props)
  assert.equal(textOf(v37Find(tree, 'mw-envelope-notice')[0]), '无法打开该产物')
})

test('v37: false artifact open result announces failure', async t => {
  const { hooks, rule, block, cleanup } = await v37Fixture()
  t.after(cleanup)
  const node = v37RuleMatch(rule, v37EnvelopeMessage('REPORT',
    '【来自子会话｜项目：p｜会话：s｜状态：已完成】\n\n结论',
    { artifacts: ['note.md'] }).text)
  const props = {
    node,
    sessionId: 's_current',
    openArtifact: () => false,
  }
  let tree = await hooks.render(block.component, props)
  v37Find(tree, 'mw-envelope-artifact')[0].props.onClick()
  tree = await hooks.render(block.component, props)
  assert.equal(textOf(v37Find(tree, 'mw-envelope-notice')[0]), '无法打开该产物')
})

test('v37: envelope CSS resets the user bubble shell and keeps card semantics', () => {
  const flow = ':is([data-chat-flow-kind="user"]:has(.mw-envelope-block), [data-chat-flow-kind="steering"]:has(.mw-envelope-block))'
  assert.ok(source.includes(flow + ' [data-message-bubble]:has(.mw-envelope-block){max-width:none!important;width:100%!important;padding:0!important'))
  assert.ok(source.includes(flow + ' [data-slot-factory="conversation.chat.user.content"]>div:has([data-message-bubble] .mw-envelope-block){max-width:min(620px,92%)!important;width:100%!important}'))
  assert.doesNotMatch(source, /\[data-slot-factory="conversation\.chat\.user\.content"\]\{max-width/)
  assert.ok(source.includes('@media (max-width:767px){\n  ' + flow + ' [data-slot-factory="conversation.chat.user.content"]>div:has([data-message-bubble] .mw-envelope-block){max-width:94%!important}'))
  assert.ok(source.includes(':is([data-chat-flow-kind="user"], [data-chat-flow-kind="steering"]):has(.mw-envelope-block) .mw-envelope-block{width:100%}'))
  assert.match(source, /\.mw-envelope-compact\{[^}]*text-overflow:ellipsis;white-space:nowrap/)
  assert.match(source, /\.mw-envelope-block\.is-report\.is-failed\{--env-accent:var\(--dsw-alias-state-error-primary\)/)
  assert.match(source, /\.mw-envelope-copy\{[^}]*width:28px;height:28px/)
  assert.match(source, /@media \(max-width:767px\)\{[\s\S]*?\.mw-envelope-copy\{width:32px;height:32px\}/)
  assert.match(source, /@media \(prefers-reduced-motion:reduce\)\{/)
  assert.doesNotMatch(source, /\.mw-envelope-badge\{/)
})

test('confirmation cards accept lowercase statuses and anchor to the latest turn', async t => {
  const baseHooks = effectHooks()
  const unsubscribes = []
  const hooks = {
    ...baseHooks,
    useCallback(callback) { return callback },
    useSyncExternalStore(subscribe, getSnapshot) {
      if (typeof subscribe === 'function') {
        const unsubscribe = subscribe(() => {})
        if (typeof unsubscribe === 'function') unsubscribes.push(unsubscribe)
      }
      return typeof getSnapshot === 'function' ? getSnapshot() : undefined
    },
  }
  const originalFetch = globalThis.fetch
  globalThis.fetch = async () => ({ ok: true, json: async () => ({ nodes: [] }) })
  t.after(async () => {
    if (originalFetch === undefined) delete globalThis.fetch
    else globalThis.fetch = originalFetch
    for (const unsubscribe of unsubscribes.splice(0)) unsubscribe()
    await disposeEffects(fake)
    await baseHooks.unmount()
  })

  const { module } = loadClient({}, hooks)
  const fake = fakeContext()
  fake.ctx.remote.mossWorkbench.listConfirmations = async () => ({
    ok: true,
    value: {
      proposals: [
        {
          proposalId: 'cp_pending', kind: 'create_project', status: 'pending',
          title: '周报整理', description: '旧描述', nodeId: 'server',
          nodeName: '服务器（内置）', nodeStatus: 'online',
          createdAt: '2026-12-24T00:00:00Z', expiresAt: '2026-12-24T00:15:00Z',
        },
        {
          proposalId: 'cp_exec', kind: 'create_project', status: 'executing',
          title: '官网改版', description: '描述', nodeId: 'server',
          nodeName: '服务器（内置）', nodeStatus: 'online',
          createdAt: '2026-12-24T00:00:00Z', expiresAt: '2026-12-24T00:15:00Z',
        },
        {
          proposalId: 'cp_old', kind: 'create_project', status: 'confirmed',
          title: '旧项目已确认', description: '', nodeId: 'server',
          nodeName: '服务器（内置）', nodeStatus: 'online',
          createdAt: '2026-12-23T00:00:00Z', expiresAt: '2026-12-23T00:15:00Z',
        },
      ],
    },
  })
  let turnOrder = [2, 5, 9]
  fake.ctx.sessions.binding = sessionId => ({ sessionId })
  fake.ctx.uiConversation.binding = () => ({
    target: name => name === 'chat'
      ? { getSnapshot: () => ({ timeline: { turnOrder } }) }
      : null,
  })
  await module.apply(fake.ctx)
  await settle()

  const card = fake.registrations.find(entry =>
    entry.options.name === 'conversation.chat.turnTail'
    && entry.options.id === 'moss-confirmations')
  assert.ok(card, 'confirmation tail slot was not registered')
  assert.equal(card.options.priority, 100)
  const injected = card.options.inject()
  assert.equal(injected.latestTurnOf('s_main'), 9)
  assert.equal(injected.workbench.getSnapshot().mainSessionId, 's_main')

  const props = { ...injected, sessionId: 's_main', turn: { turn: 9 } }
  let tree = null
  for (let attempt = 0; attempt < 50 && tree === null; attempt += 1) {
    tree = await hooks.render(card.component, props)
    if (tree === null) await new Promise(resolve => setTimeout(resolve, 10))
  }
  assert.ok(tree, 'pending confirmation cards did not render')
  const cards = collectElements(tree).filter(node => classHas(node, 'mw-confirm-card'))
  assert.deepEqual(cards.map(node => node.props['data-proposal-id']), ['cp_pending', 'cp_exec'])
  assert.equal(classHas(cards[0], 'is-pending'), true)
  assert.equal(classHas(cards[1], 'is-executing'), true)
  const text = textOf(tree)
  assert.ok(text.includes('待你确认'))
  assert.ok(text.includes('确认创建项目'))
  assert.ok(text.includes('确认中…'))
  assert.equal(text.includes('旧项目已确认'), false)

  // 待确认提案锚定到 turn 9 后，不会重复认领到其它 turn。
  turnOrder = [2, 3]
  const otherTurn = await hooks.render(card.component, {
    ...props, turn: 3,
  })
  assert.equal(otherTurn, null)

  const dock = fake.registrations.find(entry =>
    entry.options.name === 'conversation.input.dock'
    && entry.options.id === 'moss-confirmations-active')
  assert.ok(dock, 'active confirmation dock slot was not registered')
  assert.equal(dock.options.order, 5)
  turnOrder = [2, 5, 9]
  const dockInjected = dock.options.inject()
  let dockTree = await hooks.render(dock.component, {
    ...dockInjected,
    session: { sessionId: 's_main', running: true },
  })
  assert.ok(dockTree, 'active confirmation card did not render while the turn is running')
  const dockCards = collectElements(dockTree).filter(node => classHas(node, 'mw-confirm-card'))
  assert.deepEqual(dockCards.map(node => node.props['data-proposal-id']), ['cp_pending', 'cp_exec'])
  const dockWrap = collectElements(dockTree).find(node => classHas(node, 'mw-confirmations'))
  assert.ok(dockWrap)
  assert.equal(classHas(dockWrap, 'is-dock'), true)
  assert.match(source, /\.mw-confirmations\.is-dock\{[^}]*max-width:calc\(var\(--dsh-composer-card-max-width/)
  const idleDock = await hooks.render(dock.component, {
    ...dockInjected,
    session: { sessionId: 's_main', running: false },
  })
  assert.equal(idleDock, null)
})

test('server projects share the online folder color without a local status mark', async t => {
  assert.match(source, /body\{--moss-node-online:#2e7d5e;--moss-node-muted:#75807a;--moss-node-incompatible:#8f641f\}/)
  assert.match(source, /body\[data-ds-dark-theme\]\{--moss-node-online:#79ad91;--moss-node-muted:#7c8580;--moss-node-incompatible:#c09a5e\}/)
  assert.match(source, /\.mw-node-folder\.is-server\{color:var\(--moss-node-online\)\}/)
  assert.match(source, /\.mw-node-folder\.is-revoked\{color:var\(--moss-node-muted\)\}/)
  assert.match(source, /\.mw-node-status-text\.is-revoked\{background:color-mix\(in srgb,var\(--moss-node-muted\) 14%,transparent\);color:var\(--moss-node-muted\)\}/)
  assert.match(source, /\.mw-node-dot\.is-incompatible\{background:var\(--moss-node-incompatible\)\}/)
  const fixed = await activeSidebarFixture()
  t.after(() => disposeEffects(fixed.fake))
  const tree = fixed.render()
  const element = collectElements(tree).find(node =>
    typeof node.type === 'function' && node.type.name === 'ProjectFolderIcon')
  assert.ok(element, 'project folder icon element was not rendered')
  const folder = element.type(element.props)
  assert.equal(classHas(folder, 'is-server'), true)
  assert.equal(folder.props['data-node-status'], 'server')
  assert.equal(folder.props['aria-label'], '运行节点：服务器（内置） · 在线')
  const paths = collectElements(folder).filter(node => node.type === 'path')
  assert.deepEqual(paths.map(path => path.props.key), ['folder'])
  assert.ok(paths[0].props.d.startsWith('M6 4h4l2 2h6'))
})

test('local projects use laptop icons with per-status marks', async t => {
  const fixture = await activeSidebarFixture({
    workbenchValue: {
      mainSessionId: 's_main',
      tasks: [
        {
          taskId: 't_local_on', title: '在线本地', nodeId: 'nd-on',
          node: { nodeId: 'nd-on', name: '我的 Mac', status: 'online' },
          sessions: [], results: [],
        },
        {
          taskId: 't_local_off', title: '离线本地', nodeId: 'nd-off',
          node: { nodeId: 'nd-off', name: '旧 Mac', status: 'offline' },
          sessions: [], results: [],
        },
        {
          taskId: 't_local_inc', title: '不兼容本地', nodeId: 'nd-inc',
          node: {
            nodeId: 'nd-inc', name: '待升级 Mac', status: 'incompatible',
            reason: '需要升级 moss node 到 0.2.0。',
          },
          sessions: [], results: [],
        },
        {
          taskId: 't_local_rev', title: '撤销本地', nodeId: 'nd-rev',
          node: {
            nodeId: 'nd-rev', name: '旧项目 Mac', status: 'revoked',
            reason: '管理员已撤销该设备。',
          },
          sessions: [], results: [],
        },
        {
          taskId: 't_local_unk', title: '未知本地', nodeId: 'nd-unk',
          node: {
            nodeId: 'nd-unk', name: '未知 Mac', status: 'unknown',
            reason: '节点注册表暂不可用。',
          },
          sessions: [], results: [],
        },
      ],
      attention: [],
    },
    statuses: new Map(),
  })
  t.after(() => disposeEffects(fixture.fake))
  const tree = fixture.render()
  const elements = collectElements(tree).filter(node =>
    typeof node.type === 'function' && node.type.name === 'ProjectFolderIcon')
  assert.equal(elements.length, 5)
  const byTask = Object.fromEntries(elements.map(element =>
    [element.props.task.taskId, element.type(element.props)]))
  const markOf = icon => {
    const paths = collectElements(icon).filter(node => node.type === 'path')
    assert.deepEqual(paths.map(path => path.props.key), ['screen', 'base', 'mark'])
    return paths[2].props.d
  }
  const onlinePaths = collectElements(byTask.t_local_on).filter(node => node.type === 'path')
  assert.deepEqual(onlinePaths.map(path => path.props.key), ['screen', 'base'])
  assert.equal(classHas(byTask.t_local_on, 'is-online'), true)
  assert.equal(byTask.t_local_on.props['aria-label'], '运行节点：我的 Mac · 在线')
  assert.equal(classHas(byTask.t_local_off, 'is-offline'), true)
  assert.ok(byTask.t_local_off.props['aria-label'].startsWith('运行节点：旧 Mac · 离线'))
  assert.equal(markOf(byTask.t_local_off), 'M4 4l16 16')
  assert.equal(classHas(byTask.t_local_inc, 'is-incompatible'), true)
  assert.equal(byTask.t_local_inc.props['aria-label'],
    '运行节点：待升级 Mac · 需要升级 moss node 到 0.2.0。')
  assert.equal(markOf(byTask.t_local_inc), 'M12 9v4m0 2.5v.5')
  assert.equal(classHas(byTask.t_local_rev, 'is-revoked'), true)
  assert.equal(byTask.t_local_rev.props['aria-label'], '运行节点：旧项目 Mac · 管理员已撤销该设备。')
  assert.equal(markOf(byTask.t_local_rev), 'M9.5 10l5 5m0-5l-5 5')
  assert.equal(classHas(byTask.t_local_unk, 'is-unknown'), true)
  assert.equal(byTask.t_local_unk.props['aria-label'],
    '运行节点：未知 Mac · 状态未知：节点注册表暂不可用。')
  assert.equal(markOf(byTask.t_local_unk), 'M10.2 10.5a1.8 1.8 0 1 1 2.8 1.5c-.6.4-1 .8-1 1.5m0 1.4v.3')
  assert.match(source, /\.mw-node-info-warn\{margin-top:2px;font-size:12px;line-height:18px;color:var\(--moss-node-muted\)\}/)
  assert.match(source, /\.mw-node-info-warn\.is-incompatible\{color:var\(--moss-node-incompatible\)\}/)
  assert.match(source, /\.mw-actions\{display:flex;align-items:center;gap:8px;flex:none\}/)
  assert.match(source, /\.mw-task-row \.mw-actions\{opacity:0;visibility:hidden;gap:1px\}/)
  assert.match(source, /key: 'bound-node', className: 'mw-confirm-bound-node',[\s\S]*?h\(ProjectFolderIcon/)
  assert.match(source, /detail: '如需继续本地工作，请重新配对节点。'/)
  assert.match(source, /detail: '节点状态刷新后会自动更新。'/)
})

test('v48: local session menu stays local and switching to server leaves local mode', async t => {
  const { module } = loadClient()
  const fake = fakeContext({
    listed: ['s_main', 's_server', 's_local', 's_local_done'],
    workbenchValue: {
      mainSessionId: 's_main',
      tasks: [
        {
          taskId: 't_local',
          title: '本地项目',
          nodeId: 'nd_local',
          node: { nodeId: 'nd_local', name: '我的 Mac', status: 'online' },
          sessions: [
            {
              sessionId: 's_local', title: '本地会话', lastActiveAt: '2026-12-28T12:00:00Z',
              completionUnread: true, archived: false,
            },
            {
              sessionId: 's_local_done', title: '已归档本地会话', lastActiveAt: '2026-12-28T11:00:00Z',
              archived: true,
            },
          ],
          results: [],
        },
        {
          taskId: 't_server',
          title: '服务器项目',
          nodeId: 'server',
          sessions: [{ sessionId: 's_server', lastActiveAt: '2026-12-28T10:00:00Z' }],
          results: [],
        },
      ],
      attention: [],
    },
  })
  const calls = []
  const localService = {
    openSession(sessionId, parent) {
      calls.push(['open', sessionId, parent.taskId])
    },
    leaveLocal() {
      calls.push(['leave'])
    },
    async archiveSession(sessionId, archived) {
      calls.push(['archive', sessionId, archived])
    },
    async deleteSession(sessionId) {
      calls.push(['delete', sessionId])
    },
    async refresh() {
      calls.push(['refresh'])
    },
  }
  fake.ctx.get = name => name === 'mossLocalSessions' ? localService : undefined
  t.after(async () => {
    for (const dispose of fake.effects) {
      if (typeof dispose === 'function') await dispose()
    }
  })
  fake.ctx.remote.mossWorkbench.markSessionRead = async input => {
    calls.push(['markRead', input.sessionId])
    return { ok: true, value: {} }
  }
  fake.ctx.remote.mossWorkbench.renameLocalSession = async input => {
    calls.push(['rename', input.sessionId, input.title])
    return { ok: true, value: { title: input.title } }
  }
  await module.apply(fake.ctx)
  await settle()
  const workspace = fake.registrations.find(entry => entry.options.name === 'sidebar.workspaces')
  const injected = workspace.options.inject()

  const provider = fake.contextMenuProviders.find(item => item.id === 'moss.localSession')
  assert.ok(provider)
  assert.equal(provider.target, 'mossLocalSession')
  const labels = sessionId => provider.resolve({ sessionId }).map(item => item.label)
  assert.deepEqual(labels('s_local'),
    ['重命名', '标为已读', '归档会话', '复制 Session ID', '删除会话'])
  assert.deepEqual(labels('s_local_done'),
    ['重命名', '取消归档', '复制 Session ID', '删除会话'])
  assert.deepEqual(labels('s_server'), [])

  const markRead = provider.resolve({ sessionId: 's_local' })
    .find(item => item.id === 'moss-local-read')
  markRead.run()
  await settle()
  assert.deepEqual(calls.find(call => call[0] === 'markRead'), ['markRead', 's_local'])

  injected.actions.openSession('s_local')
  assert.deepEqual(calls.find(call => call[0] === 'open'), ['open', 's_local', 't_local'])
  assert.equal(fake.opened.includes('s_local'), false)

  await injected.actions.archiveSession('s_local')
  assert.deepEqual(calls.find(call => call[0] === 'archive'), ['archive', 's_local', true])
  await injected.actions.setLocalSessionArchived('s_local', false)
  assert.deepEqual(calls.filter(call => call[0] === 'archive').at(-1), ['archive', 's_local', false])
  await injected.actions.renameLocalSession('s_local', '新名字')
  assert.deepEqual(calls.find(call => call[0] === 'rename'), ['rename', 's_local', '新名字'])
  await injected.actions.deleteLocalSession('s_local')
  assert.deepEqual(calls.find(call => call[0] === 'delete'), ['delete', 's_local'])

  injected.actions.openSession('s_server')
  assert.deepEqual(calls.filter(call => call[0] === 'leave').length, 1)
  assert.deepEqual(fake.opened, ['s_server'])
})

test('terminal confirmation cards keep confirmed or cancelled proposal details', async t => {
  const baseHooks = effectHooks()
  const unsubscribes = []
  const hooks = {
    ...baseHooks,
    useCallback(callback) { return callback },
    useSyncExternalStore(subscribe, getSnapshot) {
      if (typeof subscribe === 'function') {
        const unsubscribe = subscribe(() => {})
        if (typeof unsubscribe === 'function') unsubscribes.push(unsubscribe)
      }
      return typeof getSnapshot === 'function' ? getSnapshot() : undefined
    },
  }
  const originalFetch = globalThis.fetch
  const originalLocalStorage = globalThis.localStorage
  const stored = new Map([['moss.confirmations.turnAnchors', JSON.stringify({
    's_main:cp_done': 9, 's_main:cp_cancel': 9, 's_main:cp_expired': 9,
  })]])
  globalThis.localStorage = {
    getItem: key => stored.has(key) ? stored.get(key) : null,
    setItem: (key, value) => { stored.set(key, value) },
  }
  globalThis.fetch = async () => ({ ok: true, json: async () => ({ nodes: [] }) })
  t.after(async () => {
    if (originalFetch === undefined) delete globalThis.fetch
    else globalThis.fetch = originalFetch
    if (originalLocalStorage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = originalLocalStorage
    for (const unsubscribe of unsubscribes.splice(0)) unsubscribe()
    await disposeEffects(fake)
    await baseHooks.unmount()
  })

  const { module } = loadClient({}, hooks)
  const fake = fakeContext()
  fake.ctx.remote.mossWorkbench.listConfirmations = async () => ({
    ok: true,
    value: {
      proposals: [
        {
          proposalId: 'cp_done', kind: 'create_project', status: 'confirmed',
          title: '服务端流程测试1230', description: '服务端流程验证项目',
          nodeId: 'server', nodeName: '服务器（内置）', nodeStatus: 'online',
          createdAt: '2026-12-30T07:46:00Z', expiresAt: '2026-12-30T08:01:00Z',
        },
        {
          proposalId: 'cp_cancel', kind: 'new_session', status: 'cancelled',
          title: '服务端流程测试1230', taskTitle: '服务端流程测试1230',
          label: '服务端会话1230',
          brief: '只回复“服务端回执正常”\n第二行任务说明\n第三行任务说明\n第四行任务说明\n第五行任务说明',
          nodeId: 'server', nodeName: '服务器（内置）', nodeStatus: 'online',
          createdAt: '2026-12-30T07:46:30Z', expiresAt: '2026-12-30T08:01:30Z',
        },
        {
          proposalId: 'cp_expired', kind: 'create_project', status: 'expired',
          title: '过期项目', description: '',
          nodeId: 'server', nodeName: '服务器（内置）', nodeStatus: 'online',
          createdAt: '2026-12-30T07:40:00Z', expiresAt: '2026-12-30T07:55:00Z',
        },
      ],
    },
  })
  fake.ctx.sessions.binding = sessionId => ({ sessionId })
  fake.ctx.uiConversation.binding = () => ({
    target: name => name === 'chat'
      ? { getSnapshot: () => ({ timeline: { turnOrder: [9] } }) }
      : null,
  })
  await module.apply(fake.ctx)
  await settle()

  const card = fake.registrations.find(entry =>
    entry.options.name === 'conversation.chat.turnTail'
    && entry.options.id === 'moss-confirmations')
  assert.ok(card)
  const injected = card.options.inject()
  const props = { ...injected, sessionId: 's_main', turn: { turn: 9 } }
  let tree = null
  for (let attempt = 0; attempt < 50 && tree === null; attempt += 1) {
    tree = await hooks.render(card.component, props)
    if (tree === null) await new Promise(resolve => setTimeout(resolve, 10))
  }
  assert.ok(tree)
  const cards = collectElements(tree).filter(node => classHas(node, 'mw-confirm-card'))
  assert.deepEqual(cards.map(node => node.props['data-proposal-id']),
    ['cp_done', 'cp_cancel', 'cp_expired'])
  assert.equal(classHas(cards[0], 'is-confirmed'), true)
  assert.equal(classHas(cards[1], 'is-cancelled'), true)
  assert.equal(classHas(cards[2], 'is-expired'), true)
  const text = textOf(tree)
  assert.ok(text.includes('已确认'))
  assert.ok(text.includes('项目名称'))
  assert.ok(text.includes('服务端流程测试1230'))
  assert.ok(text.includes('运行节点'))
  assert.ok(text.includes('服务器（内置）'))
  assert.ok(text.includes('项目描述'))
  assert.ok(text.includes('服务端流程验证项目'))
  assert.ok(text.includes('已取消'))
  assert.ok(text.includes('会话'))
  assert.ok(text.includes('服务端会话1230'))
  assert.ok(text.includes('本次任务'))
  assert.ok(text.includes('只回复“服务端回执正常”'))
  assert.ok(text.includes('没有创建或派发任何内容。'))
  assert.ok(text.includes('已过期'))
  assert.ok(text.includes('过期项目'))
  const buttons = collectElements(tree).filter(node => node.type === 'button')
  assert.deepEqual(buttons.map(node => textOf(node)), ['展开全文'])
  const collapsedBlocks = collectElements(tree).filter(node =>
    classHas(node, 'mw-confirm-block-wrap') && classHas(node, 'is-collapsed'))
  assert.equal(collapsedBlocks.length, 1)
  assert.equal(classHas(collapsedBlocks[0], 'is-collapsed'), true)
})
