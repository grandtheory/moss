window.__ModuleLoader__.load({
  id: '@moss/skillmaster-panel',
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: 'Module' })

    const React = require('react')
    const { createElement: h, useEffect, useState } = React

    const PANEL = 'moss-skillmaster'
    // install-profile.mjs 在安装时按 MOSS_SKILLMASTER_CONSOLE_URL 重写这一行。
    const DEFAULT_URL = 'https://console.skillmasterai.com/'
    const LOAD_HINT_MS = 8000

    function SkillMasterIcon({ size = 16 }) {
      return h('svg', {
        width: size,
        height: size,
        viewBox: '0 0 16 16',
        fill: 'none',
        stroke: 'currentColor',
        strokeWidth: 1.35,
        strokeLinecap: 'round',
        strokeLinejoin: 'round',
        'aria-hidden': true,
      }, h('path', { d: 'M8 2.6l1.15 3.25L12.4 7l-3.25 1.15L8 11.4 6.85 8.15 3.6 7l3.25-1.15z' }))
    }

    function SkillMasterPanel() {
      const [nonce, setNonce] = useState(0)
      const [loaded, setLoaded] = useState(false)
      const [timedOut, setTimedOut] = useState(false)

      useEffect(() => {
        if (loaded) return undefined
        const timer = setTimeout(() => setTimedOut(true), LOAD_HINT_MS)
        return () => clearTimeout(timer)
      }, [nonce, loaded])

      const refresh = () => {
        setLoaded(false)
        setTimedOut(false)
        setNonce(value => value + 1)
      }

      return h('div', { className: 'msp-root' }, [
        h('div', { key: 'head', className: 'msp-head' }, [
          h('div', { key: 'title', className: 'msp-title' }, [
            'SkillMaster',
            h('span', { key: 'sub', className: 'msp-sub' }, '技能库'),
          ]),
          h('div', { key: 'actions', className: 'msp-actions' }, [
            h('button', {
              key: 'refresh',
              type: 'button',
              className: 'msp-btn',
              onClick: refresh,
            }, '刷新'),
            h('a', {
              key: 'open',
              className: 'msp-btn msp-primary',
              href: DEFAULT_URL,
              target: '_blank',
              rel: 'noopener noreferrer',
            }, '在新标签打开 ↗'),
          ]),
        ]),
        h('div', { key: 'body', className: 'msp-body' }, [
          h('iframe', {
            key: `frame-${nonce}`,
            className: 'msp-frame',
            src: DEFAULT_URL,
            title: 'SkillMaster',
            referrerPolicy: 'strict-origin-when-cross-origin',
            onLoad: () => setLoaded(true),
          }),
          loaded ? null : h('div', { key: 'overlay', className: 'msp-overlay' }, [
            h('div', { key: 'spinner', className: 'msp-spinner' }),
            h('div', { key: 'text' }, '正在打开 SkillMaster 控制台…'),
            timedOut ? h('div', { key: 'hint', className: 'msp-hint' },
              '如果一直空白，点右上角“在新标签打开”。登录在 SkillMaster 自己的页面里完成。') : null,
          ]),
        ]),
      ])
    }

    function apply(ctx) {
      ctx.slots.inject('sidebar.panellist', () => ctx.slots.register({
        name: 'sidebar.panellist',
        id: PANEL,
        order: 30,
        label: () => 'SkillMaster',
      }, SkillMasterIcon))
      ctx.slots.inject('main', () => ctx.slots.register({
        name: 'main',
        key: PANEL,
      }, SkillMasterPanel))
    }

    exports.apply = apply
    exports.inject = ['slots']
    return module.exports
  },
  meta: () => ({
    stylesheets: {
      'moss-skillmaster-panel.css': {
        text: () => `
.msp-root{display:flex;flex-direction:column;height:100%;min-height:0;background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-primary)}
.msp-head{display:flex;align-items:center;gap:10px;min-height:49px;padding:0 16px;border-bottom:1px solid var(--dsw-alias-border-l2)}
.msp-title{font-size:14px;font-weight:600;letter-spacing:-.01em}
.msp-sub{margin-left:6px;font-size:12px;font-weight:400;color:var(--dsw-alias-label-tertiary)}
.msp-actions{margin-left:auto;display:flex;gap:7px;align-items:center}
.msp-btn{display:inline-flex;align-items:center;gap:6px;height:28px;padding:0 9px;border:1px solid var(--dsw-alias-border-l3);border-radius:7px;background:var(--dsw-alias-button-elevated-fill);color:var(--dsw-alias-label-secondary);font:inherit;font-size:12px;cursor:pointer;text-decoration:none}
.msp-btn:hover{background:var(--dsw-alias-interactive-bg-hover);color:var(--dsw-alias-label-primary)}
.msp-primary{background:var(--dsw-alias-label-primary);border-color:transparent;color:var(--dsw-alias-label-primary-foreground)}
.msp-primary:hover{background:var(--dsw-alias-label-primary);color:var(--dsw-alias-label-primary-foreground);opacity:.9}
.msp-body{position:relative;flex:1;min-height:0;background:var(--dsw-alias-bg-base)}
.msp-frame{display:block;width:100%;height:100%;border:0}
.msp-overlay{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;padding:24px;background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-secondary);font-size:12px;text-align:center}
.msp-spinner{width:22px;height:22px;border-radius:50%;border:2px solid var(--dsw-alias-border-l2);border-top-color:var(--dsw-alias-label-secondary);animation:msp-spin 1s linear infinite}
.msp-hint{max-width:34ch;color:var(--dsw-alias-label-tertiary)}
@keyframes msp-spin{to{transform:rotate(360deg)}}
@media (prefers-reduced-motion:reduce){.msp-spinner{animation:none}}
@media (max-width:760px){.msp-head{padding:0 12px}}
`,
      },
    },
  }),
})
