import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(join(here, '../src/moss-local-session-client/client.js'), 'utf8')

function loadClient(reactOverrides = {}) {
  let definition
  const window = { __ModuleLoader__: { load(candidate) { definition = candidate } } }
  new Function('window', source)(window)
  assert.ok(definition, 'client bundle did not register a module')
  assert.equal(definition.id, '@moss/local-session-client')
  const react = {
    createElement: (type, props, ...children) => ({ type, props, children }),
    useEffect: () => {},
    useState: value => [value, () => {}],
    useSyncExternalStore: (_subscribe, getSnapshot) => getSnapshot(),
    ...reactOverrides,
  }
  const module = definition.factory(name => {
    if (name === 'react') return react
    throw new Error(`unexpected require: ${name}`)
  })
  return { module, meta: definition.meta }
}

function settle(ms = 15) {
  return new Promise(resolve => setTimeout(resolve, ms))
}

function jsonResponse(value) {
  return { ok: true, status: 200, text: async () => JSON.stringify(value) }
}

function defaultCatalog() {
  return {
    nodes: [{
      nodeId: 'nd_local', name: '我的 Mac', status: 'online',
      mossHome: '/Users/me/Moss',
    }],
    sessions: [
      {
        sessionId: 's_local', nodeId: 'nd_local', nodeName: '我的 Mac', nodeStatus: 'online',
        taskId: 't_local', taskTitle: '本地项目', projectDir: 'projects/demo',
        title: '', displayTitle: '新会话', lastActiveAt: '2026-12-28T12:00:00.000Z',
        updatedAt: 1798459200000, running: true, pendingInteraction: false,
        completionUnread: true, lastReadSeq: 7, blank: true, archived: false,
      },
      {
        sessionId: 's_named', nodeId: 'nd_local', nodeName: '我的 Mac', nodeStatus: 'online',
        taskId: 't_local', taskTitle: '本地项目', projectDir: 'projects/demo',
        title: '已有标题', displayTitle: '已有标题', lastActiveAt: '2026-12-28T11:00:00.000Z',
        updatedAt: 1798455600000, running: false, pendingInteraction: false,
        completionUnread: false, lastReadSeq: 2, blank: false, archived: false,
      },
      {
        sessionId: 's_archived', nodeId: 'nd_local', nodeName: '我的 Mac', nodeStatus: 'online',
        taskId: 't_local', taskTitle: '本地项目', projectDir: 'projects/demo',
        title: '已归档', displayTitle: '已归档', lastActiveAt: '2026-12-28T10:00:00.000Z',
        updatedAt: 1798452000000, running: false, pendingInteraction: false,
        completionUnread: false, lastReadSeq: 0, blank: false, archived: true,
      },
    ],
  }
}

function createHarness(t, options = {}) {
  const { module } = loadClient(options.reactOverrides || {})
  const catalog = options.catalog || defaultCatalog()
  const calls = {
    fetches: [], reads: [], modelRefreshes: 0, openedSessions: [],
    originalOpenWorkspaces: [], originalFollow: [], panels: [], controlFrames: [],
    sockets: [], contextMenuOpens: [], sessionRefreshes: 0, originalList: [],
    originalAttachment: 0, fileRequests: [],
  }
  const effects = []
  let service = null
  let workspaceSnapshot = options.workspaceSnapshot || {
    items: [{ workspaceId: 'server-ws', path: '/srv/server', title: '服务器项目' }],
    archivedSessionIds: [],
  }
  const workspaceListeners = new Set()
  const workspaceList = {
    getSnapshot: () => workspaceSnapshot,
    subscribe(listener) {
      workspaceListeners.add(listener)
      return () => workspaceListeners.delete(listener)
    },
    setSnapshot(next) {
      workspaceSnapshot = next
      for (const listener of [...workspaceListeners]) listener()
    },
  }

  const sessionNs = {
    async list(request) {
      calls.originalList.push(request)
      return {
        ok: true,
        value: {
          items: [{
            sessionId: 'server-session', updatedAt: 1,
            projections: { kind: 'cached', asOfSeq: 0, values: { title: '服务器会话' } },
          }],
        },
      }
    },
    follow(request, signal) {
      calls.originalFollow.push({ request, signal })
      return {
        async next() { return { value: undefined, done: true } },
        async dispose() {},
        [Symbol.asyncIterator]() { return this },
      }
    },
    async page() { return { ok: true, value: {} } },
    async events() { return { ok: true, value: {} } },
    async state() { return { ok: true, value: {} } },
    async wait() { return { ok: true, value: {} } },
    async projections() {
      return { ok: true, value: { kind: 'sequenced', asOfSeq: 1, values: {} } }
    },
    async prompt() { return { ok: true, value: {} } },
    async cancel() { return { ok: true, value: {} } },
    async rename() { return { ok: true, value: {} } },
    async updateQueue() { return { ok: true, value: {} } },
    async selectModel() { return { ok: true, value: {} } },
    async modelCatalog() { return { ok: true, value: {} } },
    observeEvent() { return { async next() { return { done: true } }, async dispose() {} } },
    observeProjections() { return { async next() { return { done: true } }, async dispose() {} } },
    observeState() { return { async next() { return { done: true } }, async dispose() {} } },
    async attachment() { calls.originalAttachment += 1; return { ok: true, value: {} } },
    async fork() { return { ok: true, value: {} } },
    async initializeDefaultModel() { return { ok: true, value: {} } },
    async canOpenWorkspacePath() { return { ok: true, value: true } },
    async openWorkspacePath() { return { ok: true, value: {} } },
    async workspacePathApplications() { return { ok: true, value: [] } },
  }

  const filesNs = {
    async list(sessionId, path, signal) {
      calls.fileRequests.push({ method: 'list', sessionId, path, signal })
      return { ok: true, value: { entries: [{ name: 'native.md' }] } }
    },
    async stat(sessionId, path, signal) {
      calls.fileRequests.push({ method: 'stat', sessionId, path, signal })
      return { ok: true, value: {} }
    },
    async read(sessionId, path, range, signal) {
      calls.fileRequests.push({ method: 'read', sessionId, path, range, signal })
      return { ok: true, value: { text: 'native' } }
    },
    async readBytes(sessionId, path, range, signal) {
      calls.fileRequests.push({ method: 'readBytes', sessionId, path, range, signal })
      return { ok: true, value: {} }
    },
    async search(sessionId, request, signal) {
      calls.fileRequests.push({ method: 'search', sessionId, request, signal })
      return { ok: true, value: { matches: [] } }
    },
    changes(sessionId, path, signal) {
      calls.fileRequests.push({ method: 'changes', sessionId, path, signal })
      return { async next() { return { value: { kind: 'native' }, done: false } } }
    },
  }

  const rawIds = new Set(['server-session', ...catalog.sessions.map(session => session.sessionId)])
  const sessions = {
    refresh: async () => { calls.sessionRefreshes += 1 },
    handleControlFrame: frame => calls.controlFrames.push(frame),
    list: {
      getSnapshot: () => ({
        byId: Object.fromEntries([...rawIds].map(id => [id, { id }])),
      }),
    },
  }

  const uiWorkspace = {
    openSession(sessionId) { calls.openedSessions.push(sessionId) },
    async openWorkspace(workspaceId) { calls.originalOpenWorkspaces.push(workspaceId) },
    async archiveSession(sessionId) { calls.archiveSessions?.push?.(sessionId) },
    async unarchiveSession(sessionId) { calls.unarchiveSessions?.push?.(sessionId) },
  }
  const contextMenus = {
    open(target, point, menuOptions) {
      calls.contextMenuOpens.push({ target, point, options: menuOptions })
    },
  }
  const modelDirectories = {
    catalog: { refresh() { calls.modelRefreshes += 1 } },
  }
  const layout = { selectPanel(panel) { calls.panels.push(panel) } }

  const ctx = {
    remote: { session: sessionNs, workspaceFiles: filesNs },
    sessions,
    workspaces: { list: workspaceList },
    uiWorkspace,
    contextMenus,
    layout,
    sidebarRight: options.sidebarRight,
    slots: options.slots,
    get(name) {
      if (name === 'remote') return ctx.remote
      if (name === 'sessions') return sessions
      if (name === 'workspaces') return ctx.workspaces
      if (name === 'uiWorkspace') return uiWorkspace
      if (name === 'contextMenus') return contextMenus
      if (name === 'modelDirectories') return modelDirectories
      if (name === 'mossLocalSessions') return service
      return undefined
    },
    provide(name, value) {
      if (name === 'mossLocalSessions') service = value
    },
    effect(factory) {
      const dispose = factory()
      effects.push(dispose)
      return typeof dispose === 'function' ? dispose : () => {}
    },
  }

  const fetchExtra = options.fetchExtra
  const fetchImpl = async (path, init = {}) => {
    calls.fetches.push({ path, method: init.method || 'GET', body: init.body, signal: init.signal })
    if (fetchExtra) {
      const custom = await fetchExtra(path, init, calls)
      if (custom !== undefined) return custom
    }
    if (path === '/portal/api/local-sessions/catalog') return jsonResponse(catalog)
    if (path.endsWith('/read')) {
      calls.reads.push({ path, body: init.body ? JSON.parse(init.body) : null })
      return jsonResponse({ ok: true })
    }
    if (path.includes('/rpc')) {
      return jsonResponse(options.rpcResponse || { ok: true, value: { kind: 'ready' } })
    }
    if (path.includes('/local-files/')) {
      const method = path.split('/').pop()
      if (method === 'readBytes') {
        return jsonResponse({ ok: true, value: { data: 'AQID', offset: 0, eof: true } })
      }
      return jsonResponse({ ok: true, value: { path: '', entries: [{ name: 'hello.txt', type: 'file' }] } })
    }
    if (path.endsWith('/archive') || path.endsWith('/unarchive')) return jsonResponse({ ok: true })
    return jsonResponse({ ok: true })
  }

  class FakeWebSocket {
    static CONNECTING = 0
    static OPEN = 1
    static CLOSING = 2
    static CLOSED = 3
    constructor(url) {
      this.url = url
      this.readyState = 0
      this.sent = []
      this.closed = false
      calls.sockets.push(this)
    }
    send(data) { this.sent.push(String(data)) }
    close() {
      this.closed = true
      this.readyState = 3
      queueMicrotask(() => { this.onclose?.({}) })
    }
    open() {
      this.readyState = 1
      this.onopen?.({})
    }
    serverSend(message) {
      this.onmessage?.({ data: typeof message === 'string' ? message : JSON.stringify(message) })
    }
  }

  const attrs = new Map()
  const fakeDocument = {
    documentElement: {
      setAttribute(name, value) { attrs.set(name, String(value)) },
      removeAttribute(name) { attrs.delete(name) },
      getAttribute(name) { return attrs.has(name) ? attrs.get(name) : null },
    },
    visibilityState: 'visible',
    querySelector() { return null },
    querySelectorAll() { return [] },
    dispatchEvent() {},
    addEventListener() {},
    removeEventListener() {},
  }

  const previous = {
    fetch: globalThis.fetch,
    WebSocket: globalThis.WebSocket,
    location: globalThis.location,
    document: globalThis.document,
  }
  globalThis.fetch = fetchImpl
  globalThis.WebSocket = FakeWebSocket
  globalThis.location = { protocol: 'http:', host: 'localhost:8080' }
  globalThis.document = fakeDocument

  t.after(async () => {
    for (const dispose of effects.splice(0)) {
      if (typeof dispose === 'function') {
        try { await dispose() } catch { /* ignore */ }
      }
    }
    if (previous.fetch === undefined) delete globalThis.fetch
    else globalThis.fetch = previous.fetch
    if (previous.WebSocket === undefined) delete globalThis.WebSocket
    else globalThis.WebSocket = previous.WebSocket
    if (previous.location === undefined) delete globalThis.location
    else globalThis.location = previous.location
    if (previous.document === undefined) delete globalThis.document
    else globalThis.document = previous.document
  })

  module.apply(ctx)
  assert.ok(service, 'mossLocalSessions service was not provided')
  return {
    module, calls, service, ctx, catalog, sessionNs, filesNs, workspaceList,
    uiWorkspace, contextMenus, modelDirectories, document: fakeDocument, attrs,
    async ready() {
      await service.refresh().catch(() => {})
      await settle()
    },
  }
}

test('local session client injects remote session and workspaceFiles namespaces', () => {
  const { module } = loadClient()
  assert.ok(module.inject.includes('remote'))
  assert.ok(module.inject.includes('remote.session'))
  assert.ok(module.inject.includes('remote.workspaceFiles'))
})

test('local file tree css hides only the path header, not every file entry', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-local-session.css'].text()
  assert.ok(css.includes('html[data-moss-local-session] [data-files-path="true"]{display:none!important}'))
  assert.ok(!/(^|[^"])html\[data-moss-local-session\] \[data-files-path\]\{display:none/.test(css))
})

test('local node bar overlay does not intercept sidebar toolbar clicks', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-local-session.css'].text()
  assert.ok(/\.mw-local-node-bar-overlay\{[^}]*pointer-events:none/.test(css))
  assert.ok(source.includes("pointerEvents: 'none'"))
})

test('local file panel hides the native open-in-app action', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-local-session.css'].text()
  assert.ok(css.includes('html[data-moss-local-session] [data-slot="sidebar.right.tab.files.actions"] [data-plugin="@deepseek-ai/dsh-client-ui-open-in-app"]{display:none!important}'))
})

test('local catalog list carries blank, availability, cwd and 新会话 fallback while hiding archived sessions', async t => {
  const harness = createHarness(t)
  await harness.ready()
  const result = await harness.sessionNs.list({}, undefined)
  assert.equal(result.ok, true)
  const items = result.value.items
  const local = items.find(item => item.sessionId === 's_local')
  assert.ok(local)
  assert.equal(local.blank, true)
  assert.equal(local.running, true)
  assert.equal(local.agentAvailable, true)
  assert.equal(local.cwd, '/Users/me/Moss/projects/demo')
  assert.equal(local.projections.values.title, '新会话')
  const named = items.find(item => item.sessionId === 's_named')
  assert.equal(named.blank, false)
  assert.equal(named.projections.values.title, '已有标题')
  assert.equal(items.some(item => item.sessionId === 's_archived'), false)
  assert.ok(items.some(item => item.sessionId === 'server-session'))
})

test('local follow streams over same-origin WebSocket, marks read, refreshes model catalog and injects synthetic workspace', async t => {
  const harness = createHarness(t)
  await harness.ready()
  const workspaceBefore = harness.workspaceList.getSnapshot()
  assert.deepEqual(workspaceBefore.items.map(item => item.workspaceId), ['server-ws'])

  const stream = harness.sessionNs.follow(
    { address: { sessionId: 's_local' }, limit: 10 }, undefined)
  assert.equal(harness.attrs.get('data-moss-local-session'), 's_local')
  assert.equal(harness.service.store.getSnapshot().activeSessionId, 's_local')
  assert.equal(harness.calls.modelRefreshes, 1)

  const localWorkspace = harness.workspaceList.getSnapshot().items
    .find(item => item.workspaceId === 'local:t_local')
  assert.ok(localWorkspace, 'synthetic local workspace missing while active')
  assert.equal(localWorkspace.path, '/Users/me/Moss/projects/demo')
  assert.equal(localWorkspace.title, '本地项目')
  assert.deepEqual(localWorkspace.sessionIds, ['s_local', 's_named'])

  const nextPromise = stream.next()
  assert.equal(harness.calls.sockets.length, 1)
  const socket = harness.calls.sockets[0]
  assert.equal(socket.url, 'ws://localhost:8080/portal/api/local-sessions/stream-ws')
  socket.open()
  assert.deepEqual(JSON.parse(socket.sent[0]), {
    sessionId: 's_local',
    method: 'follow',
    request: { address: { sessionId: 's_local' }, limit: 10 },
  })
  socket.serverSend({ type: 'frame', value: { kind: 'ready', seq: 1 } })
  assert.deepEqual(await nextPromise, { value: { kind: 'ready', seq: 1 }, done: false })
  socket.serverSend({ type: 'end' })
  assert.deepEqual(await stream.next(), { value: undefined, done: true })

  await settle(30)
  assert.ok(harness.calls.reads.some(entry =>
    entry.path === '/portal/api/local-sessions/s_local/read'
    && entry.body.seq === 7), 'opening local session should mark it read')
  assert.equal(harness.calls.fetches.some(entry => entry.path.includes('/stream')), false)

  const serverStream = harness.sessionNs.follow(
    { address: { sessionId: 'server-session' } }, undefined)
  assert.ok(serverStream)
  assert.equal(harness.calls.originalFollow.length, 1)
  assert.equal(harness.document.documentElement.getAttribute('data-moss-local-session'), null)
  assert.equal(harness.calls.modelRefreshes, 2)
  assert.deepEqual(
    harness.workspaceList.getSnapshot().items.map(item => item.workspaceId), ['server-ws'])
  assert.equal(harness.calls.sockets.length, 1)
})

test('opening a local session keeps the right file sidebar collapsed', async t => {
  const sidebarCalls = []
  let expanded = false
  let tabs = []
  let activeTab = null
  const sidebarRight = {
    mounted: { getSnapshot: () => 's_local' },
    openTabIn(sessionId, kind) {
      sidebarCalls.push(['open', sessionId, kind])
      tabs = [{ id: 'tab-files', kind: 'files' }]
      activeTab = tabs[0]
      expanded = true
    },
    tabsIn() { return tabs },
    isExpanded() { return expanded },
    active() { return activeTab },
    hide(tabId) {
      sidebarCalls.push(['hide', tabId])
      expanded = false
    },
  }
  const harness = createHarness(t, { sidebarRight })
  await harness.ready()
  await harness.service.openSession('s_local')
  assert.deepEqual(sidebarCalls, [['open', 's_local', 'files'], ['hide', 'tab-files']])
  assert.equal(sidebarRight.isExpanded(), false)
  assert.deepEqual(harness.calls.openedSessions, ['s_local'])
})

test('stale local open requests are dropped when a newer click arrives', async t => {
  let releaseFirstCatalog = null
  let catalogCalls = 0
  const gate = new Promise(resolve => { releaseFirstCatalog = resolve })
  const harness = createHarness(t, {
    catalog: defaultCatalog(),
    fetchExtra: async path => {
      if (path === '/portal/api/local-sessions/catalog') {
        catalogCalls += 1
        if (catalogCalls === 2) await gate
      }
    },
  })
  await harness.ready()
  const first = harness.service.openSession('s_local')
  const second = harness.service.openSession('s_named')
  releaseFirstCatalog()
  await Promise.all([first, second])
  assert.deepEqual(harness.calls.openedSessions, ['s_named'])
  assert.equal(harness.attrs.get('data-moss-local-session'), 's_named')
})

test('local synthetic workspace opens its blank session and can open server workspaces through the original path', async t => {
  const catalog = defaultCatalog()
  catalog.sessions[0].blank = false
  catalog.sessions.push({
    sessionId: 's_blank', nodeId: 'nd_local', taskId: 't_local', taskTitle: '本地项目',
    projectDir: 'projects/demo', title: '', displayTitle: '新会话',
    lastActiveAt: '2026-12-28T13:00:00.000Z', updatedAt: 1798462800000,
    nodeStatus: 'online', running: false, pendingInteraction: false,
    completionUnread: false, lastReadSeq: 0, blank: true, archived: false,
  })
  const harness = createHarness(t, { catalog })
  await harness.ready()
  await harness.uiWorkspace.openWorkspace('local:t_local')
  assert.deepEqual(harness.calls.openedSessions, ['s_blank'])
  assert.deepEqual(harness.calls.originalOpenWorkspaces, [])
  await harness.uiWorkspace.openWorkspace('server-ws')
  assert.deepEqual(harness.calls.originalOpenWorkspaces, ['server-ws'])
})

test('context menus remap local session targets to mossLocalSession only', async t => {
  const harness = createHarness(t)
  await harness.ready()
  const localTarget = { kind: 'session', value: { sessionId: 's_local', extra: true }, label: 'x' }
  harness.contextMenus.open(localTarget, { x: 4, y: 5 }, { source: 'test' })
  assert.deepEqual(harness.calls.contextMenuOpens[0].target, {
    kind: 'mossLocalSession', value: { sessionId: 's_local', extra: true }, label: 'x',
  })
  harness.contextMenus.open({ kind: 'session', value: { sessionId: 'server-session' } }, { x: 1, y: 2 })
  assert.equal(harness.calls.contextMenuOpens[1].target.kind, 'session')
})

test('local file calls route through local-files and unsupported native operations are refused', async t => {
  const harness = createHarness(t)
  await harness.ready()
  const abort = new AbortController()
  await harness.filesNs.list('s_local', 'sub', abort.signal)
  const listFetch = harness.calls.fetches.find(entry =>
    entry.path === '/portal/api/local-files/s_local/list')
  assert.ok(listFetch)
  assert.deepEqual(JSON.parse(listFetch.body), { path: 'sub' })
  assert.equal(listFetch.signal, abort.signal)
  assert.equal(harness.calls.fileRequests.length, 0)
  await harness.filesNs.list('server-session', 'sub', abort.signal)
  assert.equal(harness.calls.fileRequests.length, 1)
  const unsupported = await harness.sessionNs.attachment({ sessionId: 's_local' })
  assert.equal(unsupported.ok, false)
  assert.equal(unsupported.error.code, 'local-session/unsupported')
  assert.equal(harness.calls.originalAttachment, 0)
  await harness.sessionNs.attachment({ sessionId: 'server-session' })
  assert.equal(harness.calls.originalAttachment, 1)
})

test('local node bar overlay uses measured center column and omits the 本地会话 label', async t => {
  const slots = {
    registrations: [],
    inject(_name, register) {
      const dispose = register()
      return typeof dispose === 'function' ? dispose : () => {}
    },
    register(options, component) {
      this.registrations.push({ options, component })
      return () => {}
    },
  }
  const harness = createHarness(t, {
    slots,
    reactOverrides: {
      useState: () => [{ left: 123, width: 456 }, () => {}],
      useSyncExternalStore: (_subscribe, getSnapshot) => getSnapshot(),
    },
  })
  await harness.ready()
  harness.service.store.update({ activeSessionId: 's_local', mode: 'conversation' })
  const overlay = slots.registrations.find(entry =>
    entry.options.name === 'shell.overlay')
  assert.ok(overlay)
  const tree = overlay.component()
  assert.equal(tree.props.className, 'mw-local-node-bar-overlay')
  assert.equal(tree.props.style.left, '123px')
  assert.equal(tree.props.style.width, '456px')
  assert.equal(tree.props.style.right, undefined)
  assert.equal(tree.props.style.pointerEvents, 'none')
  const text = JSON.stringify(tree)
  assert.ok(text.includes('我的 Mac · 在线'))
  assert.ok(!text.includes('本地会话'))
})
