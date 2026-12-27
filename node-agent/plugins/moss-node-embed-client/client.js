window.__ModuleLoader__.load({
  id: `@moss/node-embed-client`,
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: `Module` })

    const React = require('react')
    const { useState, useEffect, useCallback, createElement: h } = React
    const PACKAGE = '@moss/node-embed-client'
    const TAB_ID = '@moss/node-local-files'
    const TAB_KIND = 'moss-local-files'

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

    function reportEmbedError(code) {
      try {
        const origin = parentOrigin()
        if (origin && window.parent && window.parent !== window) {
          window.parent.postMessage({ type: 'moss:embed-error', code }, origin)
        }
      } catch { /* ignore */ }
    }

    function formatSize(size) {
      if (typeof size !== 'number') return ''
      if (size < 1024) return `${size} B`
      if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
      return `${(size / 1024 / 1024).toFixed(1)} MB`
    }

    function fileErrorText(code) {
      switch (code) {
        case 'E_PATH_ESCAPE':
        case 'E_PROJECT_DIR_TRAVERSAL':
        case 'E_PROJECT_DIR_SYMLINK':
        case 'E_PROJECT_DIR_OUTSIDE_HOME':
        case 'E_PROJECT_DIR_ABSOLUTE': return '该路径超出项目目录，无法查看。'
        case 'E_ACCESS_DENIED':
        case 'E_PERMISSION': return '没有权限查看文件。'
        default: return '无法读取文件。'
      }
    }

    function folderIcon() {
      return h('svg', { viewBox: '0 0 24 24', width: 15, height: 15, 'aria-hidden': 'true' },
        h('path', {
          d: 'M3.5 6.5a1 1 0 0 1 1-1h4l1.6 1.8h8.4a1 1 0 0 1 1 1v9.2a1 1 0 0 1-1 1h-14a1 1 0 0 1-1-1z',
          fill: 'none', stroke: 'currentColor', strokeWidth: 1.5, strokeLinejoin: 'round',
        }))
    }

    function fileIcon() {
      return h('svg', { viewBox: '0 0 24 24', width: 15, height: 15, 'aria-hidden': 'true' },
        h('path', {
          d: 'M7 3.8h6.5L17.5 8v12.2H7z M13.3 3.8V8h4.2',
          fill: 'none', stroke: 'currentColor', strokeWidth: 1.5, strokeLinejoin: 'round',
        }))
    }

    function FilePane(props) {
      const sessionId = props.sessionId || props.fallbackSessionId || ''
      const [path, setPath] = useState('')
      const [state, setState] = useState({ status: 'loading', entries: [], error: null })
      const tabInfo = typeof props.useTabInfo === 'function' ? props.useTabInfo() : null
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
            const code = response.status === 401 ? 'E_EMBED_TICKET_EXPIRED'
              : (data.error || 'E_FILE_FAILED')
            setState({ status: 'error', entries: [], error: code })
            if (code === 'E_NODE_OFFLINE' || code === 'E_NODE_INCOMPATIBLE'
                || code === 'E_NODE_REVOKED' || code === 'E_NODE_UNKNOWN_STATUS'
                || code === 'E_EMBED_TICKET_EXPIRED') {
              reportEmbedError(code)
            }
            return
          }
          setState({ status: 'ready', entries: Array.isArray(data.entries) ? data.entries : [], error: null })
        } catch {
          setState({ status: 'error', entries: [], error: 'E_NODE_CONNECTION' })
          reportEmbedError('E_NODE_CONNECTION')
        }
      }, [sessionId])
      useEffect(() => { load(path) }, [load, path])

      const segments = path === '' ? [] : path.split('/')
      const goUp = () => setPath(segments.slice(0, -1).join('/'))
      const enter = (name) => setPath(path === '' ? name : `${path}/${name}`)
      const collapse = () => {
        try {
          const tab = tabInfo?.tab
          if (tab && typeof props.hideTab === 'function') {
            props.hideTab(tab.id)
            return
          }
          tab?.actions?.close?.()
        } catch { /* ignore */ }
      }
      const fileHref = (name) => `/__moss/sessions/${encodeURIComponent(sessionId)}/files/download?path=${
        encodeURIComponent(path === '' ? name : `${path}/${name}`)}`
      return h('div', { className: 'mnf-pane' }, [
        h('div', { key: 'head', className: 'mnf-head' }, [
          h('div', { key: 'title-wrap', className: 'mnf-title-wrap' }, [
            h('span', { key: 'title', className: 'mnf-title' }, '文件'),
            h('span', { key: 'sub', className: 'mnf-sub' }, '只读 · 来自本地节点'),
          ]),
          h('button', {
            key: 'collapse',
            type: 'button',
            className: 'mnf-collapse',
            title: '收起文件面板',
            'aria-label': '收起文件面板',
            onClick: collapse,
          }, '»'),
        ]),
        h('div', { key: 'path', className: 'mnf-path-row' }, [
          h('button', {
            key: 'up',
            type: 'button',
            className: 'mnf-btn mnf-up',
            disabled: path === '',
            title: '返回上一级',
            onClick: goUp,
          }, '返回上一级'),
          h('div', {
            key: 'crumb',
            className: 'mnf-breadcrumb',
            title: path === '' ? '项目根目录' : path,
          }, [
            h('span', { key: 'label', className: 'mnf-path-label' }, '路径：'),
            h('button', {
              key: 'root',
              type: 'button',
              className: 'mnf-crumb',
              onClick: () => setPath(''),
            }, '/'),
            ...segments.flatMap((segment, index) => [
              ...(index === 0 ? [] : [
                h('span', { key: `slash-${segment}-${index}`, className: 'mnf-sep-slash', 'aria-hidden': 'true' }, '/'),
              ]),
              h('button', {
                key: `seg-${segment}-${index}`,
                type: 'button',
                className: 'mnf-sep',
                onClick: () => setPath(segments.slice(0, index + 1).join('/')),
              }, segment),
            ]),
          ]),
        ]),
        h('div', { key: 'list', className: 'mnf-body' },
          state.status === 'loading'
            ? h('div', { className: 'mnf-empty' }, '正在读取文件…')
            : state.status === 'error'
              ? h('div', { className: 'mnf-error', role: 'alert' }, [
                h('span', { key: 'text' }, fileErrorText(state.error)),
                h('button', {
                  key: 'retry', type: 'button', className: 'mnf-btn mnf-retry',
                  onClick: () => load(path),
                }, '重试'),
              ])
              : state.entries.length === 0
                ? h('div', { className: 'mnf-empty' }, '还没有文件。')
                : h('ul', { className: 'mnf-list' }, state.entries.map(entry => h('li', {
                  key: entry.name,
                  className: 'mnf-item',
                }, entry.kind === 'dir'
                  ? h('div', { key: 'row', className: 'mnf-row' }, [
                    h('span', { key: 'icon', className: 'mnf-icon' }, folderIcon()),
                    h('span', { key: 'name', className: 'mnf-name', title: entry.name }, entry.name),
                    h('button', {
                      key: 'enter', type: 'button', className: 'mnf-btn',
                      onClick: () => enter(entry.name),
                    }, '进入'),
                  ])
                  : h('div', { key: 'row', className: 'mnf-row' }, [
                    h('span', { key: 'icon', className: 'mnf-icon' }, fileIcon()),
                    h('span', { key: 'name', className: 'mnf-name', title: entry.name }, entry.name),
                    h('span', { key: 'size', className: 'mnf-size' }, formatSize(entry.size)),
                    h('a', {
                      key: 'download', className: 'mnf-btn', href: fileHref(entry.name), download: '',
                    }, '下载'),
                  ])))),
        ),
        h('div', { key: 'hint', className: 'mnf-hint' },
          '只能查看和下载项目目录内的文件；不会同步到 Moss。'),
      ])
    }

    function apply(ctx) {
      const params = embedParams()
      const sidebarRight = ctx.sidebarRight
        ?? (typeof ctx.get === 'function' ? ctx.get('sidebarRight') : undefined)
      const hideTab = (tabId) => {
        try { sidebarRight?.hide?.(tabId) } catch { /* ignore */ }
      }
      let filesTabOpened = false
      const openFilesTab = (sessionId) => {
        if (filesTabOpened) return
        try {
          const narrow = typeof window !== 'undefined' && window.innerWidth < 768
          const activeBefore = sidebarRight?.active?.()
          if (activeBefore?.kind === TAB_KIND) {
            if (narrow) {
              if (sidebarRight?.isExpanded?.() !== false) sidebarRight?.hide?.(activeBefore.id)
              filesTabOpened = true
              return
            }
            if (sidebarRight?.isExpanded?.() !== false) {
              filesTabOpened = true
              return
            }
          }
          if (typeof sidebarRight?.openTabIn === 'function' && sessionId) {
            sidebarRight.openTabIn(sessionId, TAB_KIND)
          } else if (typeof sidebarRight?.openTab === 'function') {
            sidebarRight.openTab(TAB_KIND)
          }
          setTimeout(() => {
            try {
              if (filesTabOpened) return
              const active = sidebarRight?.active?.()
              if (active?.kind !== TAB_KIND) return
              filesTabOpened = true
              // 仅自动打开时按窄屏默认收起；用户手动打开不会被后续定时器关闭。
              if (narrow && sidebarRight?.isExpanded?.() !== false) sidebarRight?.hide?.(active.id)
            } catch { /* ignore */ }
          }, 50)
        } catch { /* ignore */ }
      }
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
          ctx.effect(() => {
            const timers = [80, 400, 1200, 2500, 5000].map(delay =>
              setTimeout(() => openFilesTab(params.session), delay))
            return () => { for (const timer of timers) clearTimeout(timer) }
          }, 'moss-node-embed: open files tab')
        }
        ctx.effect(() => {
          const allowedOrigin = parentOrigin()
          const onMessage = (event) => {
            if (!allowedOrigin || event.origin !== allowedOrigin) return
            const data = event.data
            if (!data || typeof data !== 'object') return
            if (data.type === 'moss:open-session' && typeof data.sessionId === 'string') {
              openSession(data.sessionId)
              openFilesTab(data.sessionId)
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
            kind: TAB_KIND,
            keepMounted: true,
            title: () => '文件',
          })
        } catch { /* ignore duplicate registration */ }
      }
      if (ctx.slots && typeof ctx.slots.inject === 'function') {
        ctx.slots.inject('sidebar.right.pane.tab', () => ctx.slots.register({
          name: 'sidebar.right.pane.tab',
          key: TAB_ID,
          inject: () => ({ hideTab, fallbackSessionId: params.session }),
        }, FilePane))
      }
      const style = document.createElement('style')
      style.textContent = `
html[data-moss-embed="1"] div:has(> [data-shell-bottom]) > div:has([data-sidebar-toggle]),
html[data-moss-embed="1"] [class*="_sidebarCol"],
html[data-moss-embed="1"] [data-slot="sidebar.workspaces"],
html[data-moss-embed="1"] aside[aria-label="侧边栏"],
html[data-moss-embed="1"] .ds-sidebar { display: none !important; }
html[data-moss-embed="1"] div:has(> [data-shell-bottom]) { grid-template-columns: 0 minmax(0, 1fr) minmax(0, 45%) !important; }
html[data-moss-embed="1"] div:has(> [data-shell-bottom])[data-rightbar-collapsed] { grid-template-columns: 0 minmax(0, 1fr) 0 !important; }
.mnf-pane{display:flex;flex-direction:column;height:100%;min-height:0;padding:8px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-primary);min-width:0;box-sizing:border-box}
.mnf-head{display:flex;align-items:center;justify-content:space-between;gap:6px;min-width:0;padding-bottom:6px;border-bottom:1px solid var(--dsw-alias-border-l2)}
.mnf-title-wrap{display:flex;align-items:baseline;gap:6px;min-width:0;flex-wrap:wrap}
.mnf-title{font-weight:600;flex:none}
.mnf-sub{font-size:11px;color:var(--dsw-alias-label-tertiary);min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mnf-collapse{flex:none;width:26px;height:26px;padding:0;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-primary);font:inherit;cursor:pointer}
.mnf-path-row{display:flex;align-items:center;gap:6px;margin:6px 0;min-width:0}
.mnf-btn{flex:none;display:inline-flex;align-items:center;justify-content:center;height:26px;padding:0 8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-primary);font:inherit;font-size:12px;line-height:1;text-decoration:none;cursor:pointer;box-sizing:border-box}
.mnf-btn:hover{background:var(--dsw-alias-interactive-bg-hover)}
.mnf-up:disabled{opacity:.45;cursor:default}
.mnf-breadcrumb{display:flex;align-items:center;min-width:0;overflow-x:auto;white-space:nowrap;font-size:12px}
.mnf-path-label{color:var(--dsw-alias-label-tertiary);flex:none}
.mnf-crumb,.mnf-sep{border:0;background:transparent;padding:0 2px;color:var(--dsw-alias-label-secondary);font:inherit;cursor:pointer;flex:none}
.mnf-crumb:hover,.mnf-sep:hover{color:var(--dsw-alias-label-primary)}
.mnf-body{flex:1;min-height:0;overflow-y:auto}
.mnf-list{list-style:none;margin:0;padding:0}
.mnf-item{min-width:0}
.mnf-row{display:flex;align-items:center;gap:5px;width:100%;min-height:32px;padding:3px 4px;border-radius:var(--dsw-radius-sm);box-sizing:border-box}
.mnf-row:hover{background:var(--dsw-alias-interactive-bg-hover)}
.mnf-icon{flex:none;display:inline-flex;color:var(--dsw-alias-label-secondary)}
.mnf-name{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mnf-size{flex:none;color:var(--dsw-alias-label-tertiary);font-size:11px}
.mnf-empty,.mnf-error{padding:16px 4px;color:var(--dsw-alias-label-tertiary);font-size:12px}
.mnf-error{display:flex;flex-direction:column;gap:8px;color:var(--dsw-alias-state-error-primary)}
.mnf-retry{align-self:flex-start}
.mnf-hint{flex:none;margin-top:8px;padding-top:8px;border-top:1px solid var(--dsw-alias-border-l2);font-size:11px;line-height:16px;color:var(--dsw-alias-label-tertiary)}
@media (max-width: 767px){
  .mnf-size{display:none}
  .mnf-sub{max-width:150px}
}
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
