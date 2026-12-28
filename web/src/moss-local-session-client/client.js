window.__ModuleLoader__.load({
  id: '@moss/local-session-client',
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: `Module` })

    const React = require('react')
    const { createElement: h, useEffect, useSyncExternalStore } = React

    const CATALOG_PATH = '/portal/api/local-sessions/catalog'
    const STATE_PANEL = 'moss-local-session-state'
    const POLL_MS = 3000
    const STATUS_LABELS = { online: '在线', offline: '离线', incompatible: '版本不兼容', revoked: '已撤销', unknown: '状态未知' }
    const STATE_COPY = {
      E_NODE_OFFLINE: { title: '节点离线，暂时无法打开这个会话。', detail: '请确认 Mac 上的 moss node 正在运行后重试。', retry: true, label: '重试' },
      E_NODE_INCOMPATIBLE: { title: '节点版本不兼容，暂时无法打开这个会话。', detail: '请升级 moss node 后重试。', retry: true, label: '重试' },
      E_NODE_REVOKED: { title: '节点已撤销，无法访问这个本地会话。', detail: '如需继续本地工作，请重新配对节点。', retry: false, label: '' },
      E_NODE_UNKNOWN: { title: '暂时无法确认节点状态，请稍后重试。', detail: '节点状态刷新后会自动更新。', retry: true, label: '重试' },
      E_SESSION_NOT_FOUND: { title: '这个会话不可用，可能已被归档或无权访问。', detail: '', retry: false, label: '' },
      E_ACCESS_DENIED: { title: '没有权限打开这个会话。', detail: '', retry: false, label: '' },
      E_NODE_CONNECTION: { title: '与本地节点的连接中断。', detail: '', retry: true, label: '重新连接' },
    }

    function remoteError(code, message, details) {
      return {
        isDSHRemoteError: true,
        code: code || 'local-session/error',
        message: message || code || '本地会话请求失败',
        details: details && typeof details === 'object' ? details : {},
      }
    }

    function errorResult(code, message) {
      return { ok: false, error: remoteError(code, message) }
    }

    async function fetchJson(path, options = {}, signal) {
      const init = {
        method: options.method || 'GET',
        credentials: 'same-origin',
        cache: 'no-store',
        headers: options.body === undefined ? {} : { 'Content-Type': 'application/json' },
        ...(options.body === undefined ? {} : { body: JSON.stringify(options.body) }),
      }
      if (signal) init.signal = signal
      if (options.keepalive) init.keepalive = true
      const response = await fetch(path, init)
      const text = await response.text()
      let data = null
      try { data = text ? JSON.parse(text) : null } catch { data = null }
      if (!response.ok) {
        const code = (data && (data.error || data.code)) || (response.status === 403 ? 'E_ACCESS_DENIED'
          : response.status === 404 ? 'E_SESSION_NOT_FOUND' : 'E_NODE_CONNECTION')
        const err = remoteError(code, (data && data.message) || undefined)
        const failure = new Error(err.message)
        failure.remoteError = err
        throw failure
      }
      return data
    }

    function createLocalStream(path, body, signal) {
      const controller = new AbortController()
      const onAbort = () => controller.abort()
      if (signal) {
        if (signal.aborted) controller.abort()
        else signal.addEventListener('abort', onAbort, { once: true })
      }
      const queue = []
      const waiters = []
      let ended = false
      let failure = null
      let started = false
      const wake = () => { while (waiters.length > 0) waiters.shift()() }
      const push = item => { queue.push(item); wake() }
      const start = async () => {
        if (started) return
        started = true
        try {
          const response = await fetch(path, {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body),
            signal: controller.signal,
          })
          if (!response.ok) {
            let data = null
            try { data = await response.json() } catch { data = null }
            const code = (data && (data.error || data.code)) || 'E_NODE_CONNECTION'
            failure = remoteError(code, (data && data.message) || undefined)
            ended = true
            wake()
            return
          }
          const reader = response.body.getReader()
          const decoder = new TextDecoder()
          let buffer = ''
          while (true) {
            const { value, done } = await reader.read()
            if (done) break
            buffer += decoder.decode(value, { stream: true })
            let index
            while ((index = buffer.indexOf('\n')) >= 0) {
              const line = buffer.slice(0, index).trim()
              buffer = buffer.slice(index + 1)
              if (!line) continue
              let message
              try { message = JSON.parse(line) } catch { continue }
              if (message.type === 'frame') push(message.value)
              else if (message.type === 'error') {
                const err = message.error || {}
                failure = remoteError(err.code || 'E_NODE_CONNECTION', err.message, err.details)
                ended = true
                wake()
                return
              } else if (message.type === 'end') {
                ended = true
                wake()
                return
              }
            }
          }
        } catch (err) {
          if (!controller.signal.aborted) {
            failure = remoteError(err?.remoteError?.code || 'E_NODE_CONNECTION', err?.remoteError?.message)
          }
        } finally {
          ended = true
          wake()
        }
      }
      return {
        [Symbol.asyncIterator]() { return this },
        async next() {
          void start()
          while (queue.length === 0 && !ended) {
            await new Promise(resolve => waiters.push(resolve))
          }
          if (queue.length > 0) return { value: queue.shift(), done: false }
          if (failure) {
            const error = failure
            failure = null
            throw error
          }
          return { value: undefined, done: true }
        },
        send() {},
        end() {},
        dispose() {
          try { controller.abort() } catch { /* ignore */ }
          ended = true
          wake()
          return Promise.resolve()
        },
      }
    }

    function readyOnlyStream(signal) {
      let first = true
      let release
      const gate = new Promise(resolve => { release = resolve })
      if (signal) signal.addEventListener('abort', () => release(), { once: true })
      return {
        async next() {
          if (first) { first = false; return { value: { kind: 'ready' }, done: false } }
          await gate
          return { value: undefined, done: true }
        },
        [Symbol.asyncIterator]() { return this },
        send() {},
        end() { release() },
        dispose() { release(); return Promise.resolve() },
      }
    }

    function decodeBase64(value) {
      if (typeof atob === 'function') {
        const binary = atob(value || '')
        const out = new Uint8Array(binary.length)
        for (let i = 0; i < binary.length; i += 1) out[i] = binary.charCodeAt(i)
        return out
      }
      return Uint8Array.from(Buffer.from(value || '', 'base64'))
    }

    function createCatalogStore() {
      let snapshot = {
        loaded: false, nodes: [], sessions: [], error: null,
        activeSessionId: null, mode: 'conversation', stateError: null, projectDir: null,
      }
      const listeners = new Set()
      return {
        getSnapshot: () => snapshot,
        subscribe(listener) { listeners.add(listener); return () => listeners.delete(listener) },
        update(patch) {
          snapshot = { ...snapshot, ...patch }
          for (const listener of [...listeners]) {
            try { listener() } catch { /* ignore */ }
          }
        },
      }
    }

    const METHOD_NAMES = ['list', 'follow', 'page', 'events', 'state', 'wait', 'projections',
      'prompt', 'cancel', 'rename', 'updateQueue', 'selectModel', 'modelCatalog',
      'observeEvent', 'observeProjections', 'observeState', 'attachment', 'fork',
      'initializeDefaultModel', 'canOpenWorkspacePath', 'openWorkspacePath', 'workspacePathApplications']
    const FILE_METHODS = ['list', 'stat', 'read', 'readBytes', 'search', 'changes']
    const UNSUPPORTED_SESSION = new Set(['attachment', 'fork', 'initializeDefaultModel',
      'canOpenWorkspacePath', 'openWorkspacePath', 'workspacePathApplications'])

    exports.apply = function apply(ctx) {
      const store = createCatalogStore()
      let catalog = { nodes: [], sessions: [] }
      const sessionMap = new Map()
      const knownTitles = new Map()
      let refreshTimer = null
      let refreshInFlight = null
      let lastCatalogSignature = ''
      let disposed = false
      let active = null
      let filesTabOpenedFor = null
      let filesTabTimer = null
      let openToken = 0
      let barCleanup = null

      const remote = ctx.remote || (typeof ctx.get === 'function' ? ctx.get('remote') : null)
      const sessionNs = remote?.session || null
      const filesNs = remote?.workspaceFiles || null
      const sessions = ctx.sessions || (typeof ctx.get === 'function' ? ctx.get('sessions') : null)

      function isLocalSession(sessionId) {
        return typeof sessionId === 'string' && sessionMap.has(sessionId)
      }

      function nodeOf(nodeId) {
        return catalog.nodes.find(node => node.nodeId === nodeId) || { nodeId, name: nodeId, status: 'unknown', reason: null, mossHome: null }
      }

      function sessionOf(sessionId) {
        return sessionMap.get(sessionId) || null
      }

      function updateMaps(data) {
        const nodes = Array.isArray(data?.nodes) ? data.nodes : []
        const list = Array.isArray(data?.sessions) ? data.sessions : []
        catalog = { nodes, sessions: list }
        sessionMap.clear()
        const titleChanges = []
        const seenIds = new Set()
        for (const session of list) {
          if (session && typeof session.sessionId === 'string') {
            sessionMap.set(session.sessionId, session)
            const id = session.sessionId
            const title = session.displayTitle || session.title || ''
            const previous = knownTitles.get(id)
            if (title !== '' && previous !== title) {
              titleChanges.push({ sessionId: id, title })
            }
            knownTitles.set(id, title)
            seenIds.add(id)
          }
        }
        for (const id of [...knownTitles.keys()]) {
          if (!seenIds.has(id)) knownTitles.delete(id)
        }
        return titleChanges
      }

      async function syncLocalTitles(changes) {
        if (!sessions || typeof sessions.handleControlFrame !== 'function') return
        for (const change of changes) {
          try {
            const result = await localRpc(change.sessionId, 'projections',
              { sessionId: change.sessionId })
            if (!result || result.ok !== true || !result.value
                || result.value.kind !== 'sequenced') continue
            const values = result.value.values || {}
            const dshTitle = typeof values.title === 'string' && values.title !== ''
              ? values.title : null
            const title = dshTitle ?? change.title
            if (!title || typeof result.value.asOfSeq !== 'number') continue
            sessions.handleControlFrame({
              type: 'projection',
              sessionId: change.sessionId,
              seq: dshTitle === null ? result.value.asOfSeq + 1 : result.value.asOfSeq,
              changes: [{ key: 'title', val: title }],
            })
          } catch { /* ignore title sync failure */ }
        }
      }

      async function refreshCatalog({ silent = false } = {}) {
        if (refreshInFlight) return refreshInFlight
        refreshInFlight = (async () => {
          try {
            const data = await fetchJson(CATALOG_PATH)
            const titleChanges = updateMaps(data)
            const sig = JSON.stringify({ nodes: data?.nodes ?? [], sessions: data?.sessions ?? [] })
            store.update({
              loaded: true, error: null,
              nodes: catalog.nodes, sessions: catalog.sessions,
            })
            if (sig !== lastCatalogSignature) {
              lastCatalogSignature = sig
              if (sessions && typeof sessions.refresh === 'function') {
                try { await sessions.refresh() } catch { /* ignore */ }
              }
            }
            if (titleChanges.length > 0) await syncLocalTitles(titleChanges)
            if (active) {
              const current = sessionOf(active.sessionId)
              if (!current) {
                if (store.getSnapshot().mode === 'conversation') {
                  showState(active.sessionId, 'E_SESSION_NOT_FOUND')
                }
              } else if (current.nodeStatus !== 'online' && store.getSnapshot().mode === 'conversation') {
                showState(active.sessionId, statusCode(current.nodeStatus))
              }
            }
            return data
          } catch (err) {
            if (!silent || !store.getSnapshot().loaded) {
              store.update({ error: err?.message || '无法读取本地会话状态' })
            }
            throw err
          } finally {
            refreshInFlight = null
          }
        })()
        return refreshInFlight
      }

      function statusCode(status) {
        if (status === 'offline') return 'E_NODE_OFFLINE'
        if (status === 'incompatible') return 'E_NODE_INCOMPATIBLE'
        if (status === 'revoked') return 'E_NODE_REVOKED'
        return 'E_NODE_UNKNOWN'
      }

      function adoptActiveFromStream(sessionId) {
        if (!isLocalSession(sessionId)) return
        const session = sessionOf(sessionId)
        if (!session || session.archived === true || session.nodeStatus !== 'online') return
        if (active?.sessionId === sessionId && store.getSnapshot().activeSessionId === sessionId) return
        active = { sessionId, taskId: session.taskId, projectDir: session.projectDir, nodeId: session.nodeId }
        store.update({
          activeSessionId: sessionId, mode: 'conversation', stateError: null,
          projectDir: session.projectDir,
        })
        if (typeof document !== 'undefined') {
          document.documentElement.setAttribute('data-moss-local-session', sessionId)
        }
      }

      function openFilesTab(sessionId) {
        if (filesTabOpenedFor === sessionId) return
        filesTabOpenedFor = sessionId
        if (filesTabTimer) { clearTimeout(filesTabTimer); filesTabTimer = null }
        let tries = 0
        const wasExpanded = typeof ctx.sidebarRight?.isExpanded === 'function'
          ? ctx.sidebarRight.isExpanded() : false
        const attempt = () => {
          filesTabTimer = null
          if (disposed || filesTabOpenedFor !== sessionId || active?.sessionId !== sessionId) return
          try {
            const mounted = ctx.sidebarRight?.mounted?.getSnapshot?.()
            if (typeof mounted === 'string' && mounted !== sessionId) {
              if (++tries < 30) filesTabTimer = setTimeout(attempt, 80)
              return
            }
            ctx.sidebarRight?.openTabIn?.(sessionId, 'files')
            if (typeof ctx.sidebarRight?.tabsIn === 'function') {
              const tabs = ctx.sidebarRight.tabsIn(sessionId) || []
              if (tabs.some(tab => tab && tab.kind === 'files')) {
                if (!wasExpanded && ctx.sidebarRight.isExpanded?.()) {
                  const activeTab = ctx.sidebarRight.active?.()
                  if (activeTab?.id) ctx.sidebarRight.hide?.(activeTab.id)
                }
                return
              }
            } else return
          } catch { /* sidebar not ready yet */ }
          if (++tries < 30) filesTabTimer = setTimeout(attempt, 80)
        }
        attempt()
      }

      function showState(sessionId, code) {
        const session = sessionOf(sessionId)
        active = { sessionId, taskId: session?.taskId ?? active?.taskId, projectDir: session?.projectDir ?? active?.projectDir ?? null, nodeId: session?.nodeId ?? active?.nodeId ?? null }
        store.update({
          activeSessionId: sessionId, mode: 'state', stateError: code || 'E_NODE_CONNECTION',
          projectDir: active.projectDir,
        })
        if (typeof document !== 'undefined') {
          document.documentElement.setAttribute('data-moss-local-session', sessionId)
        }
        if (ctx.layout && typeof ctx.layout.selectPanel === 'function') {
          ctx.layout.selectPanel(STATE_PANEL)
        }
      }

      function leaveLocal() {
        openToken += 1
        if (filesTabTimer) { clearTimeout(filesTabTimer); filesTabTimer = null }
        active = null
        if (typeof document !== 'undefined') document.documentElement.removeAttribute('data-moss-local-session')
        if (barCleanup) { try { barCleanup() } catch { /* ignore */ } barCleanup = null }
        store.update({ activeSessionId: null, mode: 'conversation', stateError: null, projectDir: null })
      }

      async function openSession(sessionId, taskHint) {
        if (disposed) return
        const token = ++openToken
        try { await refreshCatalog({ silent: true }) } catch { /* use last catalog */ }
        if (disposed || token !== openToken) return
        const session = sessionOf(sessionId)
        if (!session) {
          active = { sessionId, taskId: taskHint?.taskId ?? null, projectDir: null, nodeId: taskHint?.nodeId ?? null }
          showState(sessionId, 'E_SESSION_NOT_FOUND')
          return
        }
        active = { sessionId, taskId: session.taskId, projectDir: session.projectDir, nodeId: session.nodeId }
        store.update({ activeSessionId: sessionId, projectDir: session.projectDir, stateError: null })
        if (typeof document !== 'undefined') document.documentElement.setAttribute('data-moss-local-session', sessionId)
        if (session.nodeStatus !== 'online' || session.archived === true) {
          showState(sessionId, session.archived === true ? 'E_SESSION_NOT_FOUND' : statusCode(session.nodeStatus))
          return
        }
        // 让 DSH SessionManager 拉取合并后的本地 summary，再打开 stock conversation。
        for (let attempt = 0; attempt < 4; attempt += 1) {
          if (disposed || token !== openToken) return
          if (sessions && typeof sessions.refresh === 'function') {
            try { await sessions.refresh() } catch { /* ignore */ }
          }
          if (disposed || token !== openToken) return
          const byId = sessions?.list?.getSnapshot?.()?.byId || {}
          if (byId[sessionId] !== undefined) {
            store.update({ mode: 'conversation' })
            if (ctx.layout && typeof ctx.layout.selectPanel === 'function') ctx.layout.selectPanel(null)
            try { ctx.uiWorkspace.openSession(sessionId) } catch { /* ignore */ }
            openFilesTab(sessionId)
            return
          }
          await new Promise(resolve => setTimeout(resolve, 80))
        }
        if (!disposed && token === openToken) showState(sessionId, 'E_NODE_UNKNOWN')
      }

      async function retry() {
        if (!active) return
        await refreshCatalog({ silent: true }).catch(() => {})
        await openSession(active.sessionId)
      }

      async function archiveSession(sessionId, archived) {
        const path = `/portal/api/local-sessions/${encodeURIComponent(sessionId)}/${archived ? 'archive' : 'unarchive'}`
        await fetchJson(path, { method: 'POST', body: {} })
        await refreshCatalog({ silent: true })
      }

      async function deleteSession(sessionId) {
        await fetchJson(`/portal/api/local-sessions/${encodeURIComponent(sessionId)}`, { method: 'DELETE' })
        if (active?.sessionId === sessionId) leaveLocal()
        await refreshCatalog({ silent: true })
      }

      async function localRpc(sessionId, method, request) {
        try {
          const data = await fetchJson(
            `/portal/api/local-sessions/${encodeURIComponent(sessionId)}/rpc`,
            { method: 'POST', body: { method, request } })
          if (data && data.ok === true) return data
          if (data && data.ok === false) return { ok: false, error: remoteError(data.error?.code, data.error?.message, data.error?.details) }
          return errorResult('local-dsh/invalid-response', '本地服务响应不合法')
        } catch (err) {
          return { ok: false, error: err?.remoteError || remoteError('E_NODE_CONNECTION') }
        }
      }

      function localFileRpc(sessionId, method, payload, signal) {
        return (async () => {
          try {
            const data = await fetchJson(
              `/portal/api/local-files/${encodeURIComponent(sessionId)}/${method}`,
              { method: 'POST', body: payload }, signal)
            if (method === 'readBytes' && data?.ok === true && data.value) {
              return { ok: true, value: { ...data.value, data: decodeBase64(data.value.data) } }
            }
            return data
          } catch (err) {
            if (signal?.aborted) throw err
            const re = err?.remoteError || remoteError('E_NODE_CONNECTION')
            return { ok: false, error: re }
          }
        })()
      }

      function wrapNamespace(ns, kind, overrides) {
        if (!ns || typeof ns !== 'object') return () => {}
        const saved = []
        try {
          for (const [method, wrapper] of Object.entries(overrides)) {
            const desc = Object.getOwnPropertyDescriptor(ns, method)
            const orig = ns[method]
            if (typeof orig !== 'function') continue
            const wrapperFn = (...args) => wrapper(orig, ...args)
            Object.defineProperty(ns, method, {
              configurable: true,
              enumerable: desc?.enumerable ?? true,
              get() { return wrapperFn },
            })
            saved.push({ method, desc })
          }
        } catch {
          for (const item of saved.reverse()) {
            try {
              if (item.desc) Object.defineProperty(ns, item.method, item.desc)
              else delete ns[item.method]
            } catch { /* ignore */ }
          }
          return () => {}
        }
        return () => {
          for (const item of saved.reverse()) {
            try {
              if (item.desc) Object.defineProperty(ns, item.method, item.desc)
              else delete ns[item.method]
            } catch { /* ignore */ }
          }
        }
      }

      const sessionOverrides = {
        async list(orig, request, signal) {
          let result
          try { result = await orig.call(sessionNs, request, signal) } catch (err) { throw err }
          if (!result || result.ok !== true) return result
          if (request && request.cursor) return result
          if (!store.getSnapshot().loaded) {
            try { await refreshCatalog({ silent: true }) } catch { /* server still works */ }
          }
          const items = []
          for (const session of catalog.sessions) {
            if (!session || session.archived === true) continue
            const node = nodeOf(session.nodeId)
            const cwd = node.mossHome ? `${String(node.mossHome).replace(/\/+$/u, '')}/${session.projectDir}` : undefined
            items.push({
              sessionId: session.sessionId,
              updatedAt: Number(session.updatedAt) || Date.parse(session.lastActiveAt) || Date.now(),
              running: session.running === true,
              blank: false,
              agentAvailable: session.nodeStatus === 'online',
              ...(cwd ? { cwd } : {}),
              projections: {
                kind: 'cached', asOfSeq: 0,
                values: { title: session.displayTitle || session.title || '新会话' },
              },
            })
          }
          return { ok: true, value: { items: [...items, ...(result.value?.items ?? [])] } }
        },
        follow(orig, request, signal) {
          const sid = request?.address?.sessionId
          if (!isLocalSession(sid)) return orig.call(sessionNs, request, signal)
          adoptActiveFromStream(sid)
          const stream = createLocalStream(
            `/portal/api/local-sessions/${encodeURIComponent(sid)}/stream`,
            { method: 'follow', request }, signal)
          return wrapStreamErrors(stream, sid)
        },
        async page(orig, request, signal) {
          if (!isLocalSession(request?.address?.sessionId)) return orig.call(sessionNs, request, signal)
          return localRpc(request.address.sessionId, 'page', request)
        },
        async events(orig, request, signal) {
          if (!isLocalSession(request?.address?.sessionId)) return orig.call(sessionNs, request, signal)
          return localRpc(request.address.sessionId, 'events', request)
        },
        async state(orig, request, signal) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request, signal)
          return localRpc(request.sessionId, 'state', request)
        },
        async wait(orig, request, signal) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request, signal)
          return localRpc(request.sessionId, 'wait', request)
        },
        async projections(orig, request, signal) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request, signal)
          const result = await localRpc(request.sessionId, 'projections', request)
          if (!result || result.ok !== true || !result.value || result.value.kind !== 'sequenced') return result
          const values = result.value.values || {}
          const session = sessionOf(request.sessionId)
          const fallbackTitle = session?.title || session?.displayTitle
          if (typeof values.title === 'string' && values.title !== '') return result
          if (!fallbackTitle) return result
          const title = fallbackTitle
          if (values.title === title) return result
          return { ...result, value: { ...result.value, values: { ...values, title } } }
        },
        async prompt(orig, request, signal) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request, signal)
          return localRpc(request.sessionId, 'prompt', request)
        },
        async cancel(orig, request) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request)
          return localRpc(request.sessionId, 'cancel', request)
        },
        async rename(orig, request) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request)
          const result = await localRpc(request.sessionId, 'rename', request)
          if (result.ok) await refreshCatalog({ silent: true }).catch(() => {})
          return result
        },
        async updateQueue(orig, request) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request)
          return localRpc(request.sessionId, 'updateQueue', request)
        },
        async selectModel(orig, request) {
          if (!isLocalSession(request?.sessionId)) return orig.call(sessionNs, request)
          return localRpc(request.sessionId, 'selectModel', request)
        },
        async modelCatalog(orig, ...rest) {
          const sid = active?.sessionId
          if (!active || !isLocalSession(sid)) return orig.apply(sessionNs, rest)
          return localRpc(sid, 'modelCatalog', null)
        },
        observeEvent(orig, request, signal) {
          const sid = request?.sessionId
          if (!isLocalSession(sid)) return orig.call(sessionNs, request, signal)
          return wrapStreamErrors(createLocalStream(
            `/portal/api/local-sessions/${encodeURIComponent(sid)}/stream`,
            { method: 'observeEvent', request }, signal), sid)
        },
        observeProjections(orig, request, signal) {
          const sid = request?.sessionId
          if (!isLocalSession(sid)) return orig.call(sessionNs, request, signal)
          return wrapStreamErrors(createLocalStream(
            `/portal/api/local-sessions/${encodeURIComponent(sid)}/stream`,
            { method: 'observeProjections', request }, signal), sid)
        },
        observeState(orig, request, signal) {
          const sid = request?.sessionId
          if (!isLocalSession(sid)) return orig.call(sessionNs, request, signal)
          return wrapStreamErrors(createLocalStream(
            `/portal/api/local-sessions/${encodeURIComponent(sid)}/stream`,
            { method: 'observeState', request }, signal), sid)
        },
      }
      for (const name of UNSUPPORTED_SESSION) {
        sessionOverrides[name] = async function unsupported(orig, request, ...rest) {
          const sid = request?.sessionId
          if (sid && isLocalSession(sid)) {
            return errorResult('local-session/unsupported', '本地会话不支持该操作')
          }
          return orig.call(sessionNs, request, ...rest)
        }
      }

      let restoreSession = () => {}
      let restoreFiles = () => {}
      let restoreWorkspace = () => {}

      function wrapStreamErrors(stream, sessionId) {
        const originalNext = stream.next.bind(stream)
        const originalDispose = stream.dispose.bind(stream)
        stream.next = async () => {
          try {
            return await originalNext()
          } catch (err) {
            const code = err?.code || 'E_NODE_CONNECTION'
            if (isLocalSession(sessionId)) {
              showState(sessionId, code === 'E_LOCAL_DSH_DISCONNECTED' ? 'E_NODE_CONNECTION' : code)
            }
            throw err
          }
        }
        stream.dispose = () => {
          try { originalDispose() } catch { /* ignore */ }
          return Promise.resolve()
        }
        return stream
      }

      if (sessionNs) {
        restoreSession = wrapNamespace(sessionNs, 'session', sessionOverrides)
      }
      if (filesNs) {
        const fileOverrides = {}
        for (const method of FILE_METHODS) {
          if (method === 'changes') {
            fileOverrides[method] = function changes(orig, sessionId, path, signal) {
              if (!isLocalSession(sessionId)) return orig.call(filesNs, sessionId, path, signal)
              return readyOnlyStream(signal)
            }
            continue
          }
          fileOverrides[method] = function fileMethod(orig, sessionId, ...args) {
            if (!isLocalSession(sessionId)) return orig.call(filesNs, sessionId, ...args)
            const signal = args.find(value => value && typeof value.aborted === 'boolean')
            const clean = args.filter(value => !(value && typeof value.aborted === 'boolean'))
            if (method === 'list' || method === 'stat') {
              return localFileRpc(sessionId, method, { path: clean[0] ?? '' }, signal)
            }
            if (method === 'read') {
              return localFileRpc(sessionId, method, { path: clean[0] ?? '', ...(clean[1] || {}) }, signal)
            }
            if (method === 'readBytes') {
              return localFileRpc(sessionId, method, { path: clean[0] ?? '', ...(clean[1] || {}) }, signal)
            }
            if (method === 'search') {
              return localFileRpc(sessionId, method, { request: clean[0] || {} }, signal)
            }
            return errorResult('local-session/unsupported', '不支持的文件操作')
          }
        }
        restoreFiles = wrapNamespace(filesNs, 'workspaceFiles', fileOverrides)
      }

      const workspaceSvc = ctx.uiWorkspace || (typeof ctx.get === 'function' ? ctx.get('uiWorkspace') : null)
      if (workspaceSvc && typeof workspaceSvc === 'object') {
        const saved = []
        try {
          for (const method of ['archiveSession', 'unarchiveSession']) {
            const orig = workspaceSvc[method]
            if (typeof orig !== 'function') continue
            const desc = Object.getOwnPropertyDescriptor(workspaceSvc, method)
            const wrapper = async (...args) => {
              const sessionId = args[0]
              if (!isLocalSession(sessionId)) return orig.apply(workspaceSvc, args)
              await archiveSession(sessionId, method === 'archiveSession')
            }
            Object.defineProperty(workspaceSvc, method, {
              configurable: true,
              enumerable: desc?.enumerable ?? true,
              get() { return wrapper },
            })
            saved.push({ method, desc })
          }
        } catch {
          for (const item of saved.reverse()) {
            try {
              if (item.desc) Object.defineProperty(workspaceSvc, item.method, item.desc)
              else delete workspaceSvc[item.method]
            } catch { /* ignore */ }
          }
          saved.length = 0
        }
        restoreWorkspace = () => {
          for (const item of saved.reverse()) {
            try {
              if (item.desc) Object.defineProperty(workspaceSvc, item.method, item.desc)
              else delete workspaceSvc[item.method]
            } catch { /* ignore */ }
          }
        }
      }

      const service = {
        store,
        openSession,
        leaveLocal,
        retry,
        archiveSession,
        deleteSession,
        refresh: refreshCatalog,
        isLocalSession,
        stateFor(code) { return STATE_COPY[code] || STATE_COPY.E_NODE_CONNECTION },
      }
      try {
        if (typeof ctx.provide === 'function') ctx.provide('mossLocalSessions', service)
        else if (ctx.reflect && typeof ctx.reflect.provide === 'function') ctx.reflect.provide('mossLocalSessions', service)
      } catch { /* workbench can fall back to state panel */ }

      function StateView() {
        const snapshot = useSyncExternalStore(store.subscribe, store.getSnapshot)
        const session = snapshot.activeSessionId ? sessionOf(snapshot.activeSessionId) : null
        const node = nodeOf(session?.nodeId || active?.nodeId)
        const status = node.status || 'unknown'
        const copy = STATE_COPY[snapshot.stateError] || STATE_COPY.E_NODE_CONNECTION
        const label = STATUS_LABELS[status] || STATUS_LABELS.unknown
        return h('div', { className: 'mw-local-session', 'data-local-session': snapshot.activeSessionId || '' },
          h('div', { className: 'mw-local-session-bar' },
            h('div', { className: 'mw-local-session-node', title: `运行节点：${node.name || '本地节点'} · ${label}` },
              h('span', { className: `mw-node-dot is-${status}`, 'aria-hidden': 'true' }),
              h('span', null, `${node.name || '本地节点'} · ${label}`)),
            h('div', { className: 'mw-local-session-kind' }, '本地会话')),
          h('div', { className: 'mw-local-session-body' },
            h('div', { className: 'mw-local-session-state mw-error', role: 'alert' },
              h('div', { className: 'mw-local-session-state-title' }, copy.title),
              copy.detail ? h('div', { className: 'mw-local-session-state-detail' }, copy.detail) : null,
              h('div', { className: 'mw-local-session-actions' },
                copy.retry ? h('button', {
                  type: 'button', className: 'mw-button', onClick: () => { void retry() },
                }, copy.label || '重试') : null,
                h('button', {
                  type: 'button', className: 'mw-button mw-button-ghost',
                  onClick: () => {
                    if (typeof document !== 'undefined') document.dispatchEvent(new CustomEvent('moss-open-main'))
                  },
                }, '回到主会话')))))
      }

      function NodeBarOverlay() {
        const snapshot = useSyncExternalStore(store.subscribe, store.getSnapshot)
        const activeNow = snapshot.mode === 'conversation' && snapshot.activeSessionId
        const session = activeNow ? sessionOf(snapshot.activeSessionId) : null
        const node = nodeOf(session?.nodeId)
        const status = node.status || 'unknown'
        const label = STATUS_LABELS[status] || STATUS_LABELS.unknown
        useEffect(() => {
          if (!activeNow || typeof document === 'undefined') return undefined
          const overlay = document.querySelector('[data-shell-overlay]')
          const frame = overlay?.parentElement
          if (!frame) return undefined
          const cols = [...frame.children].filter(el => el !== overlay)
          const center = cols.find(el => {
            try { return getComputedStyle(el).gridColumnStart === '2' } catch { return false }
          }) || cols[1]
          if (!center) return undefined
          const previous = center.style.paddingTop
          center.style.paddingTop = '36px'
          const cleanup = () => { center.style.paddingTop = previous }
          barCleanup = cleanup
          return cleanup
        }, [activeNow])
        if (!activeNow || !session) return null
        return h('div', {
          className: 'mw-local-node-bar-overlay',
          style: {
            position: 'absolute', top: 0, left: 0, right: 0, height: '36px',
            zIndex: 25, pointerEvents: 'none',
          },
        }, h('div', { className: 'mw-local-session-bar', style: { height: '36px', margin: 0 } },
          h('div', { className: 'mw-local-session-node' },
            h('span', { className: `mw-node-dot is-${status}`, 'aria-hidden': 'true' }),
            h('span', null, `${node.name || '本地节点'} · ${label}`))))
      }

      function FilesActions() {
        const snapshot = useSyncExternalStore(store.subscribe, store.getSnapshot)
        if (!snapshot.activeSessionId) return null
        const session = sessionOf(snapshot.activeSessionId)
        if (!session) return null
        return h('span', { className: 'mw-local-files-meta', title: `项目目录：${session.projectDir}` },
          `只读 · 来自本地节点 · 项目目录：${session.projectDir}`)
      }

      try {
        if (ctx.slots && typeof ctx.slots.inject === 'function') {
          ctx.slots.inject('main', () => ctx.slots.register({ name: 'main', key: STATE_PANEL }, StateView))
          ctx.slots.inject('shell.overlay', () => ctx.slots.register({ name: 'shell.overlay', id: 'moss-local-node-bar' }, NodeBarOverlay))
          ctx.slots.inject('sidebar.right.tab.files.actions', () => ctx.slots.register({
            name: 'sidebar.right.tab.files.actions', id: 'moss-local-files-meta',
          }, FilesActions))
        }
      } catch { /* slot unavailable in tests */ }

      void refreshCatalog({ silent: true }).catch(() => {})
      refreshTimer = setInterval(() => {
        if (disposed) return
        if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return
        void refreshCatalog({ silent: true }).catch(() => {})
      }, POLL_MS)

      ctx.effect(() => () => {
        disposed = true
        if (refreshTimer) clearInterval(refreshTimer)
        restoreSession()
        restoreFiles()
        restoreWorkspace()
        if (barCleanup) { try { barCleanup() } catch { /* ignore */ } barCleanup = null }
        if (typeof document !== 'undefined') document.documentElement.removeAttribute('data-moss-local-session')
      }, 'moss-local-session-client: cleanup')
    }

    exports.inject = ['slots', 'remote', 'remote.session', 'remote.workspaceFiles', 'sessions', 'uiWorkspace', 'layout', 'sidebarRight']
    return module.exports
  },
  meta: () => ({
    stylesheets: {
      'moss-local-session.css': {
        text: () => `
.mw-local-node-bar-overlay{display:flex;align-items:center;padding:0 16px;box-sizing:border-box;border-bottom:0.5px solid var(--dsw-alias-border-l3);background:var(--dsw-alias-bg-primary);pointer-events:none}
.mw-local-node-bar-overlay .mw-local-session-bar{flex:1;display:flex;align-items:center;justify-content:space-between;padding:0;border:0;background:transparent}
.mw-local-session-bar{display:flex;align-items:center;justify-content:space-between;gap:8px;height:36px;padding:0 16px;border-bottom:0.5px solid var(--dsw-alias-border-l3);background:var(--dsw-alias-bg-primary);box-sizing:border-box}
.mw-local-session-node{display:flex;align-items:center;gap:6px;min-width:0;font-size:13px;color:var(--dsw-alias-label-primary);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.mw-local-session-kind{font-size:12px;color:var(--dsw-alias-label-secondary);white-space:nowrap}
.mw-local-session{display:flex;flex-direction:column;height:100%;min-height:0;background:var(--dsw-alias-bg-primary)}
.mw-local-session-body{flex:1;display:flex;align-items:center;justify-content:center;min-height:0;padding:24px;box-sizing:border-box}
.mw-local-session-state{display:flex;flex-direction:column;align-items:center;gap:8px;text-align:center;max-width:420px}
.mw-local-session-state-title{font-size:15px;font-weight:500;color:var(--dsw-alias-label-primary)}
.mw-local-session-state-detail{font-size:13px;color:var(--dsw-alias-label-secondary);line-height:20px}
.mw-local-session-actions{display:flex;gap:8px;margin-top:8px;flex-wrap:wrap;justify-content:center}
html[data-moss-local-session] [data-files-path="true"]{display:none!important}
html[data-moss-local-session] [data-files-page]::after{content:'只能查看项目目录内的文件；不会同步到 Moss。';display:block;padding:8px 12px;font-size:12px;color:var(--dsw-alias-label-secondary);border-top:0.5px solid var(--dsw-alias-border-l3)}
.mw-local-files-meta{font-size:12px;color:var(--dsw-alias-label-secondary);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:260px}
`,
      },
    },
  }),
})
