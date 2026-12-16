import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { mock, test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(join(here, '../src/moss-workbench-client/client.js'), 'utf8')

function loadClient(overrides = {}) {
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
  const effects = []
  const opened = []
  const archived = []
  const panels = []
  const mounted = []
  const calls = []
  const menus = []
  const listed = new Set(['s_main', 's_worker', 's_created', 's_child'])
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
    contextMenus: {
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
    ctx, registrations, effects, opened, archived, panels, mounted, calls, menus, connection,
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
      'contextMenus', 'workspaces', 'connection'])
  assert.equal(fake.mounted.length, 1)
  assert.equal(fake.mounted[0].package, '@moss/workbench-client')
  assert.deepEqual(
    fake.mounted[0].descriptors.map(descriptor => descriptor.method).sort(),
    ['createTask', 'discardTaskSession', 'getPreferences', 'getPromptDefaults',
      'getResultPack', 'getSessionProject', 'getTask', 'getWorkbench', 'linkSessionBranch',
      'linkTaskSession', 'resolveAttention', 'savePreferences', 'updateTask'])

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

function collectElements(tree) {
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

function hasClass(node, name) {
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

    const row = collectElements(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    assert.ok(row, 'session row was not rendered')
    const dot = collectElements(row).find(node => hasClass(node, 'mw-status-dot'))
    assert.ok(dot, 'session status dot was not rendered')
    assert.ok(hasClass(dot, 'is-ongoing'), 'subagent running should keep the parent row ongoing')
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

    const row = collectElements(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    const dot = collectElements(row).find(node => hasClass(node, 'mw-status-dot'))
    assert.ok(dot, 'session status dot was not rendered')
    assert.ok(hasClass(dot, 'is-done'), 'parent should show completion once subagents finish')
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

    const row = collectElements(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    const dot = collectElements(row).find(node => hasClass(node, 'mw-status-dot'))
    assert.ok(dot, 'session status dot was not rendered')
    assert.ok(!hasClass(dot, 'is-ongoing'), 'non-subagent descendants must not mark the parent running')
    assert.ok(hasClass(dot, 'is-done'))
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

    const light = collectElements(tree)
      .find(node => hasClass(node, 'mw-main-session-light'))
    assert.ok(light, 'main session light was not rendered')
    assert.ok(hasClass(light, 'is-running'), 'running descendant should keep the main light ongoing')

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
    const doneLight = collectElements(doneTree)
      .find(node => hasClass(node, 'mw-main-session-light'))
    assert.ok(doneLight, 'done main session light was not rendered')
    assert.ok(hasClass(doneLight, 'is-done'), 'main light returns to done once subagents finish')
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

    const row = collectElements(tree)
      .find(node => node.props?.['data-session-id'] === 's_worker')
    assert.ok(row, 'session row was not rendered')
    const dot = collectElements(row).find(node => hasClass(node, 'mw-status-dot'))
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

    const menu = collectElements(tree).find(node =>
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

    const card = collectElements(tree)
      .find(node => hasClass(node, 'mw-card-row'))
    assert.ok(card, 'task detail session row was not rendered')
    const dot = collectElements(card).find(node => hasClass(node, 'mw-status-dot'))
    assert.ok(dot, 'task detail status dot was not rendered')
    assert.ok(hasClass(dot, 'is-ongoing'), 'task detail row should reflect running subagent')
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
  // 触屏没有 hover：操作按钮必须常显，行高至少 44px。
  assert.match(css, /\.mw-actions\{opacity:1;visibility:visible\}/)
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
