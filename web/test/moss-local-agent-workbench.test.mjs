import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(join(here, '../src/moss-workbench-client/client.js'), 'utf8')

function loadClient(overrides = {}, reactOverrides = {}, primitiveOverrides = {}) {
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
    ...primitiveOverrides,
  }
  const modules = { react, '@deepseek-ai/dsh-client-ui-primitives/client': primitives }
  const module = definition.factory(name => {
    if (!(name in modules)) throw new Error(`unexpected require: ${name}`)
    return modules[name]
  })
  return { module, meta: definition.meta, window }
}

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
        || previous.deps === undefined || deps.length !== previous.deps.length
        || deps.some((value, position) => !Object.is(value, previous.deps[position]))
      if (changed) pending.push({ index, fn, deps })
    },
    render(Component, props) {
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
    unmount() {
      for (const entry of effects) {
        if (typeof entry?.cleanup === 'function') entry.cleanup()
      }
      effects.length = 0
    },
  }
  return hooks
}

function fakeContext(options = {}) {
  const registrations = []
  const effects = []
  const panels = []
  const ctx = {
    reflect: {
      get(name) {
        return name === 'remote.mossWorkbench' ? ctx.remote.mossWorkbench : undefined
      },
    },
    remote: {
      async $mount() {
        return async () => {}
      },
      mossWorkbench: {
        async getWorkbench() {
          return {
            ok: true,
            value: options.workbenchValue ?? {
              mainSessionId: 's_main',
              tasks: [
                {
                  taskId: 't_1',
                  title: '竞品分析',
                  status: 'ACTIVE',
                  updatedAt: '2026-12-27T10:00:00Z',
                  sessions: [],
                  results: [],
                },
                {
                  taskId: 't_2',
                  title: '旧项目',
                  status: 'ACTIVE',
                  updatedAt: '2026-12-26T10:00:00Z',
                  sessions: [],
                  results: [],
                },
              ],
              attention: [],
            },
          }
        },
      },
    },
    sessions: {
      list: { getSnapshot: () => ({ byId: {} }) },
    },
    workspaces: {
      list: { getSnapshot: () => ({ archivedSessionIds: [] }) },
    },
    uiWorkspace: {
      openSession() {},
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
    uiConversation: { userText: { register() { return () => {} } } },
    contextMenus: { open() {}, notify() {} },
    effect(factory) {
      const dispose = factory()
      effects.push(dispose)
      return typeof dispose === 'function' ? dispose : () => {}
    },
  }
  return { ctx, registrations, effects, panels }
}

function collectElements(tree, found = []) {
  if (tree === null || tree === undefined || typeof tree !== 'object') return found
  if (Array.isArray(tree)) {
    for (const child of tree) collectElements(child, found)
    return found
  }
  if (typeof tree.type === 'function') {
    collectElements(tree.type(tree.props ?? {}), found)
    return found
  }
  found.push(tree)
  for (const child of tree.children ?? []) collectElements(child, found)
  return found
}

function textOf(node) {
  if (node === null || node === undefined) return ''
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(textOf).join('')
  return (node.children ?? []).map(textOf).join('')
}

function pageText(tree) {
  return collectElements(tree).map(textOf).join('')
}

function classHas(node, className) {
  return typeof node?.props?.className === 'string'
    && node.props.className.split(/\s+/).includes(className)
}

function findButton(tree, className) {
  return collectElements(tree).find(node =>
    (node.type === 'button' || node.type === 'div') && classHas(node, className))
}

function responseOf(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async json() {
      return body
    },
  }
}

async function settle(ms = 0) {
  await new Promise(resolve => setTimeout(resolve, ms))
  await new Promise(resolve => setImmediate(resolve))
}

const AGENTS = [
  { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
  { agentId: 'a2', agentName: '书房 Mac mini', status: 'OFFLINE' },
  { agentId: 'a3', agentName: '另一台 Mac', status: 'UNAVAILABLE' },
]

const PROJECTS = [
  {
    agentId: 'a1', agentName: '家里的开发机', projectId: 'p_late', title: '本地笔记',
    archived: false, updatedAt: '2026-12-27T09:00:00Z',
  },
  {
    agentId: 'a1', agentName: '家里的开发机', projectId: 'p_new', title: '会议纪要',
    archived: true, updatedAt: '2026-12-27T11:00:00Z',
  },
]

function routes(handlers) {
  return async url => {
    const path = String(url)
    for (const [needle, handler] of Object.entries(handlers)) {
      if (path.includes(needle)) return handler(path)
    }
    return responseOf(404, { error: { code: 'E_LOCAL_AGENT_NOT_FOUND', message: 'missing' } })
  }
}

async function mountWorkbench(fetchImpl, options = {}) {
  const hooks = effectHooks()
  const { module, meta } = loadClient(
    { fetch: fetchImpl, EventSource: FakeEventSource }, hooks, options.primitiveOverrides)
  const fake = fakeContext(options)
  await module.apply(fake.ctx)
  await settle()
  const injected = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').options.inject()
  return { hooks, module, meta, fake, injected }
}

function sidebarProps(injected, panelInfo = null, options = {}) {
  return {
    workbench: injected.workbench,
    actions: injected.actions,
    useSessions: selector => selector(options.sessions ?? { byId: {}, phase: 'ready' }),
    useSessionStatus: selector => selector(options.statuses ?? new Map()),
    usePanelInfo: selector => selector(panelInfo),
    contextMenus: { open() {}, notify() {} },
    useWorkspaces: selector => selector({ archivedSessionIds: [] }),
    focusedSessionId: () => null,
    searchSessions: async () => ({ ok: true, value: { items: [] } }),
    localAgent: injected.localAgent,
  }
}

async function cleanup(fake) {
  for (const dispose of fake.effects) {
    if (typeof dispose === 'function') await dispose()
  }
}

test('sidebar merges local projects by updatedAt, keeps server rows, and shows offline placeholders', async () => {
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/projects/p_new/sessions': () => responseOf(200, {
      items: [{
        sessionId: 's_local', projectId: 'p_new', role: 'WORKER', status: 'RUNNING',
        title: '整理本周笔记', running: true, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: null,
      }],
      nextCursor: null,
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  const sidebar = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').component
  let tree = hooks.render(sidebar, sidebarProps(injected))
  const elements = collectElements(tree)
  const rowTitles = collectElements(tree)
    .filter(node => classHas(node, 'mw-task-row'))
    .map(row => collectElements(row).find(child => classHas(child, 'mw-title')))
    .map(title => textOf(title))
  assert.deepEqual(rowTitles, ['会议纪要', '竞品分析', '本地笔记', '旧项目'])

  const localRow = elements.find(node => classHas(node, 'mw-local-project-main')
    && node.props.title.includes('会议纪要'))
  assert.ok(localRow)
  assert.equal(localRow.props.title,
    '本地 Agent：家里的开发机 · 已连接 · 项目：会议纪要')
  assert.equal(localRow.props['aria-label'],
    '本地 Agent：家里的开发机 · 已连接 · 项目：会议纪要')
  const localRowParent = collectElements(tree).find(node =>
    classHas(node, 'mw-task-row') && collectElements(node).some(child =>
      child.props?.title?.includes('会议纪要')))
  assert.ok(localRowParent)
  assert.equal(localRowParent.props.onContextMenu, undefined)
  assert.equal(collectElements(localRowParent).some(node => classHas(node, 'mw-actions')), false)
  assert.ok(collectElements(localRowParent).some(node =>
    classHas(node, 'mw-local-archived') && textOf(node) === '已归档'))
  const device = collectElements(localRow).find(node => classHas(node, 'mw-local-device-icon'))
  assert.ok(device)
  assert.ok(device.props.className.includes('is-connected'))

  const offline = elements.find(node => classHas(node, 'mw-local-placeholder-row')
    && textOf(node).includes('书房 Mac mini · 离线'))
  assert.ok(offline)
  assert.ok(collectElements(offline).some(node =>
    node.props.className?.includes('is-offline')))
  const unavailable = elements.find(node => classHas(node, 'mw-local-placeholder-row')
    && textOf(node).includes('另一台 Mac · 不可用'))
  assert.ok(unavailable)
  const unavailableIcon = collectElements(unavailable).find(node =>
    classHas(node, 'mw-local-device-icon'))
  assert.ok(unavailableIcon)
  const iconPaths = collectElements(unavailableIcon).filter(node => node.type === 'path')
  assert.equal(iconPaths.some(node => String(node.props.d).includes('13.6L12.8 2.4')), false)
  assert.ok(iconPaths.some(node => String(node.props.d).includes('M6.6 6.2')))

  // 点击本地项目：切到本地项目面板并展开，按需读取会话。
  localRow.props.onClick()
  assert.deepEqual(fake.panels, ['moss-local-project'])
  await settle()
  tree = hooks.render(sidebar, sidebarProps(injected))
  const sessionRows = collectElements(tree).filter(node =>
    classHas(node, 'mw-local-session-row'))
  assert.equal(sessionRows.length, 1)
  assert.equal(textOf(sessionRows[0]), '整理本周笔记')
  const dot = collectElements(sessionRows[0]).find(node => classHas(node, 'mw-status-dot'))
  assert.ok(dot?.props.className.includes('is-ongoing'))
  assert.equal(sessionRows[0].props.onContextMenu, undefined)
  assert.equal(collectElements(sessionRows[0]).some(node =>
    classHas(node, 'mw-actions')), false)

  // 点击本地会话：切到会话详情面板。
  sessionRows[0].props.onClick()
  assert.deepEqual(fake.panels, ['moss-local-project', 'moss-local-session'])

  tree = hooks.render(sidebar, sidebarProps(injected))
  const offlineRow = collectElements(tree).find(node =>
    classHas(node, 'mw-local-placeholder-row') && textOf(node).includes('书房 Mac mini · 离线'))
  offlineRow.props.onClick()
  assert.deepEqual(fake.panels,
    ['moss-local-project', 'moss-local-session', 'moss-local-project'])
  assert.equal(injected.localAgent.store.getSnapshot().selected.kind, 'offline')
  await cleanup(fake)
})

test('sidebar shows local loading/error states without hiding server projects and retries', async () => {
  let failing = true
  const fetchImpl = routes({
    ...( { } ),
    '/portal/local-agents/api/projects': () => failing
      ? responseOf(503, { error: { code: 'E_LOCAL_AGENT_UNAVAILABLE', message: 'down', retryable: true } })
      : responseOf(200, { enabled: true, agents: AGENTS, projects: [] }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  const sidebar = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').component
  let tree = hooks.render(sidebar, sidebarProps(injected))
  assert.ok(textOf(tree).includes('竞品分析'))
  assert.ok(textOf(tree).includes('无法读取本地 Agent 项目。'))
  const retry = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '重试')
  assert.ok(retry)
  failing = false
  retry.props.onClick()
  await settle()
  tree = hooks.render(sidebar, sidebarProps(injected))
  assert.equal(textOf(tree).includes('无法读取本地 Agent 项目。'), false)
  assert.ok(collectElements(tree).some(node =>
    classHas(node, 'mw-local-placeholder-row') && textOf(node).includes('书房 Mac mini · 离线')))
  await cleanup(fake)
})

test('local project page is read-only and renders detail, capabilities, sessions, todos and load more', async () => {
  const requested = []
  let sessionPage = 1
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/projects/p_late/sessions': path => {
      requested.push(path)
      if (path.includes('cursor=c2')) {
        return responseOf(200, {
          items: [{
            sessionId: 's2', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
            title: '补全会议纪要', running: false, lastActiveAt: '2026-12-27T08:00:00Z',
            lastTurn: { status: 'FINISHED', finalTextPreview: '已补齐。' },
          }],
          nextCursor: null,
        })
      }
      return responseOf(200, {
        items: [{
          sessionId: 's1', projectId: 'p_late', role: 'MAIN', status: 'RUNNING',
          title: '整理本周笔记', running: true, lastActiveAt: '2026-12-27T09:14:00Z',
          lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
        }],
        nextCursor: 'c2',
      })
    },
    '/agents/a1/projects/p_late/todos': path => {
      requested.push(path)
      return responseOf(200, {
        items: [{
          todoId: 'todo_1', projectId: 'p_late', sessionId: 's1', state: 'OPEN',
          title: '确认发布范围', body: '请确认是否包含 staging。',
          createdAt: '2026-12-27T09:14:00Z',
        }],
        nextCursor: null,
      })
    },
    '/agents/a1/projects/p_late': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      project: {
        projectId: 'p_late', title: '本地笔记', description: '记录本周计划与会议纪要。',
        archived: false, createdAt: '2026-12-27T09:00:00Z',
        updatedAt: '2026-12-27T09:10:00Z', archivedAt: null,
      },
    }),
    '/agents/a1/sessions/s1': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      session: {
        sessionId: 's1', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
        title: '整理本周笔记', running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
      },
    }),
    '/agents/a1': () => responseOf(200, {
      agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED',
      capabilities: { available: true, items: ['project', 'session', 'todo'] },
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const text = pageText(tree)
  assert.ok(text.includes('本地笔记'))
  assert.ok(text.includes('记录本周计划与会议纪要。'))
  assert.ok(text.includes('家里的开发机 · 已连接'))
  assert.ok(text.includes('能力：项目 · 会话 · 待办'))
  assert.ok(text.includes('整理本周笔记'))
  assert.ok(text.includes('最后处理：已整理 5 条笔记。'))
  assert.ok(text.includes('确认发布范围'))
  assert.ok(text.includes('请确认是否包含 staging。'))
  assert.equal(text.includes('secret-instructions'), false)
  assert.equal(text.includes('nodeId'), false)
  assert.equal(text.includes('relativePath'), false)

  // 会话卡片点击进入会话详情。
  const sessionCard = collectElements(tree).find(node =>
    classHas(node, 'mw-local-session-card'))
  sessionCard.props.onClick()
  assert.equal(injected.localAgent.store.getSnapshot().selected.kind, 'session')
  assert.equal(fake.panels.includes('moss-local-session'), true)

  // 切回项目并切换待办筛选、加载更多。
  injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const filterButtons = collectElements(tree).filter(node => node.type === 'button'
    && ['待处理', '全部'].includes(textOf(node)))
  const allButton = filterButtons.find(node => textOf(node) === '全部')
  allButton.props.onClick()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(requested.some(path => path.includes('todos?state=all')))
  const more = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '加载更多')
  assert.ok(more)
  more.props.onClick()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(textOf(tree).includes('补全会议纪要'))
  assert.ok(requested.some(path => path.includes('sessions?') && path.includes('cursor=c2')))
  const endedCard = collectElements(tree).find(node => classHas(node, 'mw-local-session-card')
    && textOf(node).includes('补全会议纪要'))
  assert.ok(endedCard)
  const endedDot = collectElements(endedCard).find(node => classHas(node, 'mw-status-dot'))
  assert.ok(endedDot?.props.className.includes('is-ended'))
  await cleanup(fake)
})

test('local project page hides old data on offline refresh and shows forbidden state', async () => {
  let offline = false
  let forbidden = false
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/projects/p_late/sessions': () => offline || forbidden
      ? responseOf(503, { error: { code: offline ? 'E_LOCAL_AGENT_OFFLINE' : 'E_LOCAL_AGENT_UNAVAILABLE', message: 'offline', retryable: true } })
      : responseOf(200, {
        items: [{
          sessionId: 's1', title: '整理本周笔记', role: 'WORKER', status: 'ENDED',
          running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        }],
        nextCursor: null,
      }),
    '/agents/a1/projects/p_late/todos': () => offline || forbidden
      ? responseOf(503, { error: { code: offline ? 'E_LOCAL_AGENT_OFFLINE' : 'E_LOCAL_AGENT_UNAVAILABLE', message: 'offline', retryable: true } })
      : responseOf(200, {
        items: [{ todoId: 'todo_1', state: 'OPEN', title: '确认发布范围', createdAt: '2026-12-27T09:14:00Z' }],
        nextCursor: null,
      }),
    '/agents/a1/projects/p_late': () => forbidden
      ? responseOf(403, { error: { code: 'E_LOCAL_AGENT_FORBIDDEN', message: 'no', retryable: false } })
      : offline
        ? responseOf(503, {
          error: { code: 'E_LOCAL_AGENT_OFFLINE', message: 'offline', retryable: true },
          agent: { agentId: 'a1', agentName: '家里的开发机', status: 'OFFLINE' },
        })
        : responseOf(200, {
          agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
          project: {
            projectId: 'p_late', title: '本地笔记', description: '记录', archived: false,
            updatedAt: '2026-12-27T09:10:00Z',
          },
        }),
    '/agents/a1': () => forbidden
      ? responseOf(403, { error: { code: 'E_LOCAL_AGENT_FORBIDDEN', message: 'no', retryable: false } })
      : responseOf(200, {
        agentId: 'a1', agentName: '家里的开发机',
        status: offline ? 'OFFLINE' : 'CONNECTED',
        capabilities: { available: !offline, items: ['project', 'session', 'todo'] },
      }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('整理本周笔记'))

  offline = true
  const refresh = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '刷新')
  refresh.props.onClick()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('本地 Agent 当前离线，暂时无法读取项目和会话。'))
  assert.equal(pageText(tree).includes('整理本周笔记'), false)
  assert.equal(pageText(tree).includes('确认发布范围'), false)

  forbidden = true
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const retryRefresh = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '刷新')
  retryRefresh.props.onClick()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('这个本地 Agent 不可用或不属于当前账号。'))
  assert.equal(pageText(tree).includes('家里的开发机'), false)
  await cleanup(fake)
})

class FakeEventSource {
  static instances = []

  constructor(url) {
    this.url = url
    this.listeners = new Map()
    this.closed = false
    this.onopen = null
    this.onerror = null
    FakeEventSource.instances.push(this)
  }

  addEventListener(name, listener) {
    const list = this.listeners.get(name) ?? []
    list.push(listener)
    this.listeners.set(name, list)
  }

  emit(name, data) {
    for (const listener of this.listeners.get(name) ?? []) {
      listener({ data: JSON.stringify(data) })
    }
  }

  open() {
    this.onopen?.()
  }

  error() {
    this.onerror?.()
  }

  close() {
    this.closed = true
  }
}

test('local session page proxies SSE, orders events, reconnects with cursor and closes on unmount', async () => {
  FakeEventSource.instances = []
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/sessions/s1': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      session: {
        sessionId: 's1', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
        title: '整理本周笔记', running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
      },
    }),
  })
  const hooks = effectHooks()
  const { module } = loadClient({
    fetch: fetchImpl,
    EventSource: FakeEventSource,
  }, hooks)
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()
  const injected = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').options.inject()
  injected.localAgent.store.update({
    selected: { kind: 'session', agentId: 'a1', projectId: 'p_late', sessionId: 's1' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-session').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 1)
  assert.equal(FakeEventSource.instances[0].url,
    '/portal/local-agents/api/agents/a1/streams/session%3As1/events?sinceSeq=0')
  const initialText = pageText(tree)
  assert.ok(initialText.includes('家里的开发机 · 已连接'))
  assert.ok(initialText.includes('整理本周笔记'))
  assert.ok(initialText.includes('已整理 5 条笔记。'))
  assert.ok(initialText.includes('项目：本地笔记'))
  assert.ok(initialText.includes('正在连接事件流…'))

  FakeEventSource.instances[0].open()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('实时'))
  assert.ok(pageText(tree).includes('还没有事件。'))

  FakeEventSource.instances[0].emit('event', {
    eventId: 'e2', sequence: 2, type: 'message.appended',
    occurredAt: '2026-12-27T09:15:00Z', payload: { text: '你好', secret: 'drop' },
  })
  FakeEventSource.instances[0].emit('event', {
    eventId: 'e1', sequence: 1, type: 'turn.ended',
    occurredAt: '2026-12-27T09:14:00Z', payload: { status: 'FINISHED', finalText: '已完成。' },
  })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const eventRows = collectElements(tree).filter(node => classHas(node, 'mw-local-event'))
  assert.equal(eventRows.length, 2)
  assert.ok(textOf(eventRows[0]).includes('处理完成'))
  assert.ok(textOf(eventRows[0]).includes('已完成。'))
  assert.ok(textOf(eventRows[1]).includes('消息'))
  assert.ok(textOf(eventRows[1]).includes('你好'))
  assert.equal(pageText(tree).includes('drop'), false)
  assert.equal(pageText(tree).includes('发送'), false)
  assert.equal(pageText(tree).includes('取消'), false)

  // 断开后保留已显示事件并自动重连，using 最大 sequence 作为 sinceSeq。
  FakeEventSource.instances[0].error()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('连接已断开，正在重试…'))
  assert.ok(pageText(tree).includes('事件流连接已断开，正在自动重试；已显示的事件仍可查看。'))
  assert.ok(pageText(tree).includes('你好'))
  await settle(1100)
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 2)
  assert.ok(FakeEventSource.instances[1].url.includes('sinceSeq=2'))
  FakeEventSource.instances[1].open()
  FakeEventSource.instances[1].error()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  // onopen 不清零退避计数；未收到新事件前第二次退避为 2s。
  await settle(1100)
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 2)
  await settle(1100)
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 3)

  // portal-error 非重试关闭事件流并显示重试按钮。
  FakeEventSource.instances[2].open()
  FakeEventSource.instances[2].emit('portal-error', {
    code: 'E_LOCAL_AGENT_FORBIDDEN', retryable: false,
  })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('事件流暂不可用。'))
  assert.ok(FakeEventSource.instances[2].closed)
  const retry = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '重试')
  retry.props.onClick()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 4)

  hooks.unmount()
  assert.ok(FakeEventSource.instances[3].closed)
  await cleanup(fake)
})

test('unavailable placeholder stays unavailable even when agent info reports connected', async () => {
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: [],
    }),
    '/agents/a3': () => responseOf(200, {
      agentId: 'a3', agentName: '另一台 Mac', status: 'CONNECTED',
      capabilities: { available: true, items: ['project', 'session', 'todo'] },
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({ selected: { kind: 'offline', agentId: 'a3' } })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const text = pageText(tree)
  assert.ok(text.includes('本地 Agent 暂时不可用，请稍后重试。'))
  assert.equal(text.includes('本地 Agent 当前已在线'), false)
  hooks.unmount()
  await cleanup(fake)
})

test('offline placeholder page shows status block, retries and recovers when online', async () => {
  let online = false
  let agentInfoCalls = 0
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true,
      agents: [{ agentId: 'a2', agentName: '书房 Mac mini', status: online ? 'CONNECTED' : 'OFFLINE' }],
      projects: [],
    }),
    '/agents/a2': () => {
      agentInfoCalls += 1
      return responseOf(200, {
        agentId: 'a2', agentName: '书房 Mac mini', status: online ? 'CONNECTED' : 'OFFLINE',
        capabilities: { available: online, items: online ? ['project', 'session', 'todo'] : [] },
      })
    },
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({
    selected: { kind: 'offline', agentId: 'a2' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const text = pageText(tree)
  assert.ok(text.includes('本地项目'))
  assert.ok(text.includes('书房 Mac mini · 离线'))
  assert.ok(text.includes('本地 Agent 当前离线，暂时无法读取项目和会话。'))
  assert.equal(text.includes('还没有'), false)

  online = true
  const refresh = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '刷新')
  assert.ok(refresh)
  refresh.props.onClick()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const recovered = pageText(tree)
  assert.ok(recovered.includes('书房 Mac mini · 已连接'))
  assert.ok(recovered.includes('本地 Agent 当前已在线，请从项目列表打开项目和会话。'))
  // 手动刷新接管恢复：快照转可读时不重复触发自动重读（初始选中 1 次 + 手动刷新 1 次）。
  assert.equal(agentInfoCalls, 2)
  await cleanup(fake)
})

test('offline placeholder page background online keeps info block and prompt consistent', async () => {
  let online = false
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true,
      agents: [{ agentId: 'a2', agentName: '书房 Mac mini', status: online ? 'CONNECTED' : 'OFFLINE' }],
      projects: [],
    }),
    // 快照已恢复在线，但之前缓存的 Agent 详情仍是离线；页面不得混用旧信息块。
    '/agents/a2': () => responseOf(200, {
      agentId: 'a2', agentName: '书房 Mac mini', status: 'OFFLINE',
      capabilities: { available: false, items: [] },
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({ selected: { kind: 'offline', agentId: 'a2' } })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('书房 Mac mini · 离线'))

  online = true
  await injected.localAgent.actions.refreshProjects()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const text = pageText(tree)
  assert.ok(text.includes('书房 Mac mini · 已连接'))
  assert.ok(text.includes('本地 Agent 当前已在线，请从项目列表打开项目和会话。'))
  assert.equal(text.includes('书房 Mac mini · 离线'), false)
  assert.equal(text.includes('本地 Agent 当前离线，暂时无法读取项目和会话。'), false)
  hooks.unmount()
  await cleanup(fake)
})

test('sidebar drops cached local sessions on offline/error and refetches when online again', async () => {
  let online = true
  let sessionTitle = '旧会话'
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true,
      agents: online ? AGENTS : [{ agentId: 'a1', agentName: '家里的开发机', status: 'OFFLINE' }],
      projects: online ? [PROJECTS[0]] : [],
    }),
    '/agents/a1/projects/p_late/sessions': () => responseOf(200, {
      items: [{
        sessionId: 's1', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
        title: sessionTitle, running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: null,
      }],
      nextCursor: null,
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected, meta } = mounted
  const sidebar = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').component
  let tree = hooks.render(sidebar, sidebarProps(injected))
  const row = collectElements(tree).find(node => classHas(node, 'mw-local-project-main'))
  row.props.onClick()
  await settle()
  assert.equal(injected.localAgent.store.getSnapshot().sessionsByProject['a1:p_late']
    .items[0].title, '旧会话')

  online = false
  await injected.localAgent.actions.refreshProjects()
  await settle()
  let snapshot = injected.localAgent.store.getSnapshot()
  assert.deepEqual(snapshot.projects, [])
  assert.deepEqual(snapshot.expanded, {})
  assert.deepEqual(snapshot.sessionsByProject, {})

  online = true
  sessionTitle = '新会话'
  await injected.localAgent.actions.refreshProjects()
  await settle()
  snapshot = injected.localAgent.store.getSnapshot()
  assert.equal(snapshot.projects.length, 1)
  assert.deepEqual(snapshot.sessionsByProject, {})
  assert.deepEqual(snapshot.expanded, {})
  tree = hooks.render(sidebar, sidebarProps(injected))
  const restoredRow = collectElements(tree).find(node => classHas(node, 'mw-local-project-main'))
  restoredRow.props.onClick()
  await settle()
  snapshot = injected.localAgent.store.getSnapshot()
  assert.equal(snapshot.sessionsByProject['a1:p_late'].items[0].title, '新会话')
  await cleanup(fake)
})

test('session forbidden page hides cached agent name and block 403 escalates project page', async () => {
  let blockForbidden = false
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/projects/p_late/sessions': () => blockForbidden
      ? responseOf(403, { error: { code: 'E_LOCAL_AGENT_FORBIDDEN', message: 'no', retryable: false } })
      : responseOf(200, { items: [], nextCursor: null }),
    '/agents/a1/projects/p_late/todos': () => responseOf(200, { items: [], nextCursor: null }),
    '/agents/a1/projects/p_late': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      project: {
        projectId: 'p_late', title: '本地笔记', description: '记录', archived: false,
        updatedAt: '2026-12-27T09:10:00Z',
      },
    }),
    '/agents/a1/sessions/s1': () => responseOf(403, {
      error: { code: 'E_LOCAL_AGENT_FORBIDDEN', message: 'no', retryable: false },
    }),
    '/agents/a1': () => responseOf(200, {
      agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED',
      capabilities: { available: true, items: ['project', 'session', 'todo'] },
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  const projectPage = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  const sessionPage = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-session').component

  injected.localAgent.store.update({
    selected: { kind: 'session', agentId: 'a1', projectId: 'p_late', sessionId: 's1' },
  })
  let tree = hooks.render(sessionPage, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(sessionPage, { localAgent: injected.localAgent })
  const forbiddenText = pageText(tree)
  assert.ok(forbiddenText.includes('这个本地 Agent 不可用或不属于当前账号。'))
  assert.equal(forbiddenText.includes('家里的开发机'), false)
  assert.equal(forbiddenText.includes('已连接'), false)

  await cleanup(fake)
})

test('a forbidden sessions block escalates the whole local project page', async () => {
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/projects/p_late/sessions': () => responseOf(403, {
      error: { code: 'E_LOCAL_AGENT_FORBIDDEN', message: 'no', retryable: false },
    }),
    '/agents/a1/projects/p_late/todos': () => responseOf(200, { items: [], nextCursor: null }),
    '/agents/a1/projects/p_late': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      project: {
        projectId: 'p_late', title: '本地笔记', description: '记录', archived: false,
        updatedAt: '2026-12-27T09:10:00Z',
      },
    }),
    '/agents/a1': () => responseOf(200, {
      agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED',
      capabilities: { available: true, items: ['project', 'session', 'todo'] },
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  const projectPage = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  let tree = hooks.render(projectPage, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(projectPage, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(projectPage, { localAgent: injected.localAgent })
  const escalated = pageText(tree)
  assert.ok(escalated.includes('这个本地 Agent 不可用或不属于当前账号。'))
  assert.equal(escalated.includes('家里的开发机'), false)
  assert.equal(escalated.includes('本地笔记'), false)
  await cleanup(fake)
})

test('reconnect attempt that fails before open shows unavailable state and stops', async () => {
  FakeEventSource.instances = []
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/sessions/s1': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      session: {
        sessionId: 's1', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
        title: '整理本周笔记', running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
      },
    }),
  })
  const hooks = effectHooks()
  const { module } = loadClient({ fetch: fetchImpl, EventSource: FakeEventSource }, hooks)
  const fake = fakeContext()
  await module.apply(fake.ctx)
  await settle()
  const injected = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').options.inject()
  injected.localAgent.store.update({
    selected: { kind: 'session', agentId: 'a1', projectId: 'p_late', sessionId: 's1' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-session').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  FakeEventSource.instances[0].open()
  FakeEventSource.instances[0].error()
  await settle(1100)
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 2)
  // 第二次连接在 open 前即失败：按 interface 权威落到「事件流暂不可用」+ 手动重试，停止自动重连。
  FakeEventSource.instances[1].error()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const text = pageText(tree)
  assert.ok(text.includes('事件流暂不可用。'))
  assert.equal(text.includes('连接已断开，正在重试…'), false)
  await settle(1100)
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(FakeEventSource.instances.length, 2)
  hooks.unmount()
  await cleanup(fake)
})

test('local rows stay out of search, archived filters, flat grouping and active view', async () => {
  const previousDocument = globalThis.document
  globalThis.document = {
    documentElement: { setAttribute() {}, removeAttribute() {} },
    addEventListener() {},
    removeEventListener() {},
  }
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
  })
  const workbenchValue = {
    mainSessionId: 's_main',
    tasks: [{
      taskId: 't_1', title: '竞品分析', status: 'ACTIVE',
      updatedAt: '2026-12-27T10:00:00Z',
      sessions: [{
        sessionId: 's_act', subagentLabel: '活跃会话',
        lastActiveAt: '2026-12-27T10:00:00Z',
      }],
      results: [],
    }],
    attention: [{ attentionId: 'att_1', refs: { sessionId: 's_act', taskId: 't_1' } }],
  }
  const mounted = await mountWorkbench(fetchImpl, {
    workbenchValue,
    primitiveOverrides: {
      Menu: props => ({ type: 'filter-menu', props, children: [] }),
    },
  })
  const { hooks, fake, injected } = mounted
  const sidebar = fake.registrations.find(entry =>
    entry.options.name === 'sidebar.workspaces').component
  const props = sidebarProps(injected, null, {
    sessions: {
      byId: { s_main: { id: 's_main' }, s_act: { id: 's_act', displayTitle: '活跃会话' } },
      phase: 'ready',
    },
  })
  const hasLocal = tree => collectElements(tree).some(node =>
    classHas(node, 'mw-local-project-main') || classHas(node, 'mw-local-placeholder-row'))
  let tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), true)

  const searchButton = collectElements(tree).find(node => classHas(node, 'mw-search-button'))
  searchButton.props.onClick({ stopPropagation() {} })
  tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), false)
  const clearButton = collectElements(tree).find(node => classHas(node, 'mw-search-clear'))
  clearButton.props.onClick({ stopPropagation() {} })
  tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), true)

  const menu = () => collectElements(tree).find(node => node.type === 'filter-menu')
  menu().props.onSelect('flat')
  tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), false)
  menu().props.onSelect('task')
  tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), true)
  for (const filter of ['all', 'only']) {
    menu().props.onSelect(filter)
    tree = hooks.render(sidebar, props)
    assert.equal(hasLocal(tree), false)
  }
  menu().props.onSelect('default')
  tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), true)

  const activeTab = collectElements(tree).find(node => node.type === 'button'
    && String(node.props['aria-label'] || '').startsWith('活跃'))
  assert.ok(activeTab)
  activeTab.props.onClick()
  tree = hooks.render(sidebar, props)
  assert.equal(hasLocal(tree), false)
  hooks.unmount()
  await cleanup(fake)
  if (previousDocument === undefined) delete globalThis.document
  else globalThis.document = previousDocument
})

function offlinePollRoutes(isOnline) {
  return routes({
    '/portal/local-agents/api/projects': () => responseOf(200, isOnline()
      ? { enabled: true, agents: AGENTS, projects: PROJECTS }
      : {
        enabled: true,
        agents: [{ agentId: 'a1', agentName: '家里的开发机', status: 'OFFLINE' }],
        projects: [],
      }),
    '/agents/a1/projects/p_late/sessions': () => responseOf(200, {
      items: [{
        sessionId: 's1', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
        title: '整理本周笔记', running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
      }],
      nextCursor: null,
    }),
    '/agents/a1/projects/p_late/todos': () => responseOf(200, { items: [], nextCursor: null }),
    '/agents/a1/projects/p_late': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      project: {
        projectId: 'p_late', title: '本地笔记', description: '记录本周计划。',
        archived: false, createdAt: '2026-12-27T09:00:00Z',
        updatedAt: '2026-12-27T09:10:00Z', archivedAt: null,
      },
    }),
    '/agents/a1/sessions/s1': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      session: {
        sessionId: 's1', projectId: 'p_late', role: 'WORKER', status: 'ENDED',
        title: '整理本周笔记', running: false, lastActiveAt: '2026-12-27T09:14:00Z',
        lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
      },
    }),
    '/agents/a1': () => responseOf(200, {
      agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED',
      capabilities: { available: true, items: ['project', 'session', 'todo'] },
    }),
  })
}

test('background projects poll hides stale project data when agent goes offline and recovers online', async () => {
  let online = true
  const mounted = await mountWorkbench(offlinePollRoutes(() => online))
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({ selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' } })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('本地笔记'))
  assert.ok(pageText(tree).includes('整理本周笔记'))

  online = false
  await injected.localAgent.actions.refreshProjects()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const offlineText = pageText(tree)
  assert.ok(offlineText.includes('本地 Agent 当前离线，暂时无法读取项目和会话。'))
  assert.equal(offlineText.includes('记录本周计划。'), false)
  assert.equal(offlineText.includes('整理本周笔记'), false)

  online = true
  await injected.localAgent.actions.refreshProjects()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('本地笔记'))
  assert.ok(pageText(tree).includes('整理本周笔记'))
  hooks.unmount()
  await cleanup(fake)
})

test('background projects poll hides stale session data and closes SSE when agent goes offline', async () => {
  let online = true
  FakeEventSource.instances = []
  const mounted = await mountWorkbench(offlinePollRoutes(() => online))
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({
    selected: { kind: 'session', agentId: 'a1', projectId: 'p_late', sessionId: 's1' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-session').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  for (let i = 0; i < 4; i += 1) tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('整理本周笔记'))
  assert.equal(FakeEventSource.instances.length, 1)
  assert.equal(FakeEventSource.instances[0].closed, false)

  online = false
  await injected.localAgent.actions.refreshProjects()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const sessionOffline = pageText(tree)
  assert.ok(sessionOffline.includes('本地 Agent 当前离线，暂时无法读取项目和会话。'))
  assert.equal(sessionOffline.includes('整理本周笔记'), false)
  assert.equal(FakeEventSource.instances[0].closed, true)
  hooks.unmount()
  await cleanup(fake)
})

test('load more failure stays inline instead of escalating the whole project page', async () => {
  const fetchImpl = routes({
    '/portal/local-agents/api/projects': () => responseOf(200, {
      enabled: true, agents: AGENTS, projects: PROJECTS,
    }),
    '/agents/a1/projects/p_late/sessions': path => path.includes('cursor=c2')
      ? responseOf(503, {
        error: { code: 'E_LOCAL_AGENT_UNAVAILABLE', message: 'down', retryable: true },
      })
      : responseOf(200, {
        items: [{
          sessionId: 's1', projectId: 'p_late', role: 'MAIN', status: 'RUNNING',
          title: '整理本周笔记', running: true, lastActiveAt: '2026-12-27T09:14:00Z',
          lastTurn: { status: 'FINISHED', finalTextPreview: '已整理 5 条笔记。' },
        }],
        nextCursor: 'c2',
      }),
    '/agents/a1/projects/p_late/todos': () => responseOf(200, { items: [], nextCursor: null }),
    '/agents/a1/projects/p_late': () => responseOf(200, {
      agent: { agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED' },
      project: {
        projectId: 'p_late', title: '本地笔记', description: '记录本周计划。',
        archived: false, createdAt: '2026-12-27T09:00:00Z',
        updatedAt: '2026-12-27T09:10:00Z', archivedAt: null,
      },
    }),
    '/agents/a1': () => responseOf(200, {
      agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED',
      capabilities: { available: true, items: ['project', 'session', 'todo'] },
    }),
  })
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({ selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' } })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) tree = hooks.render(page, { localAgent: injected.localAgent })
  const more = collectElements(tree).find(node => node.type === 'button'
    && textOf(node) === '加载更多')
  assert.ok(more)
  more.props.onClick()
  await settle()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  const text = pageText(tree)
  assert.ok(text.includes('无法加载更多，请重试。'))
  assert.ok(text.includes('本地笔记'))
  assert.ok(text.includes('整理本周笔记'))
  assert.equal(text.includes('本地 Agent 暂时不可用，请稍后重试。'), false)
  await cleanup(fake)
})

test('project loading state shows quickly and unmount aborts the in-flight request', async () => {
  let detailSignal = null
  const fetchImpl = async (url, init) => {
    const path = String(url)
    if (path === '/portal/local-agents/api/projects') {
      return responseOf(200, { enabled: true, agents: AGENTS, projects: PROJECTS })
    }
    if (path === '/portal/local-agents/api/agents/a1') {
      return responseOf(200, {
        agentId: 'a1', agentName: '家里的开发机', status: 'CONNECTED',
        capabilities: { available: true, items: ['project', 'session', 'todo'] },
      })
    }
    if (path.startsWith('/portal/local-agents/api/agents/a1/projects/p_late/sessions')) {
      return responseOf(200, { items: [], nextCursor: null })
    }
    if (path.startsWith('/portal/local-agents/api/agents/a1/projects/p_late/todos')) {
      return responseOf(200, { items: [], nextCursor: null })
    }
    if (path === '/portal/local-agents/api/agents/a1/projects/p_late') {
      detailSignal = init?.signal
      return new Promise((resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          const error = new Error('aborted')
          error.name = 'AbortError'
          reject(error)
        })
      })
    }
    return responseOf(404, { error: { code: 'E_LOCAL_AGENT_NOT_FOUND', message: 'missing' } })
  }
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({ selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' } })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  const tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('正在读取项目…'))
  hooks.unmount()
  assert.ok(detailSignal)
  assert.equal(detailSignal.aborted, true)
  await cleanup(fake)
})

test('background projects poll failure hides stale project and session data', async () => {
  let failed = false
  const base = offlinePollRoutes(() => true)
  const fetchImpl = async (url, init) => {
    if (String(url) === '/portal/local-agents/api/projects' && failed) {
      return responseOf(503, {
        error: { code: 'E_LOCAL_AGENT_UNAVAILABLE', message: 'down', retryable: true },
      })
    }
    return base(url, init)
  }

  const projectMount = await mountWorkbench(fetchImpl)
  projectMount.injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  const projectPage = projectMount.fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = projectMount.hooks.render(projectPage, { localAgent: projectMount.injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) {
    tree = projectMount.hooks.render(projectPage, { localAgent: projectMount.injected.localAgent })
  }
  assert.ok(pageText(tree).includes('本地笔记'))
  failed = true
  await projectMount.injected.localAgent.actions.refreshProjects()
  tree = projectMount.hooks.render(projectPage, { localAgent: projectMount.injected.localAgent })
  tree = projectMount.hooks.render(projectPage, { localAgent: projectMount.injected.localAgent })
  const projectText = pageText(tree)
  assert.ok(projectText.includes('本地 Agent 暂时不可用，请稍后重试。'))
  assert.equal(projectText.includes('本地笔记'), false)
  assert.equal(projectText.includes('整理本周笔记'), false)
  projectMount.hooks.unmount()
  await cleanup(projectMount.fake)

  failed = false
  FakeEventSource.instances = []
  const sessionMount = await mountWorkbench(fetchImpl)
  sessionMount.injected.localAgent.store.update({
    selected: { kind: 'session', agentId: 'a1', projectId: 'p_late', sessionId: 's1' },
  })
  const sessionPage = sessionMount.fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-session').component
  tree = sessionMount.hooks.render(sessionPage, { localAgent: sessionMount.injected.localAgent })
  await settle()
  for (let i = 0; i < 4; i += 1) {
    tree = sessionMount.hooks.render(sessionPage, { localAgent: sessionMount.injected.localAgent })
  }
  assert.equal(FakeEventSource.instances.length, 1)
  assert.equal(FakeEventSource.instances[0].closed, false)
  failed = true
  await sessionMount.injected.localAgent.actions.refreshProjects()
  tree = sessionMount.hooks.render(sessionPage, { localAgent: sessionMount.injected.localAgent })
  tree = sessionMount.hooks.render(sessionPage, { localAgent: sessionMount.injected.localAgent })
  const sessionText = pageText(tree)
  assert.ok(sessionText.includes('本地 Agent 暂时不可用，请稍后重试。'))
  assert.equal(sessionText.includes('整理本周笔记'), false)
  assert.equal(FakeEventSource.instances[0].closed, true)
  sessionMount.hooks.unmount()
  await cleanup(sessionMount.fake)
})

test('background projects poll treats missing edge as forbidden and missing project as gone', async () => {
  let edgeVisible = true
  let projectVisible = true
  const base = offlinePollRoutes(() => true)
  const fetchImpl = async (url, init) => {
    if (String(url) === '/portal/local-agents/api/projects') {
      return responseOf(200, {
        enabled: true,
        agents: edgeVisible ? AGENTS : [],
        projects: edgeVisible && projectVisible ? PROJECTS : [],
      })
    }
    return base(url, init)
  }

  // 边撤销：Agent 从 /projects 消失 → 无权页，且不显示旧 Agent 名称。
  const edgeMount = await mountWorkbench(fetchImpl)
  edgeMount.injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  const edgeProjectPage = edgeMount.fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = edgeMount.hooks.render(edgeProjectPage, { localAgent: edgeMount.injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) {
    tree = edgeMount.hooks.render(edgeProjectPage, { localAgent: edgeMount.injected.localAgent })
  }
  assert.ok(pageText(tree).includes('本地笔记'))
  edgeVisible = false
  await edgeMount.injected.localAgent.actions.refreshProjects()
  tree = edgeMount.hooks.render(edgeProjectPage, { localAgent: edgeMount.injected.localAgent })
  tree = edgeMount.hooks.render(edgeProjectPage, { localAgent: edgeMount.injected.localAgent })
  const forbiddenText = pageText(tree)
  assert.ok(forbiddenText.includes('这个本地 Agent 不可用或不属于当前账号。'))
  assert.equal(forbiddenText.includes('家里的开发机'), false)
  assert.equal(forbiddenText.includes('本地笔记'), false)
  edgeMount.hooks.unmount()
  await cleanup(edgeMount.fake)

  // 项目从列表中移除但 Agent 仍在线 → 项目/会话页进入无法读取错误态而非旧数据。
  edgeVisible = true
  projectVisible = true
  const goneMount = await mountWorkbench(fetchImpl)
  goneMount.injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  const goneProjectPage = goneMount.fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  tree = goneMount.hooks.render(goneProjectPage, { localAgent: goneMount.injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) {
    tree = goneMount.hooks.render(goneProjectPage, { localAgent: goneMount.injected.localAgent })
  }
  projectVisible = false
  await goneMount.injected.localAgent.actions.refreshProjects()
  tree = goneMount.hooks.render(goneProjectPage, { localAgent: goneMount.injected.localAgent })
  tree = goneMount.hooks.render(goneProjectPage, { localAgent: goneMount.injected.localAgent })
  const goneText = pageText(tree)
  assert.ok(goneText.includes('无法读取项目。'))
  assert.equal(goneText.includes('本地笔记'), false)
  assert.equal(goneText.includes('整理本周笔记'), false)
  goneMount.hooks.unmount()
  await cleanup(goneMount.fake)
})

test('recovery requests use one abortable controller and unmount cancels them', async () => {
  let online = true
  let gateDetail = false
  const signals = []
  const base = offlinePollRoutes(() => online)
  const fetchImpl = async (url, init) => {
    const path = String(url)
    if (gateDetail && path === '/portal/local-agents/api/agents/a1/projects/p_late') {
      signals.push(init?.signal)
      return new Promise((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          const error = new Error('aborted')
          error.name = 'AbortError'
          reject(error)
        })
      })
    }
    return base(url, init)
  }
  const mounted = await mountWorkbench(fetchImpl)
  const { hooks, fake, injected } = mounted
  injected.localAgent.store.update({
    selected: { kind: 'project', agentId: 'a1', projectId: 'p_late' },
  })
  const page = fake.registrations.find(entry =>
    entry.options.name === 'main' && entry.options.key === 'moss-local-project').component
  let tree = hooks.render(page, { localAgent: injected.localAgent })
  await settle()
  for (let i = 0; i < 3; i += 1) tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('本地笔记'))

  online = false
  await injected.localAgent.actions.refreshProjects()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.ok(pageText(tree).includes('本地 Agent 当前离线，暂时无法读取项目和会话。'))

  online = true
  gateDetail = true
  await injected.localAgent.actions.refreshProjects()
  tree = hooks.render(page, { localAgent: injected.localAgent })
  assert.equal(signals.length, 1)
  assert.ok(signals[0])
  hooks.unmount()
  assert.equal(signals[0].aborted, true)
  await cleanup(fake)
})

test('workbench stylesheet defines v38 soft status colours, 36px context bar and narrow rules', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-workbench.css'].text()
  assert.ok(css.includes('--mw-local-online:#2E7D5E'))
  assert.ok(css.includes('--mw-local-offline:#75807A'))
  assert.ok(css.includes('body[data-ds-dark-theme]'))
  assert.ok(css.includes('--mw-local-online:#79AD91'))
  assert.ok(css.includes('.mw-local-context-bar{'))
  assert.ok(css.includes('height:36px'))
  assert.ok(css.includes('.mw-local-clamp-4'))
  assert.ok(css.includes('@media (max-width:1023px) and (pointer:coarse)'))
})
