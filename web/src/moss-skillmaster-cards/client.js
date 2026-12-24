window.__ModuleLoader__.load({
  id: '@moss/skillmaster-cards',
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: 'Module' })

    const React = require('react')
    const { createElement: h } = React

    const KIND = 'moss-skillmaster-card'
    const SEARCH = /\bskmr\s+skills\s+search\b/
    const INVOKE = /\bskmr\s+skill\s+invoke\b/
    const STATE_TEXT = {
      running: '进行中', done: '完成', error: '失败', background: '后台运行', stopped: '已停止',
    }

    /** Read the bash command from a `tool/call` session event. */
    function bashCommand(event) {
      if (event?.type !== 'tool/call' || event.data?.name !== 'bash') return ''
      let args = event.data.arguments
      if (typeof args === 'string') {
        try {
          args = JSON.parse(args)
        } catch {
          return ''
        }
      }
      return typeof args?.command === 'string' ? args.command : ''
    }

    const VALUE_FLAGS = new Set([
      '--limit', '--scope', '--exclude', '--category',
      '--public-tag', '--my-tag', '--label', '--offset',
    ])

    /** Split a shell fragment into tokens, respecting quotes and stopping at ; | &. */
    function tokensOf(raw) {
      const tokens = []
      let current = ''
      let quote = ''
      let started = false
      for (const ch of String(raw ?? '')) {
        if (quote !== '') {
          if (ch === quote) quote = ''
          else current += ch
          continue
        }
        if (ch === '"' || ch === "'") {
          quote = ch
          started = true
          continue
        }
        if (ch === ';' || ch === '|' || ch === '&') break
        if (/\s/.test(ch)) {
          if (started) {
            tokens.push(current)
            current = ''
            started = false
          }
          continue
        }
        current += ch
        started = true
      }
      if (started) tokens.push(current)
      return tokens
    }

    /** First token that is neither an option nor an option's value. */
    function targetOf(raw) {
      const tokens = tokensOf(raw)
      for (let index = 0; index < tokens.length; index += 1) {
        const token = tokens[index]
        if (token.startsWith('-')) {
          if (VALUE_FLAGS.has(token)) index += 1
          continue
        }
        return token
      }
      return ''
    }

    /** Identify the skmr verb and the value worth showing (query or address). */
    function cardOf(command) {
      if (typeof command !== 'string' || command === '') return undefined
      const search = SEARCH.exec(command)
      if (search !== null) {
        return { kind: 'search', target: targetOf(command.slice(search.index + search[0].length)) }
      }
      const invoke = INVOKE.exec(command)
      if (invoke !== null) {
        return { kind: 'invoke', target: targetOf(command.slice(invoke.index + invoke[0].length)) }
      }
      return undefined
    }

    // DSH reports a non-zero command exit as a normal result and appends its
    // marker on its own line at the end (`[exit code: 4]`, `[timed out after …]`,
    // `[killed by signal: …]`, `[stopped: …]`, `[still running after …; moved to
    // background job …]`). Only the last lines count: a skill body may contain
    // the same text as an example.
    const RESULT_MARKER = /^\[(exit code: [1-9]\d*|timed out after [^\]]*|killed by signal: [^\]]*|stopped: [^\]]*|still running after [^\]]*)\]$/

    function resultState(message) {
      if (message?.isError === true) return 'error'
      if (!Array.isArray(message?.content)) return 'done'
      const text = message.content
        .filter(block => block?.type === 'text' && typeof block.text === 'string')
        .map(block => block.text)
        .join('\n')
      if (text === '') return 'done'
      const lines = text.trimEnd().split('\n').slice(-3).map(line => line.trim())
      for (const line of lines) {
        const match = RESULT_MARKER.exec(line)
        if (match === null) continue
        if (match[1].startsWith('still running after')) return 'background'
        if (match[1].startsWith('stopped: ')) return 'stopped'
        return 'error'
      }
      return 'done'
    }

    function resultCallId(event) {
      if (event?.type !== 'tool/result') return undefined
      const message = event.data?.message
      return message?.source?.callId ?? message?.toolCallId ?? event.data?.callId
    }

    const definition = {
      kind: KIND,
      target: 'chat',
      match(event) {
        if (event?.type === 'tool/call') {
          if (cardOf(bashCommand(event)) === undefined) return null
          return { id: String(event.data.callId), role: 'start' }
        }
        const callId = resultCallId(event)
        return callId === undefined ? null : { id: String(callId), role: 'update' }
      },
      start(_context, match) {
        const command = bashCommand(match.event)
        const card = cardOf(command) ?? { kind: 'search', target: '' }
        return { ...card, callId: match.event.data.callId, command, status: 'running', resultSeq: null }
      },
      update(context, match) {
        if (context.state === undefined || match.event.type !== 'tool/result') return context.state
        return {
          ...context.state,
          status: resultState(match.event.data?.message),
          resultSeq: match.event.seq,
        }
      },
      buildViewNode(context) {
        const state = context.state
        if (state === undefined) return null
        return {
          key: context.key,
          kind: KIND,
          id: context.id,
          target: 'chat',
          anchorSeq: state.resultSeq ?? context.start?.event?.seq ?? 0,
          location: context.start?.location ?? { kind: 'unresolved' },
          groupTree: 'turn',
          visibility: 'visible',
          data: state,
        }
      },
    }

    function SkillMasterCard({ node }) {
      const data = node?.data ?? {}
      const search = data.kind === 'search'
      return h('div', {
        className: 'msc-row',
        'data-state': data.status ?? 'running',
        'data-msc-kind': data.kind ?? '',
      }, [
        h('span', { key: 'mark', className: 'msc-mark', 'aria-hidden': true }, '✦'),
        h('span', { key: 'title', className: 'msc-title' }, search ? '搜索 SkillMaster' : 'SkillMaster'),
        h('span', {
          key: 'target',
          className: 'msc-target',
          title: data.target ?? '',
        }, data.target ?? ''),
        h('span', { key: 'state', className: 'msc-state' }, STATE_TEXT[data.status] ?? ''),
      ])
    }

    function apply(ctx) {
      ctx.uiConversation.events.register(definition)
      ctx.slots.inject('conversation.chat.node', () => ctx.slots.register({
        name: 'conversation.chat.node',
        key: KIND,
      }, SkillMasterCard))
    }

    exports.apply = apply
    exports.inject = ['uiConversation', 'slots']
    return module.exports
  },
  meta: () => ({
    stylesheets: {
      'moss-skillmaster-cards.css': {
        text: () => `
.msc-row{display:flex;align-items:center;gap:6px;min-width:0;max-width:100%;padding:2px 0;color:var(--dsw-alias-label-secondary);font-size:var(--dsh-content-font-size-secondary,13px);line-height:calc(20px + var(--dsh-content-font-delta-secondary,0px))}
.msc-mark{flex:none;color:var(--dsw-alias-state-business-primary)}
.msc-title{flex:none;color:var(--dsw-alias-label-primary);font-weight:510}
.msc-target{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:auto}
.msc-state{flex:none;color:var(--dsw-alias-label-tertiary);font-size:11px}
.msc-row[data-state=error] .msc-state{color:var(--dsw-alias-state-error-primary)}
.msc-row[data-state=running] .msc-mark{opacity:.6}
`,
      },
    },
  }),
})
