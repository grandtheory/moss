window.__ModuleLoader__.load({
  id: `@moss/node-embed-client`,
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: `Module` })

    const React = require('react')
    const { useState, useEffect, useCallback, useRef, createElement: h } = React
    const PACKAGE = '@moss/node-embed-client'
    const TAB_ID = '@moss/node-local-files'

    function embedParams() {
      try {
        const url = new URL(window.location.href)
        return {
          embed: url.searchParams.get('moss_embed') === '1',
          session: url.searchParams.get('moss_session') || '',
        }
      } catch {
        return { embed: false, session: '' }
      }
    }

    function parentOrigin() {
      try {
        if (window.location.ancestorOrigins && window.location.ancestorOrigins.length > 0) {
          return window.location.ancestorOrigins[0]
        }
        if (document.referrer) return new URL(document.referrer).origin
      } catch { /* ignore */ }
      return null
    }

    function formatSize(size) {
      if (typeof size !== 'number') return ''
      if (size < 1024) return `${size} B`
      if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
      return `${(size / 1024 / 1024).toFixed(1)} MB`
    }

    function fileErrorText(code) {
      switch (code) {
        case 'E_PATH_ESCAPE': return '该路径超出项目目录，无法查看。'
        case 'E_FILE_NOT_FOUND': return '文件不存在或已被移动。'
        case 'E_PERMISSION': return '没有权限查看该文件。'
        case 'E_FILE_TOO_MANY': return '目录项过多，请进入子目录查看。'
        case 'E_NODE_OFFLINE': return '节点离线，暂时无法读取文件。'
        case 'E_ACCESS_DENIED': return '没有权限查看文件。'
        default: return '文件列表加载失败，请重试。'
      }
    }

    function FilePane({ sessionId }) {
      const [path, setPath] = useState('')
      const [state, setState] = useState({ status: 'loading', entries: [], error: null })
      const load = useCallback(async (target) => {
        if (!sessionId) return
        setState(prev => ({ ...prev, status: 'loading', error: null }))
        try {
          const response = await fetch(
            `/__moss/sessions/${encodeURIComponent(sessionId)}/files?path=${encodeURIComponent(target)}`,
            { credentials: 'same-origin', cache: 'no-store' },
          )
          const data = await response.json().catch(() => ({}))
          if (!response.ok) {
            setState({ status: 'error', entries: [], error: data.error || 'E_FILE_FAILED' })
            return
          }
          setState({ status: 'ready', entries: Array.isArray(data.entries) ? data.entries : [], error: null })
        } catch {
          setState({ status: 'error', entries: [], error: 'E_NODE_OFFLINE' })
        }
      }, [sessionId])
      useEffect(() => { load(path) }, [load, path])

      const segments = path === '' ? [] : path.split('/')
      const goUp = () => setPath(segments.slice(0, -1).join('/'))
      const enter = (name) => setPath(path === '' ? name : `${path}/${name}`)
      return h('div', { className: 'mnf-pane' },
        h('div', { className: 'mnf-head' },
          h('button', {
            type: 'button', className: 'mnf-up', disabled: path === '', onClick: goUp,
          }, '上一级'),
          h('div', { className: 'mnf-breadcrumb', title: path === '' ? '项目根目录' : path },
            h('button', {
              type: 'button', className: 'mnf-crumb', onClick: () => setPath(''),
            }, '项目'),
            segments.map((segment, index) => h('span', { key: `${segment}-${index}`, className: 'mnf-crumb-wrap' },
              h('span', { className: 'mnf-sep' }, '/'),
              h('button', {
                type: 'button', className: 'mnf-crumb',
                onClick: () => setPath(segments.slice(0, index + 1).join('/')),
              }, segment))),
          ),
        ),
        state.status === 'loading'
          ? h('div', { className: 'mnf-empty' }, '正在加载文件…')
          : state.status === 'error'
            ? h('div', { className: 'mnf-error' },
                h('span', null, fileErrorText(state.error)),
                h('button', { type: 'button', className: 'mnf-retry', onClick: () => load(path) }, '重试'))
            : state.entries.length === 0
              ? h('div', { className: 'mnf-empty' }, '这个目录是空的。')
              : h('ul', { className: 'mnf-list' },
                  state.entries.map(entry => h('li', { key: entry.name, className: 'mnf-item' },
                    entry.kind === 'dir'
                      ? h('button', {
                          type: 'button', className: 'mnf-row', onClick: () => enter(entry.name),
                          title: entry.name,
                        }, h('span', { className: 'mnf-icon' }, '📁'), h('span', { className: 'mnf-name' }, entry.name))
                      : h('a', {
                          className: 'mnf-row',
                          href: `/__moss/sessions/${encodeURIComponent(sessionId)}/files/download?path=${encodeURIComponent(path === '' ? entry.name : `${path}/${entry.name}`)}`,
                          title: entry.name,
                        },
                          h('span', { className: 'mnf-icon' }, '📄'),
                          h('span', { className: 'mnf-name' }, entry.name),
                          h('span', { className: 'mnf-size' }, formatSize(entry.size)))))),
      )
    }

    function apply(ctx) {
      const params = embedParams()
      const openSession = (sessionId) => {
        if (!sessionId || typeof ctx.uiWorkspace?.openSession !== 'function') return
        try { ctx.uiWorkspace.openSession(sessionId) } catch { /* ignore */ }
      }
      if (params.embed) {
        ctx.effect(() => {
          document.documentElement.setAttribute('data-moss-embed', '1')
          return () => document.documentElement.removeAttribute('data-moss-embed')
        }, 'moss-node-embed: marker')
        if (params.session) {
          queueMicrotask(() => openSession(params.session))
        }
        ctx.effect(() => {
          const allowedOrigin = parentOrigin()
          const onMessage = (event) => {
            if (!allowedOrigin || event.origin !== allowedOrigin) return
            const data = event.data
            if (!data || typeof data !== 'object') return
            if (data.type === 'moss:open-session' && typeof data.sessionId === 'string') {
              openSession(data.sessionId)
            } else if (data.type === 'moss:refresh-ticket') {
              // 父页面重新嵌入；不在此处读取任何凭证。
            }
          }
          window.addEventListener('message', onMessage)
          try {
            if (allowedOrigin && window.parent && window.parent !== window) {
              window.parent.postMessage({
                type: 'moss:embed-ready', sessionId: params.session,
              }, allowedOrigin)
            }
          } catch { /* ignore */ }
          return () => window.removeEventListener('message', onMessage)
        }, 'moss-node-embed: parent messages')
      }
      const tabs = ctx.sidebarRightTabs
        ?? (typeof ctx.get === 'function' ? ctx.get('sidebarRightTabs') : undefined)
      if (tabs && typeof tabs.register === 'function') {
        try {
          tabs.register({
            id: TAB_ID,
            kind: 'moss-local-files',
            title: () => '文件',
            icon: () => '📁',
            guide: ['查看项目文件（只读）'],
          })
        } catch { /* ignore duplicate registration */ }
      }
      if (ctx.slots && typeof ctx.slots.inject === 'function') {
        const sessionId = params.session
        ctx.slots.inject('sidebar.right.pane.tab', () => ctx.slots.register({
          name: 'sidebar.right.pane.tab',
          key: TAB_ID,
          inject: () => ({ sessionId }),
        }, FilePane))
        const host = ctx.injected?.sessionId || sessionId
        const sidebarRight = ctx.sidebarRight
          ?? (typeof ctx.get === 'function' ? ctx.get('sidebarRight') : undefined)
        if (params.embed && host) {
          queueMicrotask(() => {
            try {
              if (typeof sidebarRight?.openTab === 'function') {
                sidebarRight.openTab(TAB_ID, { sessionId: host })
              }
            } catch { /* ignore */ }
          })
        }
      }
      const style = document.createElement('style')
      style.textContent = `
html[data-moss-embed="1"] [data-slot="sidebar.workspaces"],
html[data-moss-embed="1"] aside[aria-label="侧边栏"],
html[data-moss-embed="1"] .ds-sidebar { display: none !important; }
.mnf-pane{padding:8px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-primary);min-width:0}
.mnf-head{display:flex;align-items:center;gap:6px;margin-bottom:6px;min-width:0}
.mnf-up{flex:none;height:26px;padding:0 8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-primary);font:inherit;font-size:12px;cursor:pointer}
.mnf-up:disabled{opacity:.45;cursor:default}
.mnf-breadcrumb{display:flex;align-items:center;min-width:0;overflow-x:auto;white-space:nowrap}
.mnf-crumb{border:0;background:transparent;padding:0 3px;color:var(--dsw-alias-label-secondary);font:inherit;cursor:pointer}
.mnf-crumb:hover{color:var(--dsw-alias-label-primary)}
.mnf-sep{color:var(--dsw-alias-label-tertiary);padding:0 2px}
.mnf-list{list-style:none;margin:0;padding:0}
.mnf-item{min-width:0}
.mnf-row{display:flex;align-items:center;gap:6px;width:100%;min-height:30px;padding:4px 6px;border:0;border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-primary);font:inherit;text-align:left;text-decoration:none;cursor:pointer;box-sizing:border-box}
.mnf-row:hover{background:var(--dsw-alias-interactive-bg-hover)}
.mnf-icon{flex:none;width:18px;text-align:center}
.mnf-name{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mnf-size{flex:none;color:var(--dsw-alias-label-tertiary);font-size:11px}
.mnf-empty,.mnf-error{padding:16px 4px;color:var(--dsw-alias-label-tertiary);font-size:12px}
.mnf-error{display:flex;flex-direction:column;gap:8px;color:var(--dsw-alias-state-error-primary)}
.mnf-retry{align-self:flex-start;height:26px;padding:0 10px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-primary);font:inherit;font-size:12px;cursor:pointer}
`
      document.head.appendChild(style)
      ctx.effect(() => () => { try { style.remove() } catch { /* ignore */ } }, 'moss-node-embed: styles')
    }

    exports.apply = apply
    exports.inject = [
      'slots', 'uiWorkspace', 'sidebarRightTabs', 'sidebarRight',
    ]
    return module.exports
  },
})
