window.__ModuleLoader__.load({
  id: `@moss/workbench-client`,
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: `Module` })

    const React = require('react')
    const {
      useState,
      useEffect,
      useMemo,
      useRef,
      useSyncExternalStore,
      createElement: h,
    } = React
    const {
      Menu,
      Modal,
      Button,
      IconChecklistOutlineRegular,
      IconEllipsisOutlineRegular,
      IconFolderOpenRegular,
      IconNewChatOutlineRegular,
      IconSearchOutlineRegular,
      IconCloseFillRegular,
      IconSlidersTwoOutlineRegular,
      IconProjectAddOutlineRegular,
      IconFlatListOutlineRegular,
      IconClockOutlineRegular,
      IconListPenOutlineRegular,
      IconArchiveOffOutlineRegular,
      IconArchiveOutlineRegular,
      IconArchiveCheckOutlineRegular,
      IconUnarchiveOutlineRegular,
    } = require('@deepseek-ai/dsh-client-ui-primitives/client')

    const PACKAGE = '@moss/workbench-client'
    const TASK_PANEL = 'moss-task-detail'
    const ATTENTION_PANEL = 'moss-attention'
    const LOCAL_PROJECT_PANEL = 'moss-local-project'
    const LOCAL_SESSION_PANEL = 'moss-local-session'
    const LOCAL_AGENT_API = '/portal/local-agents/api'

    /** 通知点击带来的目标会话查询参数；读取后由首次导航决定打开还是回退。 */
    function readOpenSessionParam() {
      if (typeof window === 'undefined' || !window.location) return null
      try {
        const url = new URL(window.location.href)
        const value = url.searchParams.get('moss_open_session')
        return typeof value === 'string' && value !== '' ? value : null
      } catch {
        return null
      }
    }

    function clearOpenSessionParam() {
      if (typeof window === 'undefined' || !window.location) return
      try {
        if (typeof window.history?.replaceState !== 'function') return
        const url = new URL(window.location.href)
        if (!url.searchParams.has('moss_open_session')) return
        url.searchParams.delete('moss_open_session')
        const search = url.searchParams.toString()
        const next = `${url.pathname}${search === '' ? '' : `?${search}`}${url.hash}`
        window.history.replaceState(window.history.state ?? null, '', next)
      } catch { /* 无历史 API 的宿主里保持原 URL */ }
    }

    /** 与服务端一致：8000 上限按 Unicode code point 计数，不按 UTF-16 单元。 */
    function charCount(value) {
      return Array.from(typeof value === 'string' ? value : '').length
    }

    const MOSS_ENVELOPE_SCHEMA = 'moss.agent.v1'
    const MOSS_ENVELOPE_RULE_ID = 'moss-agent-envelope'
    const MOSS_ENVELOPE_ARTIFACT_MAX = 20
    const MOSS_ENVELOPE_ARTIFACT_VISIBLE = 4
    const MOSS_ENVELOPE_COLLAPSE_LINES = 12
    const MOSS_ENVELOPE_COLLAPSE_CHARS = 1000
    const MOSS_ENVELOPE_NOTICE_MS = 1800
    const MOSS_ENVELOPE_COPIED_MS = 1600
    let mossEnvelopeInstanceSeq = 0

    /** 校验 canonical Moss Agent Envelope 形状；不合法一律回退普通文本。 */
    function mossEnvelopeIsCanonical(envelope) {
      if (envelope === null || typeof envelope !== 'object' || Array.isArray(envelope)) return false
      if (envelope.schema !== MOSS_ENVELOPE_SCHEMA) return false
      if (envelope.kind !== 'ASSIGNMENT' && envelope.kind !== 'REPORT') return false
      if (typeof envelope.messageId !== 'string' || envelope.messageId.trim() === '') return false
      const metadata = envelope.metadata
      if (metadata === null || typeof metadata !== 'object' || Array.isArray(metadata)) return false
      if (typeof metadata.assignmentId !== 'string' || metadata.assignmentId.trim() === '') return false
      if (typeof metadata.fromSessionId !== 'string' || metadata.fromSessionId.trim() === '') return false
      if (typeof metadata.toSessionId !== 'string' || metadata.toSessionId.trim() === '') return false
      return true
    }

    /** 产物统一为 Session 工作区相对路径；拒绝绝对路径、..、空段、Unicode 行/格式控制与未配对代理项。 */
    function mossEnvelopeHasForbiddenControl(value) {
      return /[\u0000-\u001f\u007f-\u009f\u061c\u200e\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069]/u.test(value)
    }

    function mossEnvelopeHasUnpairedSurrogate(value) {
      for (let index = 0; index < value.length; index += 1) {
        const code = value.charCodeAt(index)
        if (code >= 0xd800 && code <= 0xdbff) {
          const next = value.charCodeAt(index + 1)
          if (!(next >= 0xdc00 && next <= 0xdfff)) return true
          index += 1
        } else if (code >= 0xdc00 && code <= 0xdfff) {
          return true
        }
      }
      return false
    }

    function mossEnvelopeSanitizeField(value) {
      let text = String(value ?? '')
      try {
        text = typeof text.toWellFormed === 'function'
          ? text.toWellFormed()
          : text.replace(/\p{Cs}/gu, '\uFFFD')
      } catch { /* ignore malformed surrogate cleanup */ }
      return text
        .replace(/[\u0000-\u001f\u007f-\u009f\u061c\u200e\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069]/gu, ' ')
        .replace(/\s+/gu, ' ')
        .trim()
    }

    function mossEnvelopeArtifactPath(value) {
      if (typeof value !== 'string' || mossEnvelopeHasUnpairedSurrogate(value)) return ''
      if (mossEnvelopeHasForbiddenControl(value)) return ''
      const raw = value.trim().replace(/\\/g, '/')
      if (raw === '') return ''
      const stripped = raw.replace(/^(?:\.\/)+/u, '')
      if (stripped === '') return ''
      if (stripped.startsWith('/') || /^[A-Za-z]:\//u.test(stripped)) return ''
      const segments = stripped.split('/')
      if (segments.some(segment => segment === '' || segment === '.' || segment === '..')) return ''
      const cleaned = segments.join('/')
      return cleaned === 'files' || cleaned.startsWith('files/') ? cleaned : 'files/' + cleaned
    }

    /**
     * 剥离发送方生成的 REPORT 内部行：仅正文首行的 header `项目 id/会话 id` 行、
     * 仅末尾的 task_get 提示，以及仅在信封 artifacts 数组非空时存在的尾部生成
     * `产物：` 列表；Worker 正文内容（含正文内类似行、失败输出里的产物列表与多空行）保持原样。
     */
    function mossEnvelopeCleanReportBody(value, hasGeneratedArtifacts = false) {
      if (typeof value !== 'string' || value === '') return ''
      const lines = value.split(/\r?\n/u)
      let taskGetIndex = -1
      for (let index = lines.length - 1; index >= 0; index -= 1) {
        if (lines[index].trim() === '') continue
        if (/^\s*完整结果可用 task_get 查看项目\s+.*。\s*$/u.test(lines[index])) taskGetIndex = index
        break
      }
      let generatedStart = -1
      if (hasGeneratedArtifacts && taskGetIndex > 0) {
        let cursor = taskGetIndex - 1
        while (cursor >= 0 && lines[cursor].trim() === '') cursor -= 1
        const bulletEnd = cursor
        while (cursor >= 0 && /^\s*-\s+/u.test(lines[cursor])) cursor -= 1
        if (cursor >= 0 && /^\s*产物：\s*$/u.test(lines[cursor]) && bulletEnd > cursor) {
          generatedStart = cursor
        }
      }
      const removed = new Set()
      let removedHeader = false
      for (let index = 0; index < lines.length; index += 1) {
        if (lines[index].trim() === '') continue
        if (/^\s*项目 id：.*(?:；|;)\s*会话 id：/u.test(lines[index])) {
          removedHeader = true
          removed.add(index)
        }
        break
      }
      if (generatedStart !== -1) {
        for (let index = generatedStart; index <= taskGetIndex; index += 1) removed.add(index)
        if (generatedStart > 0 && lines[generatedStart - 1].trim() === '') {
          removed.add(generatedStart - 1)
        }
        for (let index = taskGetIndex + 1; index < lines.length; index += 1) {
          if (lines[index].trim() !== '') break
          removed.add(index)
        }
      } else if (taskGetIndex !== -1) {
        removed.add(taskGetIndex)
        if (taskGetIndex > 0 && lines[taskGetIndex - 1].trim() === '') {
          removed.add(taskGetIndex - 1)
        }
        for (let index = taskGetIndex + 1; index < lines.length; index += 1) {
          if (lines[index].trim() !== '') break
          removed.add(index)
        }
      }
      const kept = lines.filter((_, index) => !removed.has(index))
      if (removedHeader) {
        while (kept.length > 0 && kept[0].trim() === '') kept.shift()
      }
      return kept.join('\n')
    }

    /**
     * 把 Moss Agent Envelope 渲染成 Assignment / Report block 的数据。
     * 展示字段只保留可读正文、旧前缀摘要、状态/原因与产物路径；
     * artifactSessionId 是隐藏的产物路由字段，不显示、不复制。
     */
    function mossEnvelopeView(envelope, readable) {
      const kind = envelope.kind === 'REPORT' ? 'REPORT' : 'ASSIGNMENT'
      const title = kind === 'REPORT' ? '子会话回报' : '主会话指派'
      const metadata = envelope.metadata !== null && typeof envelope.metadata === 'object'
        ? envelope.metadata : {}
      const internalIds = new Set(
        [metadata.fromSessionId, metadata.toSessionId]
          .filter(value => typeof value === 'string' && value.trim() !== '')
          .map(value => value.trim()))
      const isLikelyInternalId = value => internalIds.has(value)
        || /^[ts]_[0-9a-f]{12}$/iu.test(value)
        || /^(?:session-)?[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/iu.test(value)
      const envelopeArtifacts = Array.isArray(envelope.artifacts) ? envelope.artifacts : []
      const rawArtifacts = envelopeArtifacts
        .map(mossEnvelopeArtifactPath)
        .filter(item => item !== '')
      let meta = ''
      let status = ''
      let reason = ''
      let body = typeof readable === 'string' ? readable : ''
      const source = typeof readable === 'string' ? readable : ''
      const assignmentPrefix = '【来自主会话'
      const reportPrefix = '【来自子会话'
      if (source.startsWith(assignmentPrefix) || source.startsWith(reportPrefix)) {
        const prefix = source.startsWith(assignmentPrefix) ? assignmentPrefix : reportPrefix
        const closeMatch = /】(?=\r?\n|$)/u.exec(source.slice(prefix.length))
        const close = closeMatch === null ? -1 : prefix.length + closeMatch.index
        if (close !== -1) {
          const inner = mossEnvelopeSanitizeField(
            source.slice(prefix.length, close).replace(/^｜/u, ''))
          const after = source.slice(close + 1)
          body = after.replace(/^\r?\n/u, '').replace(/^\r?\n/u, '')
          if (prefix === assignmentPrefix) {
            meta = inner
          } else {
            const metaParts = []
            for (const part of inner.split('｜')) {
              const item = mossEnvelopeSanitizeField(part)
              if (item === '') continue
              if (item.startsWith('状态：')) status = mossEnvelopeSanitizeField(item.slice('状态：'.length))
              else if (item.startsWith('原因：')) {
                const value = mossEnvelopeSanitizeField(item.slice('原因：'.length))
                if (value !== '') reason = '原因：' + value
              } else if (item.startsWith('会话：')
                  && isLikelyInternalId(mossEnvelopeSanitizeField(item.slice('会话：'.length)))) {
                continue
              } else if (item.startsWith('项目：')
                  && isLikelyInternalId(mossEnvelopeSanitizeField(item.slice('项目：'.length)))) {
                continue
              } else metaParts.push(item)
            }
            meta = metaParts.join(' · ')
            body = mossEnvelopeCleanReportBody(
              body, envelopeArtifacts.length > 0 && !status.includes('失败'))
          }
        }
      }
      const artifacts = rawArtifacts.slice(0, MOSS_ENVELOPE_ARTIFACT_MAX)
      const artifactTotal = Number.isInteger(envelope.artifactTotal)
        && envelope.artifactTotal >= rawArtifacts.length
        ? envelope.artifactTotal : rawArtifacts.length
      const artifactSessionId = typeof metadata.fromSessionId === 'string' ? metadata.fromSessionId.trim() : ''
      const failed = kind === 'REPORT' && status.includes('失败')
      const statusKind = kind !== 'REPORT' || status === ''
        ? ''
        : failed ? 'error' : status === '已完成' ? 'success' : 'neutral'
      return {
        kind,
        title,
        meta,
        status,
        reason,
        statusKind,
        body,
        artifacts,
        artifactTotal,
        artifactSessionId,
      }
    }

    function mossEnvelopeLineCount(value) {
      if (typeof value !== 'string' || value === '') return 0
      const normalized = value.replace(/(?:\r?\n)+$/u, '')
      return normalized === '' ? 0 : normalized.split(/\r?\n/u).length
    }

    function mossEnvelopeNeedsCollapse(body) {
      return typeof body === 'string'
        && (mossEnvelopeLineCount(body) > MOSS_ENVELOPE_COLLAPSE_LINES
          || charCount(body) > MOSS_ENVELOPE_COLLAPSE_CHARS)
    }

    /** UserText rule：仅把「旧前缀 + 末尾 canonical Moss 信封」整条识别成结构化节点。 */
    function createMossEnvelopeRule() {
      return {
        id: MOSS_ENVELOPE_RULE_ID,
        order: 0,
        match(text, from) {
          if (from !== 0 || typeof text !== 'string') return undefined
          if (!text.startsWith('【来自主会话') && !text.startsWith('【来自子会话')) return undefined
          const marker = '{"schema":"' + MOSS_ENVELOPE_SCHEMA + '"'
          const index = text.lastIndexOf(marker)
          if (index <= 0) return undefined
          const tail = text.slice(index)
          let envelope
          try {
            envelope = JSON.parse(tail)
          } catch {
            return undefined
          }
          if (!mossEnvelopeIsCanonical(envelope) || JSON.stringify(envelope) !== tail) return undefined
          const readable = text.slice(0, index)
          if (envelope.kind === 'ASSIGNMENT' && !readable.startsWith('【来自主会话')) return undefined
          if (envelope.kind === 'REPORT' && !readable.startsWith('【来自子会话')) return undefined
          return {
            id: MOSS_ENVELOPE_RULE_ID,
            start: 0,
            end: text.length,
            data: mossEnvelopeView(envelope, readable),
          }
        },
      }
    }

    function mossEnvelopeSvg(className, strokeWidth, children, extra = {}) {
      return h('svg', {
        className,
        viewBox: '0 0 16 16',
        fill: 'none',
        stroke: 'currentColor',
        strokeWidth,
        strokeLinecap: 'round',
        strokeLinejoin: 'round',
        'aria-hidden': 'true',
        ...extra,
      }, ...children)
    }

    function mossEnvelopeHeaderIcon(kind, failed) {
      if (kind !== 'REPORT') {
        return mossEnvelopeSvg('', 1.6, [
          h('path', { key: 'a', d: 'M3 8h9M8.5 4.5L12 8l-3.5 3.5' }),
        ])
      }
      if (failed) {
        return mossEnvelopeSvg('', 1.6, [
          h('path', { key: 'a', d: 'M8 3.2l5.2 9.1H2.8z' }),
          h('path', { key: 'b', d: 'M8 6.3v2.6' }),
          h('circle', { key: 'c', cx: 8, cy: 10.7, r: 0.6, fill: 'currentColor', stroke: 'none' }),
        ])
      }
      return mossEnvelopeSvg('', 1.6, [
        h('path', { key: 'a', d: 'M3.5 8.2l2.8 2.8 6.2-6.2' }),
      ])
    }

    function mossEnvelopeCopyIcon() {
      return mossEnvelopeSvg('copy-icon', 1.4, [
        h('rect', { key: 'a', x: 5.5, y: 3, width: 7.5, height: 9.5, rx: 1.5 }),
        h('path', { key: 'b', d: 'M3.5 5.5v6A1.5 1.5 0 0 0 5 13h5.2' }),
      ])
    }

    function mossEnvelopeCopiedIcon() {
      return mossEnvelopeSvg('copy-check', 1.6, [
        h('path', { key: 'a', d: 'M3.5 8.2l2.8 2.8 6.2-6.2' }),
      ])
    }

    function mossEnvelopeChevronIcon() {
      return mossEnvelopeSvg('', 1.7, [
        h('path', { key: 'a', d: 'M4 6.2L8 10l4-3.8' }),
      ])
    }

    function mossEnvelopeFileIcon() {
      return mossEnvelopeSvg('', 1.4, [
        h('path', { key: 'a', d: 'M4 2.5h5l3 3v8H4z' }),
        h('path', { key: 'b', d: 'M9 2.5v3h3' }),
      ])
    }

    /** 写入干净正文；不支持或失败时返回 false，由调用方提示。 */
    async function mossCopyPlainText(text) {
      const value = typeof text === 'string' ? text : ''
      try {
        if (typeof navigator !== 'undefined' && navigator.clipboard
            && typeof navigator.clipboard.writeText === 'function') {
          await navigator.clipboard.writeText(value)
          return true
        }
      } catch { /* fall through to textarea fallback */ }
      let area
      const previousFocus = typeof document !== 'undefined' ? document.activeElement : null
      try {
        if (typeof document === 'undefined' || typeof document.createElement !== 'function' || !document.body) return false
        area = document.createElement('textarea')
        area.value = value
        area.setAttribute('readonly', '')
        area.style.position = 'fixed'
        area.style.top = '0'
        area.style.left = '0'
        area.style.opacity = '0'
        document.body.appendChild(area)
        if (typeof area.focus === 'function') area.focus()
        if (typeof area.select === 'function') area.select()
        return typeof document.execCommand === 'function' && document.execCommand('copy') === true
      } catch {
        return false
      } finally {
        try {
          if (area) {
            if (typeof area.remove === 'function') area.remove()
            else if (area.parentNode) area.parentNode.removeChild(area)
          }
        } catch { /* ignore cleanup failure */ }
        if (previousFocus && typeof previousFocus.focus === 'function') {
          try { previousFocus.focus() } catch { /* ignore focus restore failure */ }
        }
      }
    }

    /** 与 dsh-util-workspace-path 的 sessionFileAddress 保持同一地址语法。 */
    function mossSessionFileAddress(sessionId, path) {
      const encodeSegment = segment => encodeURIComponent(segment).replace(/%3A/gi, ':')
      const normalized = mossEnvelopeArtifactPath(path)
      const encodedPath = normalized.split('/').map(encodeSegment).join('/')
      return 'dsh-resource://file/session/' + encodeSegment(String(sessionId)) + '/' + encodedPath
    }

    /** 聊天消息中的 Assignment 指派 / Report 回报 block；隐藏原始信封与内部 ID。 */
    function MossEnvelopeBlock({ node, sessionId, openArtifact, interactive }) {
      const data = node?.data ?? {}
      const isReport = data.kind === 'REPORT'
      const isFailed = isReport && (data.statusKind === 'error'
        || (typeof data.status === 'string' && data.status.includes('失败')))
      const title = typeof data.title === 'string' && data.title !== ''
        ? data.title : isReport ? '子会话回报' : '主会话指派'
      const body = typeof data.body === 'string' ? data.body : ''
      const artifacts = Array.isArray(data.artifacts) ? data.artifacts : []
      const artifactTotal = Number.isInteger(data.artifactTotal) && data.artifactTotal >= artifacts.length
        ? data.artifactTotal : artifacts.length
      const collapsible = mossEnvelopeNeedsCollapse(body)
      const [expanded, setExpanded] = useState(false)
      const [artifactsExpanded, setArtifactsExpanded] = useState(false)
      const [copied, setCopied] = useState(false)
      const [notice, setNotice] = useState('')
      const aliveRef = useRef(true)
      const copyTimerRef = useRef(null)
      const noticeTimerRef = useRef(null)
      const bodyIdRef = useRef(null)
      if (bodyIdRef.current === null) {
        mossEnvelopeInstanceSeq += 1
        bodyIdRef.current = 'mw-envelope-body-' + String(mossEnvelopeInstanceSeq)
      }

      useEffect(() => {
        aliveRef.current = true
        return () => {
          aliveRef.current = false
          if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current)
          if (noticeTimerRef.current !== null) clearTimeout(noticeTimerRef.current)
        }
      }, [])

      const showNotice = text => {
        setNotice(text)
        if (noticeTimerRef.current !== null) clearTimeout(noticeTimerRef.current)
        noticeTimerRef.current = setTimeout(() => {
          noticeTimerRef.current = null
          if (aliveRef.current) setNotice('')
        }, MOSS_ENVELOPE_NOTICE_MS)
      }

      const handleCopy = () => {
        mossCopyPlainText(body).then(ok => {
          if (!aliveRef.current) return
          if (!ok) {
            setCopied(false)
            showNotice('无法复制正文')
            return
          }
          setCopied(true)
          showNotice('已复制正文')
          if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current)
          copyTimerRef.current = setTimeout(() => {
            copyTimerRef.current = null
            if (aliveRef.current) setCopied(false)
          }, MOSS_ENVELOPE_COPIED_MS)
        }).catch(() => {
          if (aliveRef.current) showNotice('无法复制正文')
        })
      }

      const handleArtifact = path => {
        try {
          if (typeof openArtifact !== 'function') throw new Error('sidebarRight unavailable')
          const targetSession = typeof data.artifactSessionId === 'string' && data.artifactSessionId !== ''
            ? data.artifactSessionId : sessionId
          if (typeof targetSession !== 'string' || targetSession === '') throw new Error('session unavailable')
          const result = openArtifact(targetSession, path)
          if (result === false) throw new Error('open failed')
          if (result && typeof result.catch === 'function') {
            result.catch(() => { if (aliveRef.current) showNotice('无法打开该产物') })
          }
        } catch {
          if (aliveRef.current) showNotice('无法打开该产物')
        }
      }

      const status = typeof data.status === 'string' ? data.status : ''
      const reason = typeof data.reason === 'string' ? data.reason : ''
      const meta = typeof data.meta === 'string' ? data.meta : ''
      const statusKind = typeof data.statusKind === 'string' && data.statusKind !== ''
        ? data.statusKind : isFailed ? 'error' : ''
      const bodyId = collapsible ? bodyIdRef.current : undefined

      if (interactive === false) {
        const preview = body.replace(/\s+/gu, ' ').trim()
        const label = isReport
          ? title + (status !== '' ? ' · ' + status : '')
          : title + (meta !== '' ? ' · ' + meta : '')
        return h('span', {
          className: 'mw-envelope-compact ' + (isReport ? 'is-report' : 'is-assignment'),
        }, preview !== '' ? label + '：' + preview : label)
      }

      const head = h('span', { className: 'mw-envelope-head' },
        h('span', { className: 'mw-envelope-identity' },
          h('span', { className: 'mw-envelope-icon', 'aria-hidden': 'true' },
            mossEnvelopeHeaderIcon(isReport ? 'REPORT' : 'ASSIGNMENT', isFailed)),
          h('span', { className: 'mw-envelope-title' }, title),
          status !== ''
            ? h('span', {
              className: 'mw-envelope-status' + (statusKind === 'neutral' ? ' is-neutral' : ''),
            }, status)
            : null),
        h('span', { className: 'mw-envelope-actions' },
          h('button', {
            type: 'button',
            className: 'mw-envelope-copy' + (copied ? ' is-copied' : ''),
            'aria-label': '复制正文',
            onClick: handleCopy,
          }, mossEnvelopeCopyIcon(), mossEnvelopeCopiedIcon())))

      const metaLine = meta !== '' || reason !== ''
        ? h('span', { className: 'mw-envelope-meta' },
          meta !== '' ? h('span', null, meta) : null,
          reason !== ''
            ? h('span', { className: 'mw-envelope-reason' }, reason)
            : null)
        : null

      const bodySection = body !== ''
        ? h('span', {
          className: 'mw-envelope-body-wrap' + (collapsible && !expanded ? ' is-collapsed' : ''),
        },
        h('span', {
          className: 'mw-envelope-body',
          id: bodyId,
          'data-envelope-body': '',
          ...(collapsible && !expanded ? { 'aria-hidden': 'true' } : {}),
        }, body),
        collapsible
          ? h('button', {
            type: 'button',
            className: 'mw-envelope-toggle',
            'aria-expanded': expanded,
            'aria-controls': bodyId,
            onClick: () => setExpanded(value => !value),
          }, mossEnvelopeChevronIcon(),
          h('span', { className: 'mw-envelope-toggle-label' }, expanded ? '收起' : '展开全文'))
          : null)
        : null

      let artifactsSection = null
      if (artifacts.length > 0) {
        const visible = artifactsExpanded
          ? artifacts
          : artifacts.slice(0, MOSS_ENVELOPE_ARTIFACT_VISIBLE)
        const moreCount = Math.max(0, artifactTotal - MOSS_ENVELOPE_ARTIFACT_VISIBLE)
        artifactsSection = h('span', { className: 'mw-envelope-artifacts' },
          h('span', { className: 'mw-envelope-artifacts-label' }, '产物'),
          ...visible.map((path, index) => h('button', {
            key: String(index) + ':' + path,
            type: 'button',
            className: 'mw-envelope-artifact',
            'aria-label': '打开产物 ' + path,
            onClick: () => handleArtifact(path),
          }, mossEnvelopeFileIcon(), h('span', null, path))),
          artifacts.length > MOSS_ENVELOPE_ARTIFACT_VISIBLE
            ? h('button', {
              type: 'button',
              className: 'mw-envelope-artifact-more',
              'aria-expanded': artifactsExpanded,
              onClick: () => setArtifactsExpanded(value => !value),
            }, artifactsExpanded ? '收起产物' : '还有 ' + String(moreCount) + ' 项')
            : null,
          artifactsExpanded && artifactTotal > artifacts.length
            ? h('span', { className: 'mw-envelope-artifacts-overflow' }, '等共 ' + String(artifactTotal) + ' 项')
            : null)
      }

      return h('span', {
        role: 'group',
        className: 'mw-envelope-block ' + (isReport ? 'is-report' : 'is-assignment')
          + (isFailed ? ' is-failed' : ''),
        'aria-label': title,
        'data-moss-envelope': isReport ? 'REPORT' : 'ASSIGNMENT',
      },
      h('span', { className: 'mw-envelope-sr-only', role: 'status', 'aria-live': 'polite' }, notice),
      notice !== ''
        ? h('span', { className: 'mw-envelope-notice', 'aria-hidden': 'true' }, notice)
        : null,
      head,
      metaLine,
      bodySection,
      artifactsSection)
    }

    /**
     * 运行中的会话集合：自身状态流/快照，加上仍在跑的子代理后代。
     * DSH 的 running 只覆盖具体 agent；父会话 turn 结束但子代理未结束时，
     * 父会话仍处于运行中，不能先显示成已结束。
     */
    function sessionRunningIds(statuses, sessions) {
      const byId = sessions?.byId ?? {}
      const running = new Set()
      for (const [sessionId, status] of statuses ?? []) {
        if (status?.running === true) running.add(sessionId)
      }
      for (const [sessionId, summary] of Object.entries(byId)) {
        if (summary?.running === true) running.add(sessionId)
      }
      // 只沿 DSH 子代理谱系回流：side 会话与普通 fork 也会带 parentId，但不是子代理。
      for (const sessionId of [...running]) {
        let row = byId[sessionId]
        const seen = new Set([sessionId])
        while (row?.origin === 'subagent' && typeof row.parentId === 'string'
            && !seen.has(row.parentId)) {
          seen.add(row.parentId)
          running.add(row.parentId)
          row = byId[row.parentId]
        }
      }
      return running
    }

    function codec(typeSymbol) {
      return {
        mode: 'strict',
        typeSymbol,
        create: () => ({ parse: value => value }),
      }
    }

    function method(methodName, parameterType) {
      return {
        id: `${PACKAGE}#mossWorkbench/${methodName}`,
        service: 'mossWorkbench',
        namespace: 'mossWorkbench',
        method: methodName,
        invocation: { kind: 'direct' },
        parameters: parameterType === undefined
          ? []
          : [{
            name: 'request',
            wire: 'request',
            source: 'json',
            codec: codec(`${PACKAGE}#${parameterType}`),
          }],
        result: codec(`${PACKAGE}#${methodName}Result`),
      }
    }

    const DESCRIPTORS = [
      method('getWorkbench'),
      method('getTask', 'GetTaskRequest'),
      method('createTask', 'CreateTaskRequest'),
      method('updateTask', 'UpdateTaskRequest'),
      method('linkTaskSession', 'LinkTaskSessionRequest'),
      method('discardTaskSession', 'DiscardTaskSessionRequest'),
      method('getSessionProject', 'GetSessionProjectRequest'),
      method('linkSessionBranch', 'LinkSessionBranchRequest'),
      method('resolveAttention', 'ResolveAttentionRequest'),
      method('getResultPack', 'GetResultPackRequest'),
      method('getPreferences'),
      method('savePreferences', 'SavePreferencesRequest'),
      method('getPromptDefaults'),
    ]

    const EMPTY = Object.freeze({
      loading: true,
      error: null,
      errors: {},
      mainSessionId: null,
      tasks: [],
      attention: [],
      selectedTaskId: null,
      expanded: [],
      seenDone: [],
      order: {},
      creatingTaskId: null,
      createError: null,
      internalActivity: 0,
    })

    function createStore() {
      let state = EMPTY
      const listeners = new Set()
      return {
        getSnapshot: () => state,
        subscribe(listener) {
          listeners.add(listener)
          return () => listeners.delete(listener)
        },
        update(patch) {
          state = { ...state, ...patch }
          for (const listener of listeners) listener()
        },
      }
    }

    function resultValue(result) {
      if (result !== null && typeof result === 'object' && result.ok === true) {
        return result.value
      }
      const message = result && typeof result === 'object' && result.error
        ? result.error.message ?? result.error.code
        : '请求失败'
      throw new Error(message)
    }

    function orderedTasks(tasks, needsTasks, sortBy) {
      return [...tasks].sort((a, b) => {
        const needs = Number(needsTasks.has(b.taskId)) - Number(needsTasks.has(a.taskId))
        if (needs !== 0) return needs
        if (sortBy === 'title') {
          return String(a.title ?? '').localeCompare(String(b.title ?? ''), 'zh-Hans-CN')
        }
        if (sortBy === 'updated') {
          return String(b.updatedAt ?? '').localeCompare(String(a.updatedAt ?? ''))
        }
        const created = String(a.createdAt ?? '').localeCompare(String(b.createdAt ?? ''))
        return created !== 0 ? created : String(a.taskId).localeCompare(String(b.taskId))
      })
    }

    function visibleTasks(tasks, archivedFilter) {
      if (archivedFilter === 'only') {
        return tasks.filter(task => task.archived === true)
      }
      if (archivedFilter === 'all') return tasks
      return tasks.filter(task => task.archived !== true)
    }

    function attentionSessionId(item) {
      return item?.refs?.sessionId ?? item?.sessionId
    }

    function attentionTaskId(item) {
      return item?.refs?.taskId ?? item?.taskId
    }

    function orderedSessions(sessions, needs, order, pinnedIds, archivedIds) {
      const rank = sessionId => {
        const value = order[sessionId]
        return value === undefined ? Number.MAX_SAFE_INTEGER : value
      }
      const isPinned = session => pinnedIds !== undefined && pinnedIds.has(session.sessionId)
      const isArchived = session => archivedIds !== undefined
        && archivedIds.has(session.sessionId)
      return [...sessions].sort((a, b) => {
        const archived = Number(isArchived(a)) - Number(isArchived(b))
        if (archived !== 0) return archived
        const pinned = Number(isPinned(b)) - Number(isPinned(a))
        if (pinned !== 0) return pinned
        const needsFirst = Number(needs.has(b.sessionId)) - Number(needs.has(a.sessionId))
        if (needsFirst !== 0) return needsFirst
        const stable = rank(a.sessionId) - rank(b.sessionId)
        if (stable !== 0) return stable
        return String(b.lastActiveAt ?? '').localeCompare(String(a.lastActiveAt ?? ''))
      })
    }

    function IconButton({ title, onClick, children, disabled }) {
      return h('button', {
        type: 'button',
        className: 'mw-icon-button',
        title,
        'aria-label': title,
        disabled: disabled === true,
        'aria-disabled': disabled === true ? 'true' : undefined,
        onClick: event => {
          event.stopPropagation()
          if (disabled === true) return
          onClick()
        },
      }, children)
    }

    /** 用户新建的会话在 DSH 自动命名前，标题只是任务目录名；显示成“新会话”。 */
    function sessionLabel(session, task, sessions) {
      if (session.subagentLabel) return session.subagentLabel
      const display = sessions.byId?.[session.sessionId]?.displayTitle
      if (!display || display === task.taskId) return '新会话'
      return display
    }

    function statusDotState({ needs, running, done }) {
      return needs ? 'warning' : running ? 'ongoing' : done ? 'done' : null
    }

    function statusDotElement(state) {
      if (state === null) return null
      const label = state === 'warning'
        ? '待处理' : state === 'ongoing' ? '进行中' : '本轮完成'
      return h('span', {
        className: `mw-status-dot is-${state}`,
        role: 'img',
        title: label,
        'aria-label': label,
      })
    }

    function statusDot({ needs, running, done, focused }) {
      if (focused) return null
      return statusDotElement(statusDotState({ needs, running, done }))
    }

    function activeStatusDot(state) {
      return statusDotElement(
        state === 'needs' ? 'warning' : state === 'running' ? 'ongoing' : 'done')
    }

    function localStatusLabel(status) {
      return status === 'OFFLINE' ? '离线' : status === 'UNAVAILABLE' ? '不可用' : '已连接'
    }

    function localStatusClass(status) {
      return status === 'OFFLINE' ? 'is-offline'
        : status === 'UNAVAILABLE' ? 'is-unavailable' : 'is-connected'
    }

    function localProjectKey(agentId, projectId) {
      return `${agentId}:${projectId}`
    }

    function localFormatTime(value) {
      if (typeof value !== 'string' || value === '') return ''
      const date = new Date(value)
      if (Number.isNaN(date.getTime())) return ''
      const pad = number => String(number).padStart(2, '0')
      return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
        + `${pad(date.getHours())}:${pad(date.getMinutes())}`
    }

    function localFormatClock(value) {
      if (typeof value !== 'string' || value === '') return ''
      const date = new Date(value)
      if (Number.isNaN(date.getTime())) return ''
      const pad = number => String(number).padStart(2, '0')
      const now = new Date()
      const sameDay = date.getFullYear() === now.getFullYear()
        && date.getMonth() === now.getMonth() && date.getDate() === now.getDate()
      return sameDay
        ? `${pad(date.getHours())}:${pad(date.getMinutes())}`
        : `${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
          + `${pad(date.getHours())}:${pad(date.getMinutes())}`
    }

    function localTurnStatusLabel(status) {
      switch (status) {
        case 'FINISHED': return '完成'
        case 'STOPPED': return '已停止'
        case 'FAILED': return '失败'
        case 'ABORTED': return '已中止'
        case 'INTERRUPTED': return '已中断'
        default: return ''
      }
    }

    function localTodoStateLabel(state) {
      switch (state) {
        case 'OPEN': return '待处理'
        case 'RESOLVED': return '已完成'
        case 'EXPIRED': return '已过期'
        case 'CANCELLED': return '已取消'
        default: return state || '待处理'
      }
    }

    function localEventView(event) {
      const payload = event?.payload && typeof event.payload === 'object' ? event.payload : {}
      const type = typeof event?.type === 'string' ? event.type : 'unknown'
      switch (type) {
        case 'message.appended':
          return { label: '消息', summary: typeof payload.text === 'string' ? payload.text : '' }
        case 'turn.started':
          return { label: '开始处理', summary: '' }
        case 'turn.ended': {
          const status = localTurnStatusLabel(payload.status)
          const text = typeof payload.finalText === 'string' ? payload.finalText : ''
          const summary = [status, text].filter(Boolean).join(' · ')
          return { label: '处理完成', summary }
        }
        case 'tool.called':
          return {
            label: '调用工具',
            summary: typeof payload.toolName === 'string' ? payload.toolName : '',
          }
        case 'tool.result': {
          const status = payload.status === 'COMPLETED' ? '完成'
            : payload.status === 'ERROR' ? '出错'
              : payload.status === 'UNKNOWN' ? '未知' : ''
          const name = typeof payload.toolName === 'string' ? payload.toolName : ''
          return { label: '工具结果', summary: [name, status].filter(Boolean).join(' · ') }
        }
        case 'artifact.created':
          return {
            label: '生成文件',
            summary: typeof payload.path === 'string' ? payload.path : '',
          }
        case 'session.created':
          return { label: '创建会话', summary: '' }
        case 'session.title.changed':
          return {
            label: '会话重命名',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'session.read':
          return { label: '已读更新', summary: '' }
        case 'session.ended':
          return { label: '会话结束', summary: '' }
        case 'session.disposed':
          return { label: '会话已释放', summary: '' }
        case 'todo.created':
          return {
            label: '新增待办',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'todo.resolved':
          return {
            label: '待办完成',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'todo.cancelled':
          return {
            label: '待办取消',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'todo.expired':
          return {
            label: '待办过期',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'approval.requested':
          return {
            label: '审批请求',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'approval.resolved':
          return {
            label: '审批处理',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        case 'approval.cancelled':
          return {
            label: '审批取消',
            summary: typeof payload.title === 'string' ? payload.title : '',
          }
        default:
          return { label: '事件', summary: '' }
      }
    }

    function mergeLocalProjectTree(serverTasks, localProjects) {
      const sortedLocal = [...localProjects].sort((a, b) => {
        const at = typeof a.updatedAt === 'string' ? a.updatedAt : ''
        const bt = typeof b.updatedAt === 'string' ? b.updatedAt : ''
        if (at !== '' && bt !== '' && at !== bt) return bt.localeCompare(at)
        if (at !== '' && bt === '') return -1
        if (at === '' && bt !== '') return 1
        const agent = String(a.agentId ?? '').localeCompare(String(b.agentId ?? ''))
        if (agent !== 0) return agent
        return String(a.projectId ?? '').localeCompare(String(b.projectId ?? ''))
      })
      const out = []
      const used = new Set()
      for (const task of serverTasks) {
        const serverTime = typeof task.updatedAt === 'string' ? task.updatedAt : ''
        for (const project of sortedLocal) {
          if (used.has(project)) continue
          const localTime = typeof project.updatedAt === 'string' ? project.updatedAt : ''
          if (localTime !== '' && (serverTime === '' || localTime.localeCompare(serverTime) > 0)) {
            out.push({ kind: 'local', project })
            used.add(project)
          }
        }
        out.push({ kind: 'server', task })
      }
      for (const project of sortedLocal) {
        if (!used.has(project)) out.push({ kind: 'local', project })
      }
      return out
    }

    async function localAgentRequest(path, signal) {
      const fetchFn = typeof window !== 'undefined' && window !== null
        && typeof window.fetch === 'function' ? window.fetch : null
      if (fetchFn === null) {
        const error = new Error('E_LOCAL_AGENT_UNAVAILABLE')
        error.code = 'E_LOCAL_AGENT_UNAVAILABLE'
        error.status = 0
        error.retryable = true
        throw error
      }
      let response
      try {
        response = await fetchFn(LOCAL_AGENT_API + path, {
          method: 'GET',
          credentials: 'same-origin',
          cache: 'no-store',
          headers: { Accept: 'application/json' },
          signal,
        })
      } catch (failure) {
        if (failure?.name === 'AbortError') throw failure
        const error = new Error('E_LOCAL_AGENT_UNAVAILABLE')
        error.code = 'E_LOCAL_AGENT_UNAVAILABLE'
        error.status = 0
        error.retryable = true
        throw error
      }
      let body = null
      try {
        body = await response.json()
      } catch {
        body = null
      }
      if (!response.ok) {
        const code = body?.error?.code
          || (response.status === 403 ? 'E_LOCAL_AGENT_FORBIDDEN'
            : response.status === 404 ? 'E_LOCAL_AGENT_NOT_FOUND'
              : 'E_LOCAL_AGENT_UNAVAILABLE')
        const error = new Error(code)
        error.code = code
        error.status = response.status
        error.retryable = body?.error?.retryable === true || response.status >= 500
        error.body = body
        throw error
      }
      return body
    }

    function localAgentStreamUrl(agentId, sessionId, sinceSeq) {
      const streamId = `session:${sessionId}`
      return `${LOCAL_AGENT_API}/agents/${encodeURIComponent(agentId)}`
        + `/streams/${encodeURIComponent(streamId)}/events`
        + `?sinceSeq=${Number.isFinite(sinceSeq) ? sinceSeq : 0}`
    }

    const EMPTY_LOCAL_SNAPSHOT = Object.freeze({
      phase: 'idle', enabled: true, error: null, agents: [], projects: [],
      selected: null, expanded: {}, sessionsByProject: {},
    })
    const EMPTY_LOCAL_STORE = Object.freeze({
      getSnapshot: () => EMPTY_LOCAL_SNAPSHOT,
      subscribe: () => () => {},
    })

    function createLocalAgentController(ctx) {
      let state = {
        phase: 'idle',
        enabled: true,
        error: null,
        agents: [],
        projects: [],
        selected: null,
        expanded: {},
        sessionsByProject: {},
      }
      const listeners = new Set()
      const sessionAborts = new Map()
      const sessionGenerations = new Map()
      let projectsRequest = 0
      let projectsAbort = null
      const emit = patch => {
        state = { ...state, ...patch }
        for (const listener of listeners) listener()
      }
      const store = {
        getSnapshot: () => state,
        subscribe(listener) {
          listeners.add(listener)
          return () => listeners.delete(listener)
        },
        update: patch => emit(patch),
      }

      function splitProjectKey(key) {
        const separator = key.indexOf(':')
        if (separator <= 0) return null
        return { agentId: key.slice(0, separator), projectId: key.slice(separator + 1) }
      }

      function dropSessionCache(keepKeys) {
        const keys = new Set([
          ...sessionAborts.keys(),
          ...sessionGenerations.keys(),
          ...Object.keys(store.getSnapshot().sessionsByProject ?? {}),
        ])
        for (const key of keys) {
          if (keepKeys !== null && keepKeys.has(key)) continue
          const controller = sessionAborts.get(key)
          sessionAborts.delete(key)
          if (controller !== undefined) controller.abort()
          sessionGenerations.set(key, (sessionGenerations.get(key) ?? 0) + 1)
        }
      }

      function projectStillListed(key) {
        const snapshot = store.getSnapshot()
        if (snapshot.phase !== 'ready') return true
        return (Array.isArray(snapshot.projects) ? snapshot.projects : [])
          .some(project => localProjectKey(project.agentId, project.projectId) === key)
      }

      async function refreshProjects() {
        const request = ++projectsRequest
        projectsAbort?.abort()
        projectsAbort = new AbortController()
        const current = store.getSnapshot()
        if (current.phase !== 'ready') emit({ phase: 'loading', error: null })
        try {
          const data = await localAgentRequest('/projects', projectsAbort.signal)
          if (request !== projectsRequest) return
          const enabled = data?.enabled !== false
          const agents = enabled && Array.isArray(data?.agents) ? data.agents : []
          const projects = enabled && Array.isArray(data?.projects) ? data.projects : []
          const projectKeys = new Set(projects.map(project =>
            localProjectKey(project.agentId, project.projectId)))
          const latest = store.getSnapshot()
          const expanded = {}
          for (const key of Object.keys(latest.expanded ?? {})) {
            if (projectKeys.has(key)) expanded[key] = true
          }
          const sessionsByProject = {}
          for (const [key, value] of Object.entries(latest.sessionsByProject ?? {})) {
            if (projectKeys.has(key)) sessionsByProject[key] = value
          }
          // 离线/被移除项目的在途会话请求也一并取消，避免迟到响应写回旧数据。
          dropSessionCache(projectKeys)
          emit({
            phase: 'ready',
            enabled,
            error: null,
            agents,
            projects,
            expanded,
            sessionsByProject,
          })
          // 每次刷新都清掉离线/已移除项目的旧会话缓存，并对仍展开的项目重新读取，
          // 保证严格 read-through：服务端不缓存，浏览器也不复用离线上线前的旧列表。
          for (const key of Object.keys(expanded)) {
            const parsed = splitProjectKey(key)
            if (parsed !== null) {
              void loadSessions(parsed.agentId, parsed.projectId)
            }
          }
        } catch (error) {
          if (error?.name === 'AbortError' || request !== projectsRequest) return
          dropSessionCache(new Set())
          emit({
            phase: 'error',
            error: error?.code || 'E_LOCAL_AGENT_UNAVAILABLE',
            agents: [],
            projects: [],
            expanded: {},
            sessionsByProject: {},
          })
        }
      }

      async function loadSessions(agentId, projectId) {
        const key = localProjectKey(agentId, projectId)
        const generation = (sessionGenerations.get(key) ?? 0) + 1
        sessionGenerations.set(key, generation)
        sessionAborts.get(key)?.abort()
        const controller = new AbortController()
        sessionAborts.set(key, controller)
        const previous = store.getSnapshot().sessionsByProject[key]
        emit({
          sessionsByProject: {
            ...store.getSnapshot().sessionsByProject,
            [key]: {
              phase: previous?.items?.length > 0 ? 'ready' : 'loading',
              items: previous?.items ?? [],
              nextCursor: previous?.nextCursor ?? null,
              error: null,
            },
          },
        })
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(agentId)}/projects/${encodeURIComponent(projectId)}`
              + '/sessions?limit=20',
            controller.signal)
          if (generation !== sessionGenerations.get(key) || !projectStillListed(key)) return
          emit({
            sessionsByProject: {
              ...store.getSnapshot().sessionsByProject,
              [key]: {
                phase: 'ready',
                items: Array.isArray(data?.items) ? data.items : [],
                nextCursor: data?.nextCursor ?? null,
                error: null,
              },
            },
          })
        } catch (error) {
          if (error?.name === 'AbortError' || generation !== sessionGenerations.get(key)
              || !projectStillListed(key)) return
          emit({
            sessionsByProject: {
              ...store.getSnapshot().sessionsByProject,
              [key]: {
                phase: 'error',
                items: [],
                nextCursor: null,
                error: error?.code || 'E_LOCAL_AGENT_UNAVAILABLE',
              },
            },
          })
        }
      }

      const actions = {
        refreshProjects,
        retryProjects: () => refreshProjects(),
        retrySessions: (agentId, projectId) => loadSessions(agentId, projectId),
        loadSessions,
        clearSelection() {
          if (store.getSnapshot().selected !== null) emit({ selected: null })
        },
        selectLocalProject(agentId, projectId) {
          const current = store.getSnapshot()
          const key = localProjectKey(agentId, projectId)
          const same = current.selected?.kind === 'project'
            && current.selected.agentId === agentId
            && current.selected.projectId === projectId
          const wasExpanded = current.expanded[key] === true
          const expanded = { ...current.expanded }
          if (same && wasExpanded) expanded[key] = false
          else expanded[key] = true
          emit({
            selected: { kind: 'project', agentId, projectId },
            expanded,
          })
          ctx.layout.selectPanel(LOCAL_PROJECT_PANEL)
          if (expanded[key]) {
            void loadSessions(agentId, projectId)
          }
        },
        showLocalProject(agentId, projectId) {
          const key = localProjectKey(agentId, projectId)
          const current = store.getSnapshot()
          const expanded = { ...current.expanded, [key]: true }
          emit({ selected: { kind: 'project', agentId, projectId }, expanded })
          ctx.layout.selectPanel(LOCAL_PROJECT_PANEL)
          if (expanded[key]) {
            void loadSessions(agentId, projectId)
          }
        },
        selectLocalSession(agentId, projectId, sessionId) {
          const key = localProjectKey(agentId, projectId)
          const current = store.getSnapshot()
          const expanded = { ...current.expanded, [key]: true }
          emit({
            selected: { kind: 'session', agentId, projectId, sessionId },
            expanded,
          })
          ctx.layout.selectPanel(LOCAL_SESSION_PANEL)
          if (current.sessionsByProject[key] === undefined) {
            void loadSessions(agentId, projectId)
          }
        },
        selectOfflinePlaceholder(agentId) {
          emit({ selected: { kind: 'offline', agentId } })
          ctx.layout.selectPanel(LOCAL_PROJECT_PANEL)
        },
      }

      function start() {
        if (typeof window === 'undefined' || typeof window.fetch !== 'function') {
          return () => {}
        }
        void refreshProjects()
        const timer = setInterval(() => { void refreshProjects() }, 30000)
        const onFocus = () => { void refreshProjects() }
        const onVisibility = () => {
          if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
            void refreshProjects()
          }
        }
        window.addEventListener?.('focus', onFocus)
        if (typeof document !== 'undefined') {
          document.addEventListener?.('visibilitychange', onVisibility)
        }
        return () => {
          clearInterval(timer)
          window.removeEventListener?.('focus', onFocus)
          if (typeof document !== 'undefined') {
            document.removeEventListener?.('visibilitychange', onVisibility)
          }
          projectsAbort?.abort()
          for (const controller of sessionAborts.values()) controller.abort()
        }
      }

      return { store, actions, api: localAgentRequest, start }
    }

    function LocalDeviceIcon({ status, size = 16 }) {
      const offline = status === 'OFFLINE'
      return h('svg', {
        viewBox: '0 0 16 16',
        width: size,
        height: size,
        fill: 'none',
        'aria-hidden': 'true',
        className: `mw-local-device-icon ${localStatusClass(status)}`,
      }, [
        h('rect', {
          key: 'screen',
          x: 2.2, y: 2.8, width: 11.6, height: 7.8, rx: 1.2,
          stroke: 'currentColor', 'stroke-width': 1.2,
        }),
        h('path', {
          key: 'base',
          d: 'M1.2 12.8h13.6',
          stroke: 'currentColor', 'stroke-width': 1.2, 'stroke-linecap': 'round',
        }),
        offline
          ? h('path', {
            key: 'slash',
            d: 'M3.2 13.6L12.8 2.4',
            stroke: 'currentColor', 'stroke-width': 1.4, 'stroke-linecap': 'round',
          })
          : null,
        status === 'UNAVAILABLE'
          ? h('path', {
            key: 'question',
            d: 'M6.6 6.2c0-.9.7-1.4 1.4-1.4.8 0 1.4.5 1.4 1.2 0 .6-.4.9-.8 1.2-.3.2-.5.4-.5.8M7.9 9.7h.1',
            stroke: 'currentColor', 'stroke-width': 1.2, 'stroke-linecap': 'round',
          })
          : null,
      ])
    }

    function localAgentStatusDot(status) {
      return h('span', {
        className: `mw-local-status-dot ${localStatusClass(status)}`,
        'aria-hidden': 'true',
      })
    }

    function WorkbenchSidebar(props) {
      const { workbench, actions } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const localAgent = props.localAgent
      const localStore = localAgent?.store ?? EMPTY_LOCAL_STORE
      const local = useSyncExternalStore(localStore.subscribe, localStore.getSnapshot)
      const localActions = localAgent?.actions
      const sessions = props.useSessions(state => state)
      const statuses = props.useSessionStatus(state => state)
      const runningSessions = useMemo(
        () => sessionRunningIds(statuses, sessions), [statuses, sessions])
      const runningSessionsRef = useRef(runningSessions)
      runningSessionsRef.current = runningSessions
      const panelInfo = props.usePanelInfo(info => info)
      const [creating, setCreating] = useState(false)
      const [searching, setSearching] = useState(false)
      const [query, setQuery] = useState('')
      const [contentHits, setContentHits] = useState([])
      const [contentLoading, setContentLoading] = useState(false)
      const [sortBy, setSortBy] = useState('created')
      const [groupBy, setGroupBy] = useState('task')
      const [archivedFilter, setArchivedFilter] = useState('default')
      const [sessionArchived, setSessionArchived] = useState('hide')
      const [view, setView] = useState('all')
      const [optionsOpen, setOptionsOpen] = useState(false)
      const [rowMenuTaskId, setRowMenuTaskId] = useState(null)
      const [archiveDialog, setArchiveDialog] = useState(null)
      const [archiveBusy, setArchiveBusy] = useState(false)
      const searchRef = useRef(null)
      const searchInputRef = useRef(null)

      // 对齐原生 DSH：点空白处先失焦；只有输入为空时才收起搜索。
      useEffect(() => {
        if (!searching) return undefined
        function onPointerDown(event) {
          if (searchRef.current !== null && searchRef.current.contains(event.target)) return
          searchInputRef.current?.blur()
          if (query.trim() === '') collapseSearch()
        }
        document.addEventListener('mousedown', onPointerDown, true)
        return () => document.removeEventListener('mousedown', onPointerDown, true)
      }, [searching, query])

      useEffect(() => {
        if (searching) searchInputRef.current?.focus()
      }, [searching])

      // 标题由左栏本地匹配；正文交给 DSH 的 Session 内容检索，250ms 防抖。
      useEffect(() => {
        const text = query.trim()
        if (!searching || text === '' || typeof props.searchSessions !== 'function') {
          setContentHits([])
          setContentLoading(false)
          return undefined
        }
        const controller = new AbortController()
        const timer = setTimeout(() => {
          setContentLoading(true)
          void Promise.resolve(props.searchSessions(text, controller.signal))
            .then(result => {
              if (controller.signal.aborted) return
              setContentHits(result?.ok === true && Array.isArray(result.value?.items)
                ? result.value.items
                : [])
            })
            .catch(() => {
              if (!controller.signal.aborted) setContentHits([])
            })
            .finally(() => {
              if (!controller.signal.aborted) setContentLoading(false)
            })
        }, 250)
        return () => {
          clearTimeout(timer)
          controller.abort()
        }
      }, [searching, query])

      const focusedSession = useMemo(() => {
        if (panelInfo !== null && panelInfo.activePanelId !== null) return null
        const rows = Object.values(sessions.byId ?? {})
        const focused = rows.find(row => (row.retainedBy?.mainView ?? 0) > 0)
        return focused === undefined ? null : focused.id
      }, [sessions, panelInfo])

      // 置顶 / 归档是 DSH 原生会话状态；自绘侧栏必须消费它们，否则右键点了没变化。
      // 单测环境没有全局 hook 时退化为空快照，保持 hook 调用顺序稳定。
      const useWorkspaces = props.useWorkspaces ?? (selector => selector({}))
      const workspaces = useWorkspaces(state => state)
      const pinnedSessionIds = useMemo(
        () => new Set(workspaces?.pinnedSessionIds ?? []), [workspaces])
      const archivedSessionIds = useMemo(
        () => new Set(workspaces?.archivedSessionIds ?? []), [workspaces])
      const sessionVisible = session => sessionArchived === 'show'
        || !archivedSessionIds.has(session.sessionId)

      // DSH 内容索引不知道 Moss 的归属与归档状态；只展示主会话 / 项目会话。
      const visibleContentHits = useMemo(() => contentHits.filter(item => {
        if (sessionArchived !== 'show' && archivedSessionIds.has(item.sessionId)) return false
        if (item.sessionId === snapshot.mainSessionId) return true
        return snapshot.tasks.some(task =>
          (task.sessions ?? []).some(session => session.sessionId === item.sessionId))
      }), [contentHits, archivedSessionIds, sessionArchived,
        snapshot.mainSessionId, snapshot.tasks])

      // 打开根地址 / 新标签页时，DSH 会恢复上次选中的会话；Moss 的默认页永远是主会话。
      // 首次加载只导航一次：通知深链优先；否则空白 root 先归档，项目会话直接回主会话。
      const initialNavDone = useRef(false)
      const pendingOpenSession = useRef(undefined)
      const sessionsRef = useRef(sessions)
      sessionsRef.current = sessions
      if (pendingOpenSession.current === undefined) {
        pendingOpenSession.current = readOpenSessionParam()
      }
      useEffect(() => {
        if (initialNavDone.current || snapshot.loading) return
        const mainId = snapshot.mainSessionId
        if (mainId === null || sessions.byId?.[mainId] === undefined) return
        if (sessions.phase !== 'ready') return
        if (snapshot.internalActivity > 0) return
        if (panelInfo !== null && panelInfo.activePanelId !== null) return
        // 等 DSH restoreSelection 落定后再判定，避免先回主会话又被恢复的项目会话覆盖。
        const timer = setTimeout(() => {
          if (initialNavDone.current) return
          const current = workbench.getSnapshot()
          if (current.loading || current.internalActivity > 0) return
          const target = pendingOpenSession.current
          if (target !== null) {
            const targetTask = target === current.mainSessionId
              ? undefined
              : current.tasks.find(task =>
                (task.sessions ?? []).some(session => session.sessionId === target))
            if (target !== current.mainSessionId
                && (current.errors?.tasks === true
                    || (targetTask !== undefined && targetTask.detailError === true)
                    || (targetTask === undefined
                        && current.tasks.some(task => task.detailError === true)))) {
              // 任务列表暂时读取失败时先继续等待，避免把可用项目会话误判为不可用。
              return
            }
            initialNavDone.current = true
            pendingOpenSession.current = null
            clearOpenSessionParam()
            const targetTaskVisible = targetTask !== undefined
              && targetTask.archived !== true
            if (target === current.mainSessionId) {
              actions.openMain()
            } else if (sessions.byId?.[target] !== undefined
                && !archivedSessionIds.has(target)
                && targetTaskVisible) {
              actions.openSession(target)
            } else {
              actions.openMain()
              actions.notify?.('目标会话不可用，已打开主会话。')
            }
            return
          }
          const focused = typeof props.focusedSessionId === 'function'
            ? props.focusedSessionId() : focusedSession
          const row = sessions.byId?.[focused]
          const inProject = current.tasks.some(task =>
            (task.sessions ?? []).some(session => session.sessionId === focused))
          const uncertain = current.errors?.tasks === true
            || current.tasks.some(task => task.detailError === true)
          initialNavDone.current = true
          if (focused !== null && focused !== current.mainSessionId
              && row?.blank === true && !inProject && !uncertain) {
            void actions.archiveSession(focused)
              .catch(() => { /* 归档失败也回主会话，不能让空白 root 留在前台 */ })
              .finally(() => actions.openMain())
            return
          }
          if (focused !== current.mainSessionId) actions.openMain()
        }, 60)
        return () => clearTimeout(timer)
      }, [snapshot.loading, snapshot.mainSessionId, snapshot.internalActivity,
        snapshot.tasks, snapshot.errors, sessions, panelInfo, focusedSession,
        archivedSessionIds])

      // 深链等待会话目录就绪最多 15s；超时清理参数并回退主会话提示。
      useEffect(() => {
        if (pendingOpenSession.current === null) return undefined
        const timer = setTimeout(() => {
          if (initialNavDone.current) return
          initialNavDone.current = true
          pendingOpenSession.current = null
          clearOpenSessionParam()
          const current = workbench.getSnapshot()
          const liveSessions = sessionsRef.current
          if (current.mainSessionId !== null
              && liveSessions?.byId?.[current.mainSessionId] !== undefined) {
            actions.openMain()
          }
          actions.notify?.('目标会话不可用，已打开主会话。')
        }, 15000)
        return () => clearTimeout(timer)
      }, [])

      // 归档当前会话后 DSH 会停在“选择工作区”；Moss 的默认页永远是主会话。
      // 仅在没有打开任何面板、不在新建 / 分支期间、且首次导航完成后补一次导航。
      useEffect(() => {
        if (!initialNavDone.current) return
        if (pendingOpenSession.current !== null) return
        if (snapshot.loading || snapshot.mainSessionId === null) return
        // DSH catalog 还没加载完时 retain 会抛 unknown session，进而打崩整个 slot。
        if (sessions.byId?.[snapshot.mainSessionId] === undefined) return
        if (snapshot.internalActivity > 0) return
        if (panelInfo !== null && panelInfo.activePanelId !== null) return
        if (focusedSession !== null) return
        actions.openMain()
      }, [snapshot.loading, snapshot.mainSessionId, snapshot.internalActivity,
        focusedSession, panelInfo, sessions])

      // 主会话没有分支入口：隐藏原生“在新对话中分支”，面板打开时也不显示。
      useEffect(() => {
        if (typeof document === 'undefined') return undefined
        const root = document.documentElement
        const onMain = focusedSession !== null
          && focusedSession === snapshot.mainSessionId
        if (onMain) root.setAttribute('data-moss-no-branch', '')
        else root.removeAttribute('data-moss-no-branch')
        return () => root.removeAttribute('data-moss-no-branch')
      }, [focusedSession, snapshot.mainSessionId])

      // 新的一轮开始运行后，上一轮的“已读”就不再适用；完成后应重新亮绿点。
      useEffect(() => {
        actions.clearSeen([...runningSessions])
      }, [runningSessions])

      // 橙色提醒有两个来源：Moss 的待处理项，以及 DSH 原生的待审批/提问。
      const needsSessions = useMemo(() => {
        const set = new Set()
        for (const item of snapshot.attention) {
          const sessionId = attentionSessionId(item)
          if (sessionId) set.add(sessionId)
        }
        for (const [sessionId, status] of statuses) {
          if (status?.pendingInteraction !== undefined) set.add(sessionId)
        }
        return set
      }, [snapshot.attention, statuses])

      const needsTasks = useMemo(() => {
        const set = new Set()
        for (const item of snapshot.attention) {
          const taskId = attentionTaskId(item)
          if (taskId) set.add(taskId)
        }
        for (const task of snapshot.tasks) {
          if ((task.sessions ?? []).some(session => needsSessions.has(session.sessionId))) {
            set.add(task.taskId)
          }
        }
        return set
      }, [snapshot.attention, snapshot.tasks, needsSessions])

      const shownTasks = useMemo(
        () => visibleTasks(snapshot.tasks, archivedFilter),
        [snapshot.tasks, archivedFilter])
      const tasks = useMemo(
        () => orderedTasks(shownTasks, needsTasks, sortBy),
        [shownTasks, needsTasks, sortBy])

      const seenDone = useMemo(() => new Set(snapshot.seenDone), [snapshot.seenDone])

      // 活跃视图：完全从既有状态派生（needs > running > done），不新增后端字段。
      // 排除规则与项目树一致：遵循项目归档筛选与 sessionVisible。
      const activeEntries = useMemo(() => {
        const entries = []
        for (const task of shownTasks) {
          for (const session of task.sessions ?? []) {
            if (sessionArchived !== 'show'
                && archivedSessionIds.has(session.sessionId)) continue
            const sessionId = session.sessionId
            const status = statuses.get(sessionId)
            let state = null
            if (needsSessions.has(sessionId)) state = 'needs'
            else if (runningSessions.has(sessionId)) state = 'running'
            else if (status?.completionUnread === true && !seenDone.has(sessionId)) state = 'done'
            if (state === null) continue
            entries.push({ task, session, state })
          }
        }
        const rank = { needs: 0, running: 1, done: 2 }
        entries.sort((a, b) => {
          const order = rank[a.state] - rank[b.state]
          if (order !== 0) return order
          const active = String(b.session.lastActiveAt ?? '')
            .localeCompare(String(a.session.lastActiveAt ?? ''))
          if (active !== 0) return active
          return String(a.session.sessionId).localeCompare(String(b.session.sessionId))
        })
        return entries
      }, [shownTasks, sessionArchived, archivedSessionIds, statuses,
        needsSessions, seenDone, runningSessions])

      const activeAvailable = activeEntries.length > 0 && !snapshot.loading
        && !snapshot.error && !snapshot.errors?.tasks
      const effectiveView = view === 'active' && activeAvailable ? 'active' : 'all'

      const localEnabled = local.enabled !== false
      const localAgents = localEnabled && Array.isArray(local.agents) ? local.agents : []
      const localProjects = localEnabled && Array.isArray(local.projects) ? local.projects : []
      const localPlaceholders = localAgents.filter(agent => agent.status !== 'CONNECTED')
      const showLocalRows = localEnabled && archivedFilter === 'default'
        && effectiveView !== 'active' && groupBy !== 'flat' && !searching
      const localProjectEntries = showLocalRows ? localProjects : []

      useEffect(() => {
        if (view === 'active' && activeEntries.length === 0) setView('all')
      }, [view, activeEntries.length])

      // 蓝/绿不重排：会话首次出现时固定顺序，“需要处理”只在置顶区临时前移。
      useEffect(() => {
        const ids = []
        for (const task of snapshot.tasks) {
          for (const session of task.sessions ?? []) ids.push(session.sessionId)
        }
        actions.rememberSessions(ids)
      }, [snapshot.tasks])

      async function handleCreateTask(input) {
        const created = await actions.createTask(input)
        if (created !== undefined && created !== null && created.taskId !== undefined) {
          actions.selectTask(created.taskId)
        }
      }

      function closeSearch() {
        setSearching(false)
        setQuery('')
        setContentHits([])
      }

      function renderDot(sessionId) {
        const status = statuses.get(sessionId)
        return statusDot({
          needs: needsSessions.has(sessionId),
          running: runningSessions.has(sessionId),
          done: status?.completionUnread === true && !seenDone.has(sessionId),
          focused: focusedSession === sessionId,
        })
      }

      // 项目会话行使用 DSH 原生会话右键菜单（置顶 / 重命名 / 已读 / 分支 / 归档）。
      // 主会话是自绘入口按钮，不挂菜单。
      function openSessionMenuAt(session, task, point) {
        const menus = props.contextMenus
        if (menus === undefined || typeof menus.open !== 'function') return
        // DSH 自动命名前 displayTitle 可能就是 Task id；与左栏一致地回退到「新会话」。
        const rawTitle = sessions.byId?.[session.sessionId]?.displayTitle
        const displayTitle = typeof rawTitle === 'string' && rawTitle !== ''
            && rawTitle !== task?.taskId
          ? rawTitle
          : (task === null ? '新会话' : sessionLabel(session, task, sessions))
        menus.open(
          { kind: 'session', value: { sessionId: session.sessionId, displayTitle } },
          point)
      }

      function openSessionMenu(event, session, task) {
        if (props.contextMenus === undefined) return
        event.preventDefault()
        event.stopPropagation()
        openSessionMenuAt(session, task, { x: event.clientX, y: event.clientY })
      }

      function menuHandler(session, task) {
        return event => openSessionMenu(event, session, task)
      }

      function menuKeyHandler(session, task) {
        return event => {
          if (event.key !== 'ContextMenu'
              && !(event.key === 'F10' && event.shiftKey)) return
          if (props.contextMenus === undefined) return
          event.preventDefault()
          event.stopPropagation()
          const rect = event.currentTarget.getBoundingClientRect()
          openSessionMenuAt(session, task, { x: rect.left, y: rect.bottom })
        }
      }

      // DSH 原生也不允许直接打开归档会话；这里保留右键取消归档，点击给提示。
      function openSessionRow(session) {
        if (archivedSessionIds.has(session.sessionId)) {
          props.contextMenus?.notify?.('已归档会话，请先从右键菜单取消归档')
          return
        }
        actions.openSession(session.sessionId)
      }

      const rows = []

      const hasNeeds = activeEntries.some(entry => entry.state === 'needs')
      const viewToggle = activeAvailable
        ? h('div', { key: 'view-toggle', className: 'mw-view-toggle' }, [
          h('div', {
            key: 'tabs',
            className: 'mw-segmented',
            role: 'tablist',
            'aria-label': '会话视图',
          }, [
            h('button', {
              key: 'all',
              type: 'button',
              role: 'tab',
              'aria-selected': effectiveView === 'all' ? 'true' : 'false',
              className: effectiveView === 'all' ? 'is-active' : undefined,
              onClick: () => setView('all'),
            }, '全部'),
            h('button', {
              key: 'active',
              type: 'button',
              role: 'tab',
              'aria-selected': effectiveView === 'active' ? 'true' : 'false',
              'aria-label': `活跃会话 ${activeEntries.length}`,
              className: effectiveView === 'active' ? 'is-active' : undefined,
              onClick: () => setView('active'),
            }, [
              '活跃 ',
              h('span', {
                key: 'count',
                className: `mw-count${hasNeeds ? ' has-warn' : ''}`,
              }, String(activeEntries.length)),
            ]),
          ]),
        ])
        : null

      // 对齐原生 DSH 工作区搜索：放大镜在标题行内展开输入框，
      // 标题和右侧操作按钮让位；Esc / 清除按钮收起。
      rows.push(h('div', { key: 'tasks-head', className: 'mw-group-head' }, [
        h('span', {
          key: 'label',
          className: `mw-section-label${searching ? ' mw-section-label-hidden' : ''}`,
        }, '项目'),
        h('div', {
          key: 'search',
          ref: searchRef,
          className: `mw-search-box${searching ? ' expanded' : ''}`,
          onClick: () => {
            setCreating(false)
            setOptionsOpen(false)
            if (!searching) setSearching(true)
            searchInputRef.current?.focus()
          },
        }, [
          h('button', {
            key: 'toggle',
            type: 'button',
            className: 'mw-search-button',
            'aria-label': '搜索',
            'aria-expanded': searching ? 'true' : 'false',
            onClick: event => {
              event.stopPropagation()
              setCreating(false)
              setOptionsOpen(false)
              if (searching) closeSearch()
              else setSearching(true)
            },
          }, h(IconSearchOutlineRegular, { size: searching ? 11 : 14 })),
          searching
            ? h('input', {
              key: 'input',
              ref: searchInputRef,
              className: 'mw-search-input',
              value: query,
              placeholder: '搜索项目或会话',
              onChange: event => setQuery(event.target.value),
              onKeyDown: event => {
                if (event.key === 'Escape') {
                  setQuery('')
                  closeSearch()
                }
              },
            })
            : null,
          searching
            ? h('button', {
              key: 'clear',
              type: 'button',
              className: 'mw-search-clear',
              'aria-label': '清除搜索',
              onClick: event => {
                event.stopPropagation()
                setQuery('')
                closeSearch()
              },
            }, h(IconCloseFillRegular, { size: 12 }))
            : null,
        ]),
        searching
          ? null
          : h(Menu, {
            key: 'options',
            open: optionsOpen,
            anchor: h('button', {
              type: 'button',
              className: 'mw-icon-button',
              'aria-label': '视图选项',
              onClick: () => setOptionsOpen(value => !value),
            }, h(IconSlidersTwoOutlineRegular, { size: 14 })),
            items: [
              { type: 'label', id: 'group-label', text: '分组方式' },
              {
                id: 'task',
                label: '按项目',
                icon: h(IconChecklistOutlineRegular, { size: 16 }),
              },
              {
                id: 'flat',
                label: '单列表',
                icon: h(IconFlatListOutlineRegular, { size: 16 }),
              },
              { type: 'separator', id: 'sep-group' },
              { type: 'label', id: 'sort-label', text: '排序方式' },
              {
                id: 'created',
                label: '创建顺序',
                icon: h(IconChecklistOutlineRegular, { size: 16 }),
              },
              {
                id: 'updated',
                label: '最近更新',
                icon: h(IconClockOutlineRegular, { size: 16 }),
              },
              {
                id: 'title',
                label: '名称',
                icon: h(IconListPenOutlineRegular, { size: 16 }),
              },
              { type: 'separator', id: 'sep-sort' },
              { type: 'label', id: 'filter-label', text: '筛选项目' },
              {
                id: 'default',
                label: '隐藏已归档',
                icon: h(IconArchiveOffOutlineRegular, { size: 16 }),
              },
              {
                id: 'all',
                label: '全部项目',
                icon: h(IconArchiveOutlineRegular, { size: 16 }),
              },
              {
                id: 'only',
                label: '仅显示已归档',
                icon: h(IconArchiveCheckOutlineRegular, { size: 16 }),
              },
              { type: 'separator', id: 'sep-session' },
              { type: 'label', id: 'session-filter-label', text: '会话' },
              {
                id: 'session-archived',
                label: '显示已归档会话',
                icon: h(IconArchiveOutlineRegular, { size: 16 }),
              },
            ],
            selectedIds: [
              groupBy, sortBy, archivedFilter,
              sessionArchived === 'show' ? 'session-archived' : '',
            ],
            onSelect: id => {
              if (id === 'task' || id === 'flat') setGroupBy(id)
              else if (id === 'created' || id === 'updated' || id === 'title') setSortBy(id)
              else if (id === 'session-archived') {
                setSessionArchived(value => value === 'show' ? 'hide' : 'show')
              } else setArchivedFilter(id)
              setOptionsOpen(false)
            },
            onClose: () => setOptionsOpen(false),
            align: 'end',
            side: 'bottom',
            portal: true,
          }),
        searching
          ? null
          : h(IconButton, {
            key: 'add',
            title: '新建项目',
            onClick: () => {
              closeSearch()
              setOptionsOpen(false)
              setCreating(true)
            },
          }, h(IconProjectAddOutlineRegular, { size: 14 })),
      ]))
      if (viewToggle !== null) rows.push(viewToggle)

      if (searching && query.trim() !== '') {
        if (snapshot.error || snapshot.errors?.tasks) {
          rows.push(h('div', { key: 'search-task-error', className: 'mw-hint mw-error' }, [
            h('span', { key: 'text' }, '无法加载项目。你的登录仍然有效。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button',
              onClick: () => actions.refresh(),
            }, '重试'),
          ]))
        } else if (snapshot.errors?.main) {
          rows.push(h('div', { key: 'search-main-error', className: 'mw-hint mw-error' }, [
            h('span', { key: 'text' }, '无法加载主会话。你的登录仍然有效。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button',
              onClick: () => actions.refresh(),
            }, '重试'),
          ]))
        }
        const searchText = query.trim().toLowerCase()
        const taskHits = shownTasks.filter(task =>
          task.title.toLowerCase().includes(searchText)
          || (task.description ?? task.descriptionPreview ?? '')
            .toLowerCase().includes(searchText))
        const sessionHits = []
        if (searchText !== '') {
          const mainTitle = '主会话'
          const displayTitle = sessions.byId?.[snapshot.mainSessionId]?.displayTitle
          if (mainTitle.includes(searchText)
              || (typeof displayTitle === 'string'
                && displayTitle.toLowerCase().includes(searchText))) {
            sessionHits.push({ main: true, label: mainTitle })
          }
          for (const task of shownTasks) {
            for (const session of task.sessions ?? []) {
              if (!sessionVisible(session)) continue
              const label = sessionLabel(session, task, sessions)
              if (label.toLowerCase().includes(searchText)) {
                sessionHits.push({ task, session, label })
              }
            }
          }
        }
        function contentLabel(sessionId) {
          if (sessionId === snapshot.mainSessionId) return '主会话'
          // 内容命中按未过滤的项目找会话，避免归档项目 / 筛选状态丢失项目名。
          for (const task of snapshot.tasks) {
            for (const session of task.sessions ?? []) {
              if (session.sessionId === sessionId) {
                return `${task.title} · ${sessionLabel(session, task, sessions)}`
              }
            }
          }
          return sessions.byId?.[sessionId]?.displayTitle ?? '会话'
        }
        function hit(key, title, subtitle, onClick) {
          return h('button', {
            key,
            type: 'button',
            className: 'mw-row mw-search-hit',
            onClick,
          }, [
            h('span', { key: 'title', className: 'mw-search-hit-title' }, title),
            subtitle === null || subtitle === undefined
              ? null
              : h('span', { key: 'sub', className: 'mw-search-hit-sub' }, subtitle),
          ])
        }

        if (taskHits.length > 0) {
          rows.push(h('div', { key: 'h-task', className: 'mw-group-head' },
            h('span', null, '项目')))
          for (const task of taskHits) {
            rows.push(hit(`hit-task-${task.taskId}`, task.title, task.descriptionPreview, () => {
              closeSearch()
              actions.selectTask(task.taskId)
            }))
          }
        }
        if (sessionHits.length > 0) {
          rows.push(h('div', { key: 'h-session', className: 'mw-group-head' },
            h('span', null, '会话')))
          for (const match of sessionHits) {
            if (match.main) {
              rows.push(hit('hit-main', '主会话', null, () => {
                closeSearch()
                actions.openMain()
              }))
            } else {
              rows.push(hit(
                `hit-session-${match.session.sessionId}`,
                match.label,
                match.task.title,
                () => {
                  closeSearch()
                  actions.openSession(match.session.sessionId)
                }))
            }
          }
        }
        if (visibleContentHits.length > 0) {
          rows.push(h('div', { key: 'h-content', className: 'mw-group-head' },
            h('span', null, '会话内容')))
          for (const item of visibleContentHits) {
            rows.push(hit(
              `hit-content-${item.sessionId}`,
              item.snippet,
              contentLabel(item.sessionId),
              () => {
                closeSearch()
                if (item.sessionId === snapshot.mainSessionId) actions.openMain()
                else actions.openSession(item.sessionId)
              }))
          }
        }
        if (contentLoading) {
          rows.push(h('div', { key: 'search-loading', className: 'mw-hint' }, '正在搜索会话内容…'))
        }
        if (taskHits.length === 0 && sessionHits.length === 0
            && visibleContentHits.length === 0 && !contentLoading
            && !snapshot.error && !snapshot.errors?.tasks && !snapshot.errors?.main) {
          rows.push(h('div', { key: 'search-empty', className: 'mw-hint' }, '没有匹配。'))
        }
        rows.push(h(TaskCreateDialog, {
          key: 'create-dialog',
          open: creating,
          onClose: () => setCreating(false),
          onCreate: handleCreateTask,
        }))
        return h('div', { className: 'mw-sidebar' }, rows)
      }

      if (snapshot.loading) {
        rows.push(h('div', { key: 'loading', className: 'mw-hint' }, '正在读取项目…'))
      } else if (snapshot.error || snapshot.errors?.tasks) {
        rows.push(h('div', { key: 'error', className: 'mw-hint mw-error' }, [
          h('span', { key: 'text' }, '无法加载项目。你的登录仍然有效。'),
          h('button', {
            key: 'retry',
            type: 'button',
            className: 'mw-button',
            onClick: () => actions.refresh(),
          }, '重试'),
        ]))
      } else if (snapshot.errors?.main) {
        rows.push(h('div', { key: 'main-error', className: 'mw-hint mw-error' }, [
          h('span', { key: 'text' }, '无法加载主会话。你的登录仍然有效。'),
          h('button', {
            key: 'retry',
            type: 'button',
            className: 'mw-button',
            onClick: () => actions.refresh(),
          }, '重试'),
        ]))
      } else if (shownTasks.length === 0
          && !(showLocalRows && (localProjectEntries.length > 0
            || localPlaceholders.length > 0 || local.phase === 'loading'))) {
        rows.push(h('div', { key: 'empty', className: 'mw-hint' },
          archivedFilter === 'only' ? '没有已归档的项目。' : '还没有项目，新建一个。'))
      }
      if (!snapshot.loading && snapshot.mainSessionId === null
          && !snapshot.errors?.main) {
        rows.push(h('div', { key: 'no-main', className: 'mw-hint' },
          '主会话还没有准备好，暂时不能新建项目会话。'))
      }

      // 活跃视图：跨项目平铺当前需要关注/进行中/完成未读的会话，替代项目树。
      if (effectiveView === 'active') {
        for (const entry of activeEntries) {
          const { task, session, state } = entry
          const focused = focusedSession === session.sessionId
          const label = sessionLabel(session, task, sessions)
          rows.push(h('button', {
            key: `active-${session.sessionId}`,
            type: 'button',
            className: `mw-row mw-session-row mw-flat-session${
              focused ? ' selected' : ''}${
              archivedSessionIds.has(session.sessionId) ? ' is-archived' : ''}`,
            'data-session-id': session.sessionId,
            'data-active-state': state,
            onClick: () => openSessionRow(session),
            onContextMenu: menuHandler(session, task),
            onKeyDown: menuKeyHandler(session, task),
          }, [
            h('span', { key: 'title', className: 'mw-title', title: label }, label),
            h('span', { key: 'task', className: 'mw-flat-task', title: task.title },
              task.title),
            h('span', { key: 'dot', className: 'mw-dot' }, activeStatusDot(state)),
          ]))
        }
        rows.push(h(TaskCreateDialog, {
          key: 'create-dialog',
          open: creating,
          onClose: () => setCreating(false),
          onCreate: handleCreateTask,
        }))
        return h('div', { className: 'mw-sidebar' }, rows)
      }

      // 单列表：不显示任务行，把所有项目会话铺成一列。
      if (groupBy === 'flat' && !snapshot.loading && !snapshot.error
          && !snapshot.errors?.tasks) {
        if (tasks.some(task => task.detailError)) {
          rows.push(h('div', { key: 'flat-detail-error', className: 'mw-hint mw-error' }, [
            h('span', { key: 'text' }, '部分项目详情无法加载。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button',
              onClick: () => actions.refresh(),
            }, '重试'),
          ]))
        }
        if (snapshot.createError !== null) {
          rows.push(h('div', {
            key: 'flat-create-error',
            className: 'mw-hint mw-create-error',
          }, snapshot.createError.message))
        }
        const flat = []
        for (const task of tasks) {
          for (const session of task.sessions ?? []) {
            if (!sessionVisible(session)) continue
            flat.push({ task, session })
          }
        }
        const labelOf = entry => sessionLabel(entry.session, entry.task, sessions)
        const rank = sessionId => snapshot.order[sessionId] ?? Number.MAX_SAFE_INTEGER
        flat.sort((a, b) => {
          const archived = Number(archivedSessionIds.has(a.session.sessionId))
            - Number(archivedSessionIds.has(b.session.sessionId))
          if (archived !== 0) return archived
          const pinned = Number(pinnedSessionIds.has(b.session.sessionId))
            - Number(pinnedSessionIds.has(a.session.sessionId))
          if (pinned !== 0) return pinned
          const needs = Number(needsSessions.has(b.session.sessionId))
            - Number(needsSessions.has(a.session.sessionId))
          if (needs !== 0) return needs
          if (sortBy === 'title') {
            return labelOf(a).localeCompare(labelOf(b), 'zh-Hans-CN')
          }
          if (sortBy === 'created') {
            const stable = rank(a.session.sessionId) - rank(b.session.sessionId)
            if (stable !== 0) return stable
          }
          return String(b.session.lastActiveAt ?? '')
            .localeCompare(String(a.session.lastActiveAt ?? ''))
        })
        if (flat.length === 0) {
          rows.push(h('div', { key: 'flat-empty', className: 'mw-hint' }, '还没有会话。'))
        }
        for (const entry of flat) {
          const { task, session } = entry
          const focused = focusedSession === session.sessionId
          rows.push(h('button', {
            key: `flat-${session.sessionId}`,
            type: 'button',
            className: `mw-row mw-session-row mw-flat-session${
              focused ? ' selected' : ''}${
              archivedSessionIds.has(session.sessionId) ? ' is-archived' : ''}`,
            'data-session-id': session.sessionId,
            onClick: () => openSessionRow(session),
            onContextMenu: menuHandler(session, task),
            onKeyDown: menuKeyHandler(session, task),
          }, [
            h('span', { key: 'title', className: 'mw-title' }, labelOf(entry)),
            h('span', { key: 'task', className: 'mw-flat-task' }, task.title),
            h('span', { key: 'dot', className: 'mw-dot' }, renderDot(session.sessionId)),
          ]))
        }
        rows.push(h(TaskCreateDialog, {
          key: 'create-dialog',
          open: creating,
          onClose: () => setCreating(false),
          onCreate: handleCreateTask,
        }))
        return h('div', { className: 'mw-sidebar' }, rows)
      }

      const taskPanelOpen = panelInfo !== null && panelInfo !== undefined
        && panelInfo.activePanelId === TASK_PANEL
      const focusedTaskId = focusedSession === null || focusedSession === undefined
        ? null
        : tasks.find(task =>
          (task.sessions ?? []).some(session => session.sessionId === focusedSession))?.taskId ?? null
      const expanded = new Set(snapshot.expanded)
      const treeEntries = showLocalRows
        ? mergeLocalProjectTree(tasks, localProjectEntries)
        : tasks.map(task => ({ kind: 'server', task }))
      for (const entry of treeEntries) {
        if (entry.kind === 'local') {
          const project = entry.project
          const agentId = project.agentId
          const projectId = project.projectId
          const key = localProjectKey(agentId, projectId)
          const agent = localAgents.find(candidate => candidate.agentId === agentId) ?? null
          const status = agent?.status === 'OFFLINE' || agent?.status === 'UNAVAILABLE'
            ? agent.status : 'CONNECTED'
          const agentName = project.agentName || agent?.agentName || '本地 Agent'
          const titleText = project.title || '未命名'
          const tooltip = `本地 Agent：${agentName} · ${localStatusLabel(status)} · 项目：${titleText}`
          const isSelected = panelInfo !== null && panelInfo !== undefined
            && panelInfo.activePanelId === LOCAL_PROJECT_PANEL
            && local.selected?.kind === 'project'
            && local.selected.agentId === agentId
            && local.selected.projectId === projectId
          const localExpanded = local.expanded?.[key] === true
          rows.push(h('div', {
            key: `local-project-${key}`,
            className: `mw-task-row mw-local-project-row${isSelected ? ' selected' : ''}`,
          }, [
            h('button', {
              key: 'main',
              type: 'button',
              className: 'mw-task-main mw-local-project-main',
              title: tooltip,
              'aria-label': tooltip,
              'aria-expanded': localExpanded ? 'true' : 'false',
              onClick: () => {
                localActions?.selectLocalProject?.(agentId, projectId)
              },
            }, [
              h('span', { key: 'icon', className: 'mw-icon mw-local-project-icon' },
                h(LocalDeviceIcon, { status, size: 16 })),
              h('span', { key: 'title', className: 'mw-title' }, titleText),
              project.archived === true
                ? h('span', { key: 'archived', className: 'mw-local-archived' }, '已归档')
                : null,
            ]),
          ]))
          if (!localExpanded) continue
          const sessionState = local.sessionsByProject?.[key]
          if (sessionState === undefined || sessionState.phase === 'loading'
              || sessionState.phase === 'idle') {
            rows.push(h('div', {
              key: `local-sessions-loading-${key}`,
              className: 'mw-session-empty',
            }, '正在读取会话…'))
          } else if (sessionState.phase === 'error') {
            rows.push(h('div', {
              key: `local-sessions-error-${key}`,
              className: 'mw-session-empty mw-local-session-error',
            }, [
              h('span', { key: 'text' }, '无法读取会话。'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button mw-button-ghost mw-local-inline-retry',
                onClick: () => { localActions?.retrySessions?.(agentId, projectId) },
              }, '重试'),
            ]))
          } else if ((sessionState.items ?? []).length === 0) {
            rows.push(h('div', {
              key: `local-sessions-empty-${key}`,
              className: 'mw-session-empty',
            }, '还没有会话。'))
          } else {
            for (const session of sessionState.items) {
              const sessionId = session.sessionId
              const sessionTitle = session.title || '未命名会话'
              const statusInfo = localSessionStatus(session)
              const focused = panelInfo !== null && panelInfo !== undefined
                && panelInfo.activePanelId === LOCAL_SESSION_PANEL
                && local.selected?.kind === 'session'
                && local.selected.agentId === agentId
                && local.selected.projectId === projectId
                && local.selected.sessionId === sessionId
              rows.push(h('button', {
                key: `local-session-${key}-${sessionId}`,
                type: 'button',
                className: `mw-row mw-session-row mw-local-session-row${focused ? ' selected' : ''}`,
                title: sessionTitle,
                onClick: () => {
                  localActions?.selectLocalSession?.(agentId, projectId, sessionId)
                },
              }, [
                h('span', { key: 'title', className: 'mw-title' }, sessionTitle),
                h('span', { key: 'dot', className: 'mw-dot' }, statusInfo === null ? null : h('span', {
                  className: `mw-status-dot ${statusInfo.kind === 'running' ? 'is-ongoing' : 'is-ended'}`,
                  role: 'img',
                  title: statusInfo.label,
                  'aria-label': statusInfo.label,
                })),
              ]))
            }
          }
          continue
        }
        const task = entry.task
        // 与 DSH 原生侧栏一致：选中的背景只给唯一一个会话行 / 打开的项目详情行；
        // 项目行只把前导图标点亮，表示它包含当前会话。
        const isSelected = taskPanelOpen && snapshot.selectedTaskId === task.taskId
        const containsFocused = focusedTaskId === task.taskId
        const archived = task.archived === true
        const busy = snapshot.creatingTaskId !== null
        const creating = snapshot.creatingTaskId === task.taskId
        const creatable = !archived && snapshot.mainSessionId !== null
        rows.push(h('div', {
          key: `task-${task.taskId}`,
          className: `mw-task-row${isSelected ? ' selected' : ''}${
            rowMenuTaskId === task.taskId ? ' menu-open' : ''}`,
        }, [
          h('button', {
            key: 'main',
            type: 'button',
            className: 'mw-task-main',
            onClick: () => actions.selectTask(task.taskId),
          }, [
            h('span', {
              key: 'icon',
              className: `mw-icon${containsFocused ? ' mw-icon-active' : ''}`,
            }, h(IconChecklistOutlineRegular, { size: 16 })),
            h('span', { key: 'title', className: 'mw-title' }, task.title),
          ]),
          h('span', { key: 'actions', className: 'mw-actions' }, [
            creatable ? h(IconButton, {
              key: 'new',
              title: creating ? '正在新建会话…' : busy ? '正在新建另一个会话…' : '新建会话',
              disabled: busy,
              onClick: () => { void actions.createTaskSession(task.taskId) },
            }, creating
              ? h('span', { className: 'mw-spinner' })
              : h(IconNewChatOutlineRegular, { size: 14 })) : null,
            h(IconButton, {
              key: 'files',
              title: '项目详情',
              onClick: () => actions.selectTask(task.taskId),
            }, h(IconFolderOpenRegular, { size: 14 })),
            h(Menu, {
              key: 'more',
              open: rowMenuTaskId === task.taskId,
              anchor: h('button', {
                type: 'button',
                className: 'mw-icon-button',
                'aria-label': '更多',
                onClick: () => setRowMenuTaskId(
                  rowMenuTaskId === task.taskId ? null : task.taskId),
              }, h(IconEllipsisOutlineRegular, { size: 14 })),
              items: archived
                ? [{
                  id: 'restore',
                  label: '恢复',
                  icon: h(IconUnarchiveOutlineRegular, { size: 16 }),
                }]
                : [{
                  id: 'archive',
                  label: '归档项目',
                  icon: h(IconArchiveOutlineRegular, { size: 16 }),
                }],
              onSelect: id => {
                setRowMenuTaskId(null)
                void (id === 'archive' ? archiveTask(task) : restoreTask(task))
              },
              onClose: () => setRowMenuTaskId(null),
              align: 'end',
              side: 'bottom',
              portal: true,
            }),
          ]),
        ]))

        if (snapshot.createError !== null && snapshot.createError.taskId === task.taskId) {
          rows.push(h('div', {
            key: `task-${task.taskId}-create-error`,
            className: 'mw-session-empty mw-create-error',
          }, snapshot.createError.message))
        }
        if (!expanded.has(task.taskId)) continue
        const taskSessions = orderedSessions(
          (task.sessions ?? []).filter(sessionVisible),
          needsSessions, snapshot.order, pinnedSessionIds, archivedSessionIds)
        if (task.detailError) {
          rows.push(h('div', {
            key: `task-${task.taskId}-error`,
            className: 'mw-session-empty',
          }, '无法加载会话。'))
        } else if (taskSessions.length === 0) {
          const hiddenArchived = (task.sessions ?? []).some(session =>
            archivedSessionIds.has(session.sessionId))
          rows.push(h('div', {
            key: `task-${task.taskId}-empty`,
            className: 'mw-session-empty',
          }, hiddenArchived ? '没有未归档会话；可在视图选项里显示已归档会话。' : '还没有会话'))
        }
        for (const session of taskSessions) {
          const focused = focusedSession === session.sessionId
          rows.push(h('button', {
            key: `session-${session.sessionId}`,
            type: 'button',
            className: `mw-row mw-session-row${focused ? ' selected' : ''}${
              archivedSessionIds.has(session.sessionId) ? ' is-archived' : ''}`,
            'data-session-id': session.sessionId,
            onClick: () => openSessionRow(session),
            onContextMenu: menuHandler(session, task),
            onKeyDown: menuKeyHandler(session, task),
          }, [
            h('span', { key: 'title', className: 'mw-title' }, sessionLabel(session, task, sessions)),
            h('span', { key: 'dot', className: 'mw-dot' }, renderDot(session.sessionId)),
          ]))
        }
      }

      if (showLocalRows) {
        for (const agent of localPlaceholders) {
          const agentId = agent.agentId
          const status = agent.status === 'OFFLINE' ? 'OFFLINE' : 'UNAVAILABLE'
          const agentName = agent.agentName || '本地 Agent'
          const label = localStatusLabel(status)
          const tooltip = `本地 Agent：${agentName} · ${label}`
          const selected = panelInfo !== null && panelInfo !== undefined
            && panelInfo.activePanelId === LOCAL_PROJECT_PANEL
            && local.selected?.kind === 'offline'
            && local.selected.agentId === agentId
          rows.push(h('button', {
            key: `local-placeholder-${agentId}`,
            type: 'button',
            className: `mw-row mw-local-placeholder-row${selected ? ' selected' : ''}`,
            title: tooltip,
            'aria-label': tooltip,
            onClick: () => { localActions?.selectOfflinePlaceholder?.(agentId) },
          }, [
            h('span', { key: 'icon', className: 'mw-local-placeholder-icon' },
              h(LocalDeviceIcon, { status, size: 16 })),
            h('span', { key: 'title', className: 'mw-title' }, `${agentName} · ${label}`),
          ]))
        }
        if (local.phase === 'loading' && localProjectEntries.length === 0
            && localPlaceholders.length === 0) {
          rows.push(h('div', {
            key: 'local-projects-loading',
            className: 'mw-hint mw-local-sidebar-hint',
          }, '正在读取本地 Agent 项目…'))
        } else if (local.phase === 'error') {
          rows.push(h('div', {
            key: 'local-projects-error',
            className: 'mw-hint mw-error mw-local-sidebar-error',
          }, [
            h('span', { key: 'text' }, '无法读取本地 Agent 项目。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button mw-button-ghost mw-local-inline-retry',
              onClick: () => { localActions?.retryProjects?.() },
            }, '重试'),
          ]))
        }
      }

      rows.push(h(TaskCreateDialog, {
        key: 'create-dialog',
        open: creating,
        onClose: () => setCreating(false),
        onCreate: handleCreateTask,
      }))

      /** 项目行归档：运行中直接提示，非空项目走与详情页一致的确认弹窗。 */
      async function archiveTask(target) {
        const running = (target.sessions ?? []).some(session =>
          runningSessions.has(session.sessionId))
        if (running) {
          actions.notify?.('有会话正在运行，先等它结束或停止后再归档。')
          return
        }
        let detail
        try {
          detail = await actions.getTask(target.taskId)
        } catch {
          actions.notify?.('无法读取项目，请重试。')
          return
        }
        const stillRunning = (detail.sessions ?? []).some(session =>
          runningSessionsRef.current.has(session.sessionId))
        if (stillRunning) {
          actions.notify?.('有会话正在运行，先等它结束或停止后再归档。')
          return
        }
        const sessionCount = (detail.sessions ?? []).length
        const resultCount = (detail.results ?? []).length
        if (sessionCount === 0 && resultCount === 0) {
          await setTaskArchived(target.taskId, true)
          return
        }
        setArchiveDialog({
          taskId: target.taskId,
          title: target.title,
          sessionCount,
          resultCount,
          error: null,
        })
      }

      async function restoreTask(target) {
        await setTaskArchived(target.taskId, false)
      }

      async function setTaskArchived(taskId, archived) {
        try {
          await actions.updateTask(taskId, { archived })
          if (archived) setArchiveDialog(null)
          actions.notify?.(archived ? '已归档，可在“已归档”里恢复。' : '已恢复。')
        } catch (error) {
          const code = error instanceof Error ? error.message : String(error)
          const message = archived && code.includes('E_TASK_BUSY')
            ? '有会话正在运行，先等它结束或停止后再归档。'
            : archived ? '归档失败，请重试。' : '恢复失败，请重试。'
          if (archived && archiveDialog !== null) {
            setArchiveDialog(current =>
              current === null ? null : { ...current, error: message })
          } else {
            actions.notify?.(message)
          }
        }
      }

      async function confirmArchive() {
        if (archiveDialog === null || archiveBusy) return
        const taskId = archiveDialog.taskId
        setArchiveBusy(true)
        setArchiveDialog(current =>
          current === null ? null : { ...current, error: null })
        try {
          await setTaskArchived(taskId, true)
        } finally {
          setArchiveBusy(false)
        }
      }

      return h('div', { className: 'mw-sidebar' }, [
        ...rows,
        archiveDialog === null ? null : h(Modal, {
          key: 'archive-confirm',
          open: true,
          onClose: () => {
            if (!archiveBusy) setArchiveDialog(null)
          },
          title: '归档项目？',
          closeLabel: '关闭',
          className: 'mw-task-dialog mw-confirm-dialog',
          footer: [
            h(Button, {
              key: 'cancel',
              variant: 'outline',
              onClick: () => setArchiveDialog(null),
              disabled: archiveBusy,
            }, '取消'),
            h(Button, {
              key: 'archive',
              variant: 'primary',
              onClick: () => { void confirmArchive() },
              disabled: archiveBusy,
            }, archiveBusy ? '归档中…' : '归档'),
          ],
        }, h('div', { className: 'mw-dialog-body' }, [
          h('p', { key: 'title', className: 'mw-confirm-title' }, archiveDialog.title),
          h('p', { key: 'text', className: 'mw-confirm-text' },
            `这个项目有 ${archiveDialog.sessionCount} 条会话、`
            + `${archiveDialog.resultCount} 个结果包。`
            + '归档后默认列表不再显示，可以随时恢复。'),
          archiveDialog.error === null
            ? null
            : h('div', { key: 'error', className: 'mw-dialog-error' }, archiveDialog.error),
        ])),
      ])
    }

    const PREFERENCE_STYLES = [
      { value: 'CONCISE', label: '简洁', hint: '简洁：简单问题 1–3 句，复杂任务不超过 8 行。' },
      { value: 'STANDARD', label: '标准', hint: '标准：简单问题 2–5 句，复杂任务不超过 15 行。' },
      { value: 'DETAILED', label: '详细', hint: '详细：按需展开；结论先行，不重复过程。' },
    ]
    const PREFERENCE_LANGUAGES = [
      { value: 'FOLLOW', label: '跟随用户' },
      { value: 'ZH', label: '中文' },
      { value: 'EN', label: '英文' },
    ]
    const PREFERENCE_FORMATS = [
      { value: 'MINIMAL', label: '极简' },
      { value: 'STANDARD', label: '标准' },
    ]
    const PREFERENCE_LAYERS = [
      { key: 'commonPrompt', defaultKey: 'common', label: '公共层' },
      { key: 'mainPrompt', defaultKey: 'main', label: '主会话（MAIN）' },
      { key: 'workerPrompt', defaultKey: 'worker', label: '项目会话（WORKER）' },
      { key: 'subagentPrompt', defaultKey: 'subagent', label: '子代理（SUBAGENT）' },
    ]
    const PREFERENCE_EMPTY = Object.freeze({
      responseStyle: 'CONCISE',
      language: 'FOLLOW',
      formatting: 'MINIMAL',
      instructions: '',
      commonPrompt: '',
      mainPrompt: '',
      workerPrompt: '',
      subagentPrompt: '',
    })
    const PREFERENCE_LIMIT = 8000

    function preferenceValue(value) {
      return typeof value === 'string' ? value : ''
    }

    function preferenceSnapshot(raw) {
      const value = raw !== null && typeof raw === 'object' ? raw : {}
      return {
        responseStyle: PREFERENCE_STYLES.some(item => item.value === value.responseStyle)
          ? value.responseStyle : 'CONCISE',
        language: PREFERENCE_LANGUAGES.some(item => item.value === value.language)
          ? value.language : 'FOLLOW',
        formatting: PREFERENCE_FORMATS.some(item => item.value === value.formatting)
          ? value.formatting : 'MINIMAL',
        instructions: preferenceValue(value.instructions),
        commonPrompt: preferenceValue(value.commonPrompt),
        mainPrompt: preferenceValue(value.mainPrompt),
        workerPrompt: preferenceValue(value.workerPrompt),
        subagentPrompt: preferenceValue(value.subagentPrompt),
      }
    }

    function PreferenceSegmented(props) {
      const { value, options, onChange, disabled } = props
      return h('div', { className: 'mw-segmented' }, options.map(option => h('button', {
        key: option.value,
        type: 'button',
        className: value === option.value ? 'is-active' : undefined,
        'aria-pressed': value === option.value,
        disabled,
        onClick: () => onChange(option.value),
      }, option.label)))
    }

    function PreferenceTextarea(props) {
      const { id, value, onChange, placeholder, rows, disabled } = props
      const over = value.length > PREFERENCE_LIMIT
      return h('div', { className: 'mw-textarea-wrap' }, [
        h('textarea', {
          key: 'input',
          id,
          className: 'mw-field-textarea mw-prefs-textarea',
          rows: rows ?? 5,
          value,
          placeholder,
          disabled,
          onChange: event => onChange(event.target.value),
        }),
        h('span', {
          key: 'count',
          className: over ? 'mw-prefs-counter is-over' : 'mw-prefs-counter',
        }, `${value.length}/${PREFERENCE_LIMIT}`),
      ])
    }

    /**
     * 设置面板里的“偏好”分区：风格/语言/格式、个人提示词、四层覆盖。
     * 保存经 Host Remote 写 Control，再由 Host 更新提示词缓存。
     */
    function PreferencesSection(props) {
      const { load, save, defaults } = props
      const [preferences, setPreferences] = useState(PREFERENCE_EMPTY)
      const [loading, setLoading] = useState(true)
      const [loadError, setLoadError] = useState(false)
      const [saving, setSaving] = useState(false)
      const [saveError, setSaveError] = useState(null)
      const [saved, setSaved] = useState(false)
      const [dirty, setDirty] = useState(false)
      const [advancedOpen, setAdvancedOpen] = useState(false)
      const [layerOpen, setLayerOpen] = useState({})
      const mounted = useRef(true)
      const request = useRef(0)
      const defaultsCache = useRef(null)
      const savedSnapshot = useRef(PREFERENCE_EMPTY)
      const dirtyRef = useRef(false)

      async function read() {
        const current = ++request.current
        setLoading(true)
        setLoadError(false)
        try {
          const value = resultValue(await load())
          if (!mounted.current || request.current !== current) return
          const snapshot = preferenceSnapshot(value)
          savedSnapshot.current = snapshot
          // 重试时若用户已在默认值上编辑，保留草稿；服务端值仍作为取消/保存基准。
          if (!dirtyRef.current) setPreferences(snapshot)
          setDirty(dirtyRef.current)
          setLoadError(false)
        } catch {
          if (!mounted.current || request.current !== current) return
          if (!dirtyRef.current) setPreferences(PREFERENCE_EMPTY)
          setLoadError(true)
        } finally {
          if (mounted.current && request.current === current) setLoading(false)
        }
      }

      useEffect(() => {
        mounted.current = true
        void read()
        return () => { mounted.current = false }
      }, [])

      // 宿主设置壳没有关闭拦截 API；至少让页面刷新/关闭时浏览器提示。
      useEffect(() => {
        if (!dirty || typeof window === 'undefined') return undefined
        const handler = event => {
          event.preventDefault()
          event.returnValue = ''
        }
        window.addEventListener('beforeunload', handler)
        return () => window.removeEventListener('beforeunload', handler)
      }, [dirty])

      function update(key, value) {
        setPreferences(current => ({ ...current, [key]: value }))
        dirtyRef.current = true
        setDirty(true)
        setSaved(false)
      }

      const tooLong = Object.values(preferences).some(value =>
        typeof value === 'string' && value.length > PREFERENCE_LIMIT)
      const styleHint = (PREFERENCE_STYLES.find(item =>
        item.value === preferences.responseStyle) ?? PREFERENCE_STYLES[0]).hint

      async function submit() {
        if (saving || loading || tooLong) return
        setSaving(true)
        setSaveError(null)
        setSaved(false)
        try {
          const value = resultValue(await save({ ...preferences }))
          if (!mounted.current) return
          const snapshot = preferenceSnapshot(value)
          savedSnapshot.current = snapshot
          dirtyRef.current = false
          setPreferences(snapshot)
          setDirty(false)
          setLoadError(false)
          setSaved(true)
        } catch {
          if (mounted.current) setSaveError('保存失败，请重试。')
        } finally {
          if (mounted.current) setSaving(false)
        }
      }

      function cancel() {
        if (saving) return
        dirtyRef.current = false
        setPreferences(savedSnapshot.current)
        setDirty(false)
        setSaveError(null)
        setSaved(false)
        setLayerOpen({})
      }

      /**
       * 空层点“自定义”时预填内置默认，用户从当前文本改起；
       * 已有自定义则点“恢复默认”清空。
       */
      async function customize(layer, value) {
        if (value !== '') {
          update(layer.key, '')
          setLayerOpen(current => ({ ...current, [layer.key]: false }))
          return
        }
        setLayerOpen(current => ({ ...current, [layer.key]: true }))
        if (defaultsCache.current === null) {
          try {
            const loaded = resultValue(await defaults())
            defaultsCache.current = loaded !== null && typeof loaded === 'object'
              ? loaded : {}
          } catch {
            defaultsCache.current = {}
          }
        }
        if (!mounted.current) return
        const text = defaultsCache.current?.[layer.defaultKey]
        if (typeof text === 'string' && text.trim() !== '') {
          update(layer.key, text)
        }
      }

      return h('div', { className: 'mw-prefs' }, [
        h('div', { key: 'header', className: 'mw-prefs-header' }, [
          h('h2', { key: 'title' }, '偏好'),
          h('p', { key: 'subtitle' }, '只影响你自己的主会话和项目会话；子代理不读取这些偏好。'),
        ]),
        loading
          ? h('div', { key: 'loading', className: 'mw-hint' }, '正在读取偏好…')
          : null,
        loadError
          ? h('div', { key: 'load-error', className: 'mw-prefs-error' }, [
            h('span', { key: 'text' }, '无法读取偏好，已使用默认值。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button mw-button-ghost',
              onClick: () => { void read() },
            }, '重试'),
          ])
          : null,
        saveError === null
          ? null
          : h('div', { key: 'save-error', className: 'mw-prefs-error' }, saveError),
        saved
          ? h('div', { key: 'saved', className: 'mw-prefs-success' }, '偏好已保存')
          : null,
        h('div', { key: 'style', className: 'mw-field' }, [
          h('div', { key: 'label', className: 'mw-field-label' }, '回答风格'),
          h(PreferenceSegmented, {
            key: 'control',
            value: preferences.responseStyle,
            options: PREFERENCE_STYLES,
            disabled: loading || saving,
            onChange: value => update('responseStyle', value),
          }),
          h('div', { key: 'hint', className: 'mw-field-hint' }, styleHint),
        ]),
        h('div', { key: 'language', className: 'mw-field' }, [
          h('div', { key: 'label', className: 'mw-field-label' }, '语言'),
          h(PreferenceSegmented, {
            key: 'control',
            value: preferences.language,
            options: PREFERENCE_LANGUAGES,
            disabled: loading || saving,
            onChange: value => update('language', value),
          }),
        ]),
        h('div', { key: 'format', className: 'mw-field' }, [
          h('div', { key: 'label', className: 'mw-field-label' }, '格式'),
          h(PreferenceSegmented, {
            key: 'control',
            value: preferences.formatting,
            options: PREFERENCE_FORMATS,
            disabled: loading || saving,
            onChange: value => update('formatting', value),
          }),
          h('div', { key: 'hint', className: 'mw-field-hint' },
            '极简：不主动加标题、加粗、表格，正文以短段落为主，默认不用列表；'
            + '标准：允许小标题和列表，必要时用表格。该开关只控制结构，'
            + '不改变回答长度；长度由“回答风格”决定。'),
        ]),
        h('div', { key: 'instructions', className: 'mw-field' }, [
          h('div', { key: 'label', className: 'mw-field-label' }, '我的提示词'),
          h(PreferenceTextarea, {
            key: 'input',
            id: 'mw-prefs-instructions',
            value: preferences.instructions,
            placeholder: '例如：先给结论，再给依据；不要使用表情。',
            disabled: loading || saving,
            onChange: value => update('instructions', value),
          }),
          h('div', { key: 'hint', className: 'mw-field-hint' },
            '对所有主会话和项目会话生效，不进入子代理。'),
        ]),
        h('div', { key: 'advanced', className: 'mw-prefs-advanced' }, [
          h('button', {
            key: 'toggle',
            type: 'button',
            className: 'mw-prefs-advanced-toggle',
            'aria-expanded': advancedOpen,
            disabled: loading || saving,
            onClick: () => setAdvancedOpen(value => !value),
          }, '高级：默认提示词'),
          advancedOpen
            ? h('div', { key: 'body', className: 'mw-prefs-advanced-body' }, [
              h('div', { key: 'notice', className: 'mw-field-hint' },
                '“当前角色”和“可见工具”由系统注入，不能在这里删除。'),
              ...PREFERENCE_LAYERS.map(layer => {
                const value = preferences[layer.key]
                const open = layerOpen[layer.key] === true || value !== ''
                return h('div', { key: layer.key, className: 'mw-prefs-layer' }, [
                  h('div', { key: 'head', className: 'mw-prefs-layer-head' }, [
                    h('span', { key: 'name', className: 'mw-prefs-layer-name' }, layer.label),
                    h('span', { key: 'tag', className: 'mw-prefs-tag' },
                      value === '' ? '使用内置默认' : '已自定义'),
                    h('button', {
                      key: 'action',
                      type: 'button',
                      className: 'mw-button mw-button-ghost',
                      disabled: loading || saving,
                      onClick: () => { void customize(layer, value) },
                    }, value === '' ? '自定义' : '恢复默认'),
                  ]),
                  open
                    ? h(PreferenceTextarea, {
                      key: 'input',
                      id: `mw-prefs-${layer.key}`,
                      value,
                      rows: 8,
                      placeholder: '留空则使用内置默认。',
                      disabled: loading || saving,
                      onChange: next => update(layer.key, next),
                    })
                    : null,
                ])
              }),
            ])
            : null,
        ]),
        h('div', { key: 'footer', className: 'mw-prefs-footer' }, [
          h('button', {
            key: 'cancel',
            type: 'button',
            className: 'mw-button mw-button-ghost',
            disabled: loading || saving || !dirty,
            onClick: cancel,
          }, '取消'),
          h('button', {
            key: 'save',
            type: 'button',
            className: 'mw-button',
            disabled: loading || saving || tooLong || !dirty,
            onClick: () => { void submit() },
          }, saving ? '保存中…' : '保存'),
          tooLong
            ? h('span', { key: 'over', className: 'mw-prefs-error-text' }, '最多 8000 字符')
            : null,
        ]),
      ])
    }

    /** 新建任务卡片：名称、描述、项目提示词；目录由任务自动创建。 */
    function TaskCreateDialog(props) {
      const { open, onClose, onCreate } = props
      const [title, setTitle] = useState('')
      const [description, setDescription] = useState('')
      const [instructions, setInstructions] = useState('')
      const [saving, setSaving] = useState(false)
      const [error, setError] = useState(null)
      const descriptionTooLong = charCount(description) > 8000
      const instructionsTooLong = charCount(instructions) > 8000

      useEffect(() => {
        if (!open) return
        setTitle('')
        setDescription('')
        setInstructions('')
        setSaving(false)
        setError(null)
      }, [open])

      function createProjectErrorMessage(failure) {
        const code = failure instanceof Error ? failure.message : String(failure)
        if (code === 'E_ACCESS_DENIED') return '没有权限创建项目。'
        if (code === 'E_WORKSPACE_UNAVAILABLE' || code === 'E_TASK_CWD') {
          return '项目目录还没有准备好，请刷新后重试。'
        }
        return '创建失败，请重试。'
      }

      async function submit() {
        if (saving) return
        if (title.trim() === '') {
          setError('项目名称不能为空')
          return
        }
        if (descriptionTooLong) {
          setError('项目描述最多 8000 字符')
          return
        }
        if (instructionsTooLong) {
          setError('项目提示词最多 8000 字符')
          return
        }
        setSaving(true)
        setError(null)
        try {
          await onCreate({
            title: title.trim(),
            description: description.trim(),
            instructions: instructions.trim(),
          })
          onClose()
        } catch (failure) {
          setError(createProjectErrorMessage(failure))
        } finally {
          setSaving(false)
        }
      }

      function submitOnShortcut(event) {
        if ((event.metaKey || event.ctrlKey) && event.key === 'Enter') {
          event.preventDefault()
          void submit()
        }
      }

      return h(Modal, {
        open,
        onClose,
        title: '新建项目',
        closeLabel: '关闭',
        className: 'mw-task-dialog',
        footer: [
          h(Button, {
            key: 'cancel',
            variant: 'outline',
            onClick: onClose,
            disabled: saving,
          }, '取消'),
          h(Button, {
            key: 'create',
            variant: 'primary',
            onClick: () => { void submit() },
            disabled: saving || title.trim() === ''
              || descriptionTooLong || instructionsTooLong,
          }, saving ? '创建中…' : '创建项目'),
        ],
      }, h('div', { className: 'mw-dialog-body' }, [
        h('div', { key: 'title', className: 'mw-field' }, [
          h('label', { key: 'label', className: 'mw-field-label', htmlFor: 'mw-task-title' },
            '项目名称'),
          h('input', {
            key: 'input',
            id: 'mw-task-title',
            className: 'mw-field-input',
            value: title,
            placeholder: '例如：官网改版调研',
            disabled: saving,
            'data-modal-autofocus': '',
            onChange: event => setTitle(event.target.value),
            onKeyDown: submitOnShortcut,
          }),
        ]),
        h('div', { key: 'description', className: 'mw-field' }, [
          h('label', {
            key: 'label', className: 'mw-field-label', htmlFor: 'mw-task-description',
          }, '项目描述'),
          h('div', { key: 'wrap', className: 'mw-textarea-wrap' }, [
            h('textarea', {
              key: 'input',
              id: 'mw-task-description',
              className: 'mw-field-textarea',
              rows: 4,
              value: description,
              placeholder: '这个项目要解决什么、做到什么算完成。',
              disabled: saving,
              onChange: event => setDescription(event.target.value),
              onKeyDown: submitOnShortcut,
            }),
            h('span', {
              key: 'count',
              className: descriptionTooLong
                ? 'mw-prefs-counter is-over' : 'mw-prefs-counter',
            }, `${charCount(description)}/8000`),
          ]),
          h('div', {
            key: 'hint',
            className: descriptionTooLong
              ? 'mw-field-hint mw-prefs-error-text'
              : 'mw-field-hint',
          }, descriptionTooLong ? '最多 8000 字符' : '可选'),
        ]),
        h('div', { key: 'instructions', className: 'mw-field mw-task-instructions-field' }, [
          h('label', {
            key: 'label', className: 'mw-field-label', htmlFor: 'mw-task-instructions',
          }, '项目提示词'),
          h('div', { key: 'wrap', className: 'mw-textarea-wrap' }, [
            h('textarea', {
              key: 'input',
              id: 'mw-task-instructions',
              className: 'mw-field-textarea mw-project-instructions-edit',
              rows: 4,
              value: instructions,
              placeholder: '例如：先列来源，再给结论；不要改项目目录外的文件。',
              disabled: saving,
              onChange: event => setInstructions(event.target.value),
              onKeyDown: submitOnShortcut,
            }),
            h('span', {
              key: 'count',
              className: instructionsTooLong
                ? 'mw-prefs-counter is-over' : 'mw-prefs-counter',
            }, `${charCount(instructions)}/8000`),
          ]),
          h('div', {
            key: 'hint',
            className: instructionsTooLong
              ? 'mw-field-hint mw-prefs-error-text'
              : 'mw-field-hint',
          },
          `只对项目会话生效；不要放密钥或生产凭据。${
            instructionsTooLong ? ' 最多 8000 字符' : ''}`),
        ]),
        error === null
          ? null
          : h('div', { key: 'error', className: 'mw-dialog-error' }, error),
      ]))
    }

    function PageHeader({ title, subtitle, actions }) {
      return h('div', { className: 'mw-page-header' }, [
        h('div', { key: 'text' }, [
          h('h1', { key: 'title' }, title),
          subtitle === undefined
            ? null
            : h('div', { key: 'subtitle', className: 'mw-page-subtitle' }, subtitle),
        ]),
        h('div', { key: 'actions', className: 'mw-page-actions' }, actions),
      ])
    }

    function localErrorDetails(error) {
      const code = error?.code || 'E_LOCAL_AGENT_UNAVAILABLE'
      const agent = error?.body?.agent && typeof error.body.agent === 'object'
        ? error.body.agent : null
      return { code, status: error?.status ?? 0, retryable: error?.retryable === true, agent }
    }

    function localAgentInfoFromData(data) {
      if (data === null || data === undefined) return null
      return {
        agentId: data.agentId,
        agentName: data.agentName,
        status: data.status,
      }
    }

    function localRoleLabel(role) {
      return role === 'MAIN' ? '主会话' : '项目会话'
    }

    function localSessionStatus(session) {
      if (session === null || session === undefined) return null
      if (session.running === true || session.status === 'RUNNING') {
        return { kind: 'running', label: '进行中' }
      }
      if (session.status === 'ENDED') return { kind: 'ended', label: '已结束' }
      return null
    }

    function localSessionStatusElement(session) {
      const info = localSessionStatus(session)
      if (info === null) return null
      return h('span', {
        className: `mw-local-card-status${info.kind === 'running' ? ' is-running' : ''}`,
      }, [
        h('span', {
          key: 'dot',
          className: `mw-status-dot ${info.kind === 'running' ? 'is-ongoing' : 'is-ended'}`,
          role: 'img',
          title: info.label,
          'aria-label': info.label,
        }),
        h('span', { key: 'label' }, info.label),
      ])
    }

    function LocalProjectPage(props) {
      const localAgent = props.localAgent
      const localStore = localAgent?.store ?? EMPTY_LOCAL_STORE
      const local = useSyncExternalStore(localStore.subscribe, localStore.getSnapshot)
      const selection = local.selected
      const isProject = selection?.kind === 'project'
      const isOffline = selection?.kind === 'offline'
      const selectionKey = isProject
        ? `project:${selection.agentId}:${selection.projectId}`
        : isOffline ? `offline:${selection.agentId}` : null
      const agentId = selection?.agentId ?? ''
      const projectId = selection?.projectId ?? ''

      const [detail, setDetail] = useState({ key: null, phase: 'idle', data: null, error: null })
      const [agentInfo, setAgentInfo] = useState({ key: null, phase: 'idle', data: null, error: null })
      const [sessions, setSessions] = useState({
        key: null, phase: 'idle', items: [], nextCursor: null, error: null,
        moreLoading: false, moreError: false,
      })
      const [todos, setTodos] = useState({
        key: null, phase: 'idle', items: [], nextCursor: null, error: null,
        moreLoading: false, moreError: false,
      })
      const [todoState, setTodoState] = useState('OPEN')
      const [refreshing, setRefreshing] = useState(false)
      const [expandedEvents, setExpandedEvents] = useState({})
      const tokens = useRef({ detail: 0, agent: 0, sessions: 0, todos: 0 })
      const refreshToken = useRef(0)
      const refreshingRef = useRef(false)
      const abortRef = useRef(null)
      const selectionRef = useRef(null)
      selectionRef.current = selectionKey
      const selectionValueRef = useRef(null)
      selectionValueRef.current = selection
      const wasSnapshotDown = useRef(false)
      const localAgentList = Array.isArray(local.agents) ? local.agents : []
      const localProjectList = Array.isArray(local.projects) ? local.projects : []
      const snapshotAgent = localAgentList.find(agent => agent.agentId === agentId) ?? null
      const snapshotProject = localProjectList.find(project =>
        project.agentId === agentId && project.projectId === projectId) ?? null
      const snapshotAccess = !isProject
        ? null
        : local.phase === 'error'
          ? 'UNAVAILABLE'
          : local.phase !== 'ready'
            ? null
            : local.enabled === false
              ? 'UNAVAILABLE'
              : snapshotAgent === null
                ? 'FORBIDDEN'
                : (snapshotAgent.status === 'OFFLINE'
                    || snapshotAgent.status === 'UNAVAILABLE')
                  ? snapshotAgent.status
                  : snapshotProject === null ? 'PROJECT_GONE' : null
      const snapshotAccessRef = useRef(null)
      snapshotAccessRef.current = snapshotAccess

      function stale(kind, token, key) {
        return tokens.current[kind] !== token || selectionRef.current !== key
      }

      async function fetchDetail(preserve, key, target) {
        const token = ++tokens.current.detail
        if (!preserve) setDetail({ key, phase: 'loading', data: null, error: null })
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}/projects/${encodeURIComponent(target.projectId)}`,
            abortRef.current?.signal)
          if (stale('detail', token, key)) return
          setDetail({ key, phase: 'ready', data, error: null })
        } catch (error) {
          if (stale('detail', token, key)) return
          setDetail(previous => ({
            key,
            phase: 'error',
            data: preserve && previous.key === key ? previous.data : null,
            error: localErrorDetails(error),
          }))
        }
      }

      async function fetchAgentInfo(preserve, key, target) {
        const token = ++tokens.current.agent
        if (!preserve) setAgentInfo({ key, phase: 'loading', data: null, error: null })
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}`, abortRef.current?.signal)
          if (stale('agent', token, key)) return
          setAgentInfo({ key, phase: 'ready', data, error: null })
        } catch (error) {
          if (stale('agent', token, key)) return
          setAgentInfo(previous => ({
            key,
            phase: 'error',
            data: preserve && previous.key === key ? previous.data : null,
            error: localErrorDetails(error),
          }))
        }
      }

      async function fetchSessions(preserve, key, target) {
        const token = ++tokens.current.sessions
        if (!preserve) {
          setSessions({
            key, phase: 'loading', items: [], nextCursor: null, error: null,
            moreLoading: false, moreError: false,
          })
        }
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}/projects/${encodeURIComponent(target.projectId)}`
              + '/sessions?limit=20', abortRef.current?.signal)
          if (stale('sessions', token, key)) return
          setSessions({
            key,
            phase: 'ready',
            items: Array.isArray(data?.items) ? data.items : [],
            nextCursor: data?.nextCursor ?? null,
            error: null,
            moreLoading: false,
            moreError: false,
          })
        } catch (error) {
          if (stale('sessions', token, key)) return
          setSessions({
            key, phase: 'error', items: [], nextCursor: null,
            error: localErrorDetails(error), moreLoading: false, moreError: false,
          })
        }
      }

      async function fetchTodos(stateParam, preserve, key, target) {
        const token = ++tokens.current.todos
        if (!preserve) {
          setTodos({
            key, phase: 'loading', items: [], nextCursor: null, error: null,
            moreLoading: false, moreError: false,
          })
        }
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}/projects/${encodeURIComponent(target.projectId)}`
              + `/todos?state=${encodeURIComponent(stateParam)}&limit=20`,
            abortRef.current?.signal)
          if (stale('todos', token, key)) return
          setTodos({
            key,
            phase: 'ready',
            items: Array.isArray(data?.items) ? data.items : [],
            nextCursor: data?.nextCursor ?? null,
            error: null,
            moreLoading: false,
            moreError: false,
          })
        } catch (error) {
          if (stale('todos', token, key)) return
          setTodos({
            key, phase: 'error', items: [], nextCursor: null,
            error: localErrorDetails(error), moreLoading: false, moreError: false,
          })
        }
      }

      useEffect(() => {
        refreshToken.current += 1
        refreshingRef.current = false
        setRefreshing(false)
        wasSnapshotDown.current = false
        if (selectionKey === null) {
          if (abortRef.current !== null) {
            abortRef.current.abort()
            abortRef.current = null
          }
          return undefined
        }
        if (abortRef.current !== null) abortRef.current.abort()
        const controller = new AbortController()
        abortRef.current = controller
        setExpandedEvents({})
        setTodoState('OPEN')
        if (selection?.kind === 'project' && snapshotAccess === null) {
          void fetchDetail(false, selectionKey, selection)
          void fetchAgentInfo(false, selectionKey, selection)
          void fetchSessions(false, selectionKey, selection)
          void fetchTodos('OPEN', false, selectionKey, selection)
        } else if (selection?.kind === 'offline') {
          void fetchAgentInfo(false, selectionKey, selection)
        }
        return () => {
          tokens.current.detail += 1
          tokens.current.agent += 1
          tokens.current.sessions += 1
          tokens.current.todos += 1
          if (abortRef.current !== null) {
            abortRef.current.abort()
            abortRef.current = null
          }
        }
      }, [selectionKey])

      // 后台轮询发现 Agent 离线/不可用、边撤销、项目移除或 /projects 失败：
      // 立即隐藏并清掉旧详情/会话/待办；恢复可读后自动重新读取，避免把旧数据当作在线数据。
      useEffect(() => {
        if (!isProject || selectionKey === null) return
        if (local.phase !== 'ready' && local.phase !== 'error') return
        if (snapshotAccess !== null) {
          wasSnapshotDown.current = true
          tokens.current.detail += 1
          tokens.current.agent += 1
          tokens.current.sessions += 1
          tokens.current.todos += 1
          if (abortRef.current !== null) {
            abortRef.current.abort()
            abortRef.current = null
          }
          setDetail({ key: selectionKey, phase: 'idle', data: null, error: null })
          setAgentInfo({ key: selectionKey, phase: 'idle', data: null, error: null })
          setSessions({
            key: selectionKey, phase: 'idle', items: [], nextCursor: null, error: null,
            moreLoading: false, moreError: false,
          })
          setTodos({
            key: selectionKey, phase: 'idle', items: [], nextCursor: null, error: null,
            moreLoading: false, moreError: false,
          })
          return
        }
        if (local.phase === 'ready' && wasSnapshotDown.current) {
          if (refreshingRef.current) return
          wasSnapshotDown.current = false
          if (abortRef.current !== null) abortRef.current.abort()
          abortRef.current = new AbortController()
          void fetchDetail(false, selectionKey, selection)
          void fetchAgentInfo(false, selectionKey, selection)
          void fetchSessions(false, selectionKey, selection)
          void fetchTodos(todoState, false, selectionKey, selection)
        }
      }, [local.phase, snapshotAccess, selectionKey])

      async function refreshAll() {
        if (refreshingRef.current) return
        const target = selectionValueRef.current
        const key = selectionRef.current
        if (target === null || target === undefined || key === null) return
        const token = ++refreshToken.current
        refreshingRef.current = true
        setRefreshing(true)
        if (abortRef.current === null) abortRef.current = new AbortController()
        try {
          const jobs = []
          if (typeof localAgent?.actions?.refreshProjects === 'function') {
            jobs.push(Promise.resolve(localAgent.actions.refreshProjects()))
          }
          if (target.kind === 'project') {
            jobs.push(fetchDetail(true, key, target))
            jobs.push(fetchAgentInfo(true, key, target))
            jobs.push(fetchSessions(true, key, target))
            jobs.push(fetchTodos(todoState, true, key, target))
          } else if (target.kind === 'offline') {
            jobs.push(fetchAgentInfo(true, key, target))
          }
          await Promise.allSettled(jobs)
        } finally {
          if (refreshToken.current === token) {
            refreshingRef.current = false
            setRefreshing(false)
            if (snapshotAccessRef.current === null) wasSnapshotDown.current = false
          }
        }
      }

      async function loadMoreSessions() {
        const current = sessions.key === selectionKey ? sessions : null
        if (current === null || current.phase !== 'ready' || current.nextCursor === null
            || current.moreLoading) return
        const key = selectionKey
        const target = selection
        const token = tokens.current.sessions
        const cursor = current.nextCursor
        setSessions(previous => previous.key === key
          ? { ...previous, moreLoading: true, moreError: false } : previous)
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}/projects/${encodeURIComponent(target.projectId)}`
              + `/sessions?${new URLSearchParams({ limit: '20', cursor })}`,
            abortRef.current?.signal)
          if (stale('sessions', token, key)) return
          setSessions(previous => {
            if (previous.key !== key) return previous
            const existing = new Set(previous.items.map(item => item.sessionId))
            const appended = (Array.isArray(data?.items) ? data.items : [])
              .filter(item => !existing.has(item.sessionId))
            return {
              ...previous,
              items: [...previous.items, ...appended],
              nextCursor: data?.nextCursor ?? null,
              moreLoading: false,
              moreError: false,
            }
          })
        } catch (error) {
          if (stale('sessions', token, key)) return
          setSessions(previous => previous.key === key
            ? { ...previous, moreLoading: false,
              moreError: error?.code || 'E_LOCAL_AGENT_UNAVAILABLE' } : previous)
        }
      }

      async function loadMoreTodos() {
        const current = todos.key === selectionKey ? todos : null
        if (current === null || current.phase !== 'ready' || current.nextCursor === null
            || current.moreLoading) return
        const key = selectionKey
        const target = selection
        const stateParam = todoState
        const token = tokens.current.todos
        const cursor = current.nextCursor
        setTodos(previous => previous.key === key
          ? { ...previous, moreLoading: true, moreError: false } : previous)
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}/projects/${encodeURIComponent(target.projectId)}`
              + `/todos?${new URLSearchParams({ state: stateParam, limit: '20', cursor })}`,
            abortRef.current?.signal)
          if (stale('todos', token, key)) return
          setTodos(previous => {
            if (previous.key !== key) return previous
            const existing = new Set(previous.items.map(item => item.todoId))
            const appended = (Array.isArray(data?.items) ? data.items : [])
              .filter(item => !existing.has(item.todoId))
            return {
              ...previous,
              items: [...previous.items, ...appended],
              nextCursor: data?.nextCursor ?? null,
              moreLoading: false,
              moreError: false,
            }
          })
        } catch (error) {
          if (stale('todos', token, key)) return
          setTodos(previous => previous.key === key
            ? { ...previous, moreLoading: false,
              moreError: error?.code || 'E_LOCAL_AGENT_UNAVAILABLE' } : previous)
        }
      }

      function switchTodoState(nextState) {
        if (nextState === todoState || selection?.kind !== 'project' || selectionKey === null) return
        setTodoState(nextState)
        void fetchTodos(nextState, false, selectionKey, selection)
      }

      if (selection === null || selection === undefined || selectionKey === null) {
        return h('div', { className: 'mw-page mw-local-page' }, [
          h(PageHeader, { key: 'header', title: '本地项目', actions: [] }),
          h('div', { key: 'empty', className: 'mw-local-empty' }, '请从项目列表选择本地项目。'),
        ])
      }

      const currentDetail = detail.key === selectionKey
        ? detail : { key: selectionKey, phase: 'loading', data: null, error: null }
      const currentAgentInfo = agentInfo.key === selectionKey
        ? agentInfo : { key: selectionKey, phase: 'loading', data: null, error: null }

      const headerFor = options => h(PageHeader, {
        key: 'header',
        title: h('span', { className: 'mw-local-title-row' }, [
          h('span', { key: 'title', className: 'mw-local-title-text', title: options.title },
            options.title),
          options.archived
            ? h('span', { key: 'archived', className: 'mw-local-pill is-neutral' }, '已归档')
            : null,
        ]),
        subtitle: options.subtitle,
        actions: [
          h('span', { key: 'readonly', className: 'mw-local-pill is-readonly' }, '只读'),
          h('button', {
            key: 'refresh',
            type: 'button',
            className: 'mw-button',
            disabled: refreshing,
            onClick: () => { void refreshAll() },
          }, refreshing ? '正在刷新…' : '刷新'),
        ],
      })

      const currentSessions = sessions.key === selectionKey
        ? sessions : {
          key: selectionKey, phase: 'loading', items: [], nextCursor: null, error: null,
          moreLoading: false, moreError: false,
        }
      const currentTodos = todos.key === selectionKey
        ? todos : {
          key: selectionKey, phase: 'loading', items: [], nextCursor: null, error: null,
          moreLoading: false, moreError: false,
        }
      const blockErrors = [currentSessions.error, currentTodos.error]
        .filter(error => error !== null && error !== undefined)
      const pageErrors = [currentDetail.error, currentAgentInfo.error, ...blockErrors]
        .filter(error => error !== null && error !== undefined)
      const pageForbidden = pageErrors.some(error =>
        error.code === 'E_LOCAL_AGENT_FORBIDDEN')
      // 仅初次读取区块的 403/离线/不可用升级整页；加载更多失败留在区块内重试。
      const pageOfflineOrUnavailable = pageErrors.find(error =>
        error.code === 'E_LOCAL_AGENT_OFFLINE'
          || error.code === 'E_LOCAL_AGENT_UNAVAILABLE'
          || error.code === 'E_LOCAL_AGENT_DISABLED') ?? null
      const errorAgent = currentDetail.error?.agent || currentAgentInfo.error?.agent
        || blockErrors.find(error => error.agent)?.agent || null
      const liveAgent = currentDetail.phase === 'ready' ? currentDetail.data?.agent : null
      const infoAgent = localAgentInfoFromData(currentAgentInfo.data)
      const fallbackStatus = pageOfflineOrUnavailable?.code === 'E_LOCAL_AGENT_OFFLINE'
        ? 'OFFLINE' : 'UNAVAILABLE'
      const agent = errorAgent || liveAgent || infoAgent || snapshotAgent || {
        agentId, agentName: '本地 Agent', status: fallbackStatus,
      }
      const agentStatus = agent.status === 'OFFLINE' || agent.status === 'UNAVAILABLE'
        ? agent.status : 'CONNECTED'
      const agentName = agent.agentName || '本地 Agent'

      const agentInfoBlock = (showCapabilities, override = null) => {
        const blockStatus = override?.status || agentStatus
        const blockName = override?.agentName || agentName
        const lines = [
          h('div', { key: 'label', className: 'mw-local-info-label' }, '本地 Agent'),
          h('div', { key: 'status', className: 'mw-local-info-status' }, [
            h('span', {
              key: 'dot',
              className: `mw-local-status-dot ${localStatusClass(blockStatus)}`,
              'aria-hidden': 'true',
            }),
            h('span', {
              key: 'text',
              title: `本地 Agent：${blockName} · ${localStatusLabel(blockStatus)}`,
            }, `${blockName} · ${localStatusLabel(blockStatus)}`),
          ]),
        ]
        if (showCapabilities && blockStatus === 'CONNECTED') {
          if (currentAgentInfo.phase === 'error'
              || (currentAgentInfo.phase === 'ready'
                && currentAgentInfo.data?.capabilities?.available !== true)) {
            lines.push(h('div', {
              key: 'capability',
              className: 'mw-local-capability mw-local-capability-error',
            }, [
              h('span', { key: 'text' }, '能力信息暂不可用'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button mw-button-ghost mw-local-inline-retry',
                onClick: () => {
                  if (selectionKey !== null) {
                    void fetchAgentInfo(true, selectionKey, selection)
                  }
                },
              }, '重试'),
            ]))
          } else if (currentAgentInfo.phase === 'ready') {
            const caps = currentAgentInfo.data?.capabilities
            const items = Array.isArray(caps?.items) ? caps.items : []
            const order = ['project', 'session', 'todo']
            const labels = order
              .map(key => (items.includes(key)
                ? (key === 'project' ? '项目' : key === 'session' ? '会话' : '待办') : null))
              .filter(Boolean)
            lines.push(h('div', { key: 'capability', className: 'mw-local-capability' },
              labels.length === 0 ? '能力：无可用只读操作' : `能力：${labels.join(' · ')}`))
          }
        }
        return h('div', { key: 'agent-info', className: 'mw-local-info-block' }, lines)
      }

      const statusPage = (status, extraAgent) => {
        const pageAgent = extraAgent || agent
        const pageStatus = status === 'OFFLINE' ? 'OFFLINE' : 'UNAVAILABLE'
        const info = h('div', { key: 'agent-info', className: 'mw-local-info-block' }, [
          h('div', { key: 'label', className: 'mw-local-info-label' }, '本地 Agent'),
          h('div', { key: 'status', className: 'mw-local-info-status' }, [
            h('span', {
              key: 'dot',
              className: `mw-local-status-dot ${localStatusClass(pageStatus)}`,
              'aria-hidden': 'true',
            }),
            h('span', {
              key: 'text',
              title: `本地 Agent：${pageAgent?.agentName || '本地 Agent'} · ${localStatusLabel(pageStatus)}`,
            }, `${pageAgent?.agentName || '本地 Agent'} · ${localStatusLabel(pageStatus)}`),
          ]),
        ])
        return h('div', { className: 'mw-page mw-local-page' }, [
          headerFor({ title: '本地项目' }),
          info,
          h('div', { key: 'status-note', className: 'mw-local-status-note' },
            pageStatus === 'OFFLINE'
              ? '本地 Agent 当前离线，暂时无法读取项目和会话。'
              : '本地 Agent 暂时不可用，请稍后重试。'),
        ])
      }

      const forbiddenPage = () => h('div', { className: 'mw-page mw-local-page' }, [
        headerFor({ title: '本地项目' }),
        h('div', { key: 'forbidden', className: 'mw-local-empty' }, [
          h('div', { key: 'title', className: 'mw-local-empty-title' },
            '这个本地 Agent 不可用或不属于当前账号。'),
          h('div', { key: 'hint', className: 'mw-local-empty-hint' },
            '请返回列表刷新后重试。'),
        ]),
      ])

      if (isOffline) {
        if (currentAgentInfo.error?.code === 'E_LOCAL_AGENT_FORBIDDEN'
            || (local.phase === 'ready' && local.enabled !== false && snapshotAgent === null)) {
          return forbiddenPage()
        }
        if (local.phase === 'error') {
          return statusPage('UNAVAILABLE', currentAgentInfo.data
            ? localAgentInfoFromData(currentAgentInfo.data) : errorAgent)
        }
        const infoStatus = currentAgentInfo.phase === 'ready'
          ? currentAgentInfo.data?.status : null
        const snapshotStatus = local.phase === 'ready' && snapshotAgent !== null
          ? (snapshotAgent.status === 'OFFLINE' || snapshotAgent.status === 'UNAVAILABLE')
            ? snapshotAgent.status
            : snapshotAgent.status === 'CONNECTED' ? 'CONNECTED' : null
          : null
        const offlineStatus = snapshotStatus !== null
          ? snapshotStatus
          : infoStatus === 'OFFLINE'
            ? 'OFFLINE'
            : infoStatus === 'CONNECTED' || infoStatus === 'ONLINE'
              ? 'CONNECTED'
              : (local.phase === 'ready' && snapshotAgent === null
                  && currentAgentInfo.phase !== 'loading')
                ? 'UNAVAILABLE'
                : agent.status === 'OFFLINE'
                  ? 'OFFLINE'
                  : agent.status === 'CONNECTED' ? 'CONNECTED' : 'UNAVAILABLE'
        if (currentAgentInfo.phase === 'error'
            && currentAgentInfo.error?.code !== 'E_LOCAL_AGENT_OFFLINE'
            && currentAgentInfo.error?.code !== 'E_LOCAL_AGENT_UNAVAILABLE'
            && currentAgentInfo.error?.code !== 'E_LOCAL_AGENT_DISABLED') {
          return statusPage('UNAVAILABLE', snapshotAgent || errorAgent)
        }
        if (offlineStatus === 'CONNECTED') {
          return h('div', { className: 'mw-page mw-local-page' }, [
            headerFor({ title: '本地项目' }),
            agentInfoBlock(false, {
              status: 'CONNECTED',
              agentName: snapshotAgent?.agentName || infoAgent?.agentName || agentName,
            }),
            h('div', { key: 'status-note', className: 'mw-local-status-note' },
              '本地 Agent 当前已在线，请从项目列表打开项目和会话。'),
          ])
        }
        return statusPage(offlineStatus, currentAgentInfo.data
          ? localAgentInfoFromData(currentAgentInfo.data) : snapshotAgent || errorAgent)
      }

      const projectErrorPage = () => h('div', { className: 'mw-page mw-local-page' }, [
        headerFor({ title: '本地项目' }),
        h('div', { key: 'error', className: 'mw-local-empty mw-error' }, [
          h('div', { key: 'title', className: 'mw-local-empty-title' }, '无法读取项目。'),
          h('button', {
            key: 'retry',
            type: 'button',
            className: 'mw-button',
            onClick: () => { void refreshAll() },
          }, '重试'),
        ]),
      ])
      if (pageForbidden || snapshotAccess === 'FORBIDDEN') {
        return forbiddenPage()
      }
      if (snapshotAccess === 'OFFLINE' || snapshotAccess === 'UNAVAILABLE') {
        return statusPage(snapshotAccess, snapshotAgent)
      }
      if (snapshotAccess === 'PROJECT_GONE') {
        return projectErrorPage()
      }
      if (pageOfflineOrUnavailable !== null) {
        const status = pageOfflineOrUnavailable.code === 'E_LOCAL_AGENT_OFFLINE'
          ? 'OFFLINE' : 'UNAVAILABLE'
        return statusPage(status, pageOfflineOrUnavailable.agent || snapshotAgent)
      }
      if (currentDetail.phase === 'loading' || currentDetail.phase === 'idle') {
        return h('div', { className: 'mw-page mw-local-page' }, [
          headerFor({ title: '本地项目' }),
          h('div', { key: 'loading', className: 'mw-local-empty' }, '正在读取项目…'),
        ])
      }
      if (currentDetail.phase === 'error') {
        return projectErrorPage()
      }

      const project = currentDetail.phase === 'ready' ? currentDetail.data?.project : null
      const titleText = project?.title || snapshotProject?.title || '未命名'
      const archived = project?.archived === true
        || (project === null && snapshotProject?.archived === true)
      const updatedText = localFormatTime(project?.updatedAt)
      const description = typeof project?.description === 'string' && project.description.trim() !== ''
        ? project.description : ''
      const sessionsBlock = h('div', { key: 'sessions', className: 'mw-local-section' }, [
        h('div', { key: 'head', className: 'mw-local-section-head' }, [
          h('h2', { key: 'title' }, '会话'),
          h('div', { key: 'actions', className: 'mw-local-section-actions' }, [
            currentSessions.phase === 'ready' && currentSessions.nextCursor !== null
              ? h('button', {
                key: 'more',
                type: 'button',
                className: 'mw-button mw-button-ghost',
                disabled: currentSessions.moreLoading,
                onClick: () => { void loadMoreSessions() },
              }, currentSessions.moreLoading ? '正在加载…' : '加载更多')
              : null,
          ]),
        ]),
        currentSessions.phase === 'loading' || currentSessions.phase === 'idle'
          ? h('div', { key: 'loading', className: 'mw-hint' }, '正在读取会话…')
          : currentSessions.phase === 'error'
            ? h('div', { key: 'error', className: 'mw-hint mw-error mw-local-block-error' }, [
              h('span', { key: 'text' }, '无法读取项目会话。'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button',
                onClick: () => {
                  if (selectionKey !== null) void fetchSessions(false, selectionKey, selection)
                },
              }, '重试'),
            ])
            : currentSessions.items.length === 0
              ? h('div', { key: 'empty', className: 'mw-hint' }, '这个项目还没有会话。')
              : h('div', { key: 'list', className: 'mw-local-card-list' },
                currentSessions.items.map(session => {
                  const sessionTitle = session.title || '未命名会话'
                  const lastTurn = session.lastTurn
                  const previewText = lastTurn !== null && lastTurn !== undefined
                    && typeof lastTurn.finalTextPreview === 'string'
                    ? lastTurn.finalTextPreview : ''
                  const preview = previewText !== ''
                    ? `最后处理：${previewText}` : '还没有处理记录。'
                  const activeText = localFormatTime(session.lastActiveAt)
                  return h('button', {
                    key: session.sessionId,
                    type: 'button',
                    className: 'mw-local-card mw-local-card-button mw-local-session-card',
                    onClick: () => {
                      localAgent?.actions?.selectLocalSession(agentId, projectId, session.sessionId)
                    },
                  }, [
                    h('div', { key: 'top', className: 'mw-local-card-row' }, [
                      h('span', {
                        key: 'title',
                        className: 'mw-local-card-title',
                        title: sessionTitle,
                      }, sessionTitle),
                      h('span', { key: 'role', className: 'mw-local-pill is-neutral' },
                        localRoleLabel(session.role)),
                      localSessionStatusElement(session),
                    ]),
                    h('div', {
                      key: 'preview',
                      className: 'mw-local-card-preview mw-local-oneline',
                      title: preview,
                    }, preview),
                    activeText === ''
                      ? null
                      : h('div', { key: 'meta', className: 'mw-local-card-meta' },
                        `最近活动 ${activeText}`),
                  ])
                })),
        currentSessions.phase === 'ready' && currentSessions.moreError
          ? h('div', { key: 'more-error', className: 'mw-local-more-error' }, [
            h('span', { key: 'text' }, '无法加载更多，请重试。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button mw-button-ghost',
              onClick: () => { void loadMoreSessions() },
            }, '重试'),
          ])
          : null,
      ])

      const todoStateLabel = state => {
        switch (state) {
          case 'OPEN': return '待处理'
          case 'RESOLVED': return '已完成'
          case 'EXPIRED': return '已过期'
          case 'CANCELLED': return '已取消'
          default: return state || '待处理'
        }
      }
      const todoStateClass = state => {
        if (state === 'OPEN') return 'is-warn'
        if (state === 'RESOLVED') return 'is-success'
        return 'is-neutral'
      }
      const todosBlock = h('div', { key: 'todos', className: 'mw-local-section' }, [
        h('div', { key: 'head', className: 'mw-local-section-head' }, [
          h('h2', { key: 'title' }, '待办'),
          h('div', { key: 'actions', className: 'mw-local-section-actions' }, [
            h('div', {
              key: 'filter',
              className: 'mw-segmented mw-local-todo-filter',
              role: 'tablist',
              'aria-label': '待办筛选',
            }, [
              h('button', {
                key: 'open',
                type: 'button',
                role: 'tab',
                'aria-selected': todoState === 'OPEN' ? 'true' : 'false',
                className: todoState === 'OPEN' ? 'is-active' : undefined,
                onClick: () => switchTodoState('OPEN'),
              }, '待处理'),
              h('button', {
                key: 'all',
                type: 'button',
                role: 'tab',
                'aria-selected': todoState === 'all' ? 'true' : 'false',
                className: todoState === 'all' ? 'is-active' : undefined,
                onClick: () => switchTodoState('all'),
              }, '全部'),
            ]),
            currentTodos.phase === 'ready' && currentTodos.nextCursor !== null
              ? h('button', {
                key: 'more',
                type: 'button',
                className: 'mw-button mw-button-ghost',
                disabled: currentTodos.moreLoading,
                onClick: () => { void loadMoreTodos() },
              }, currentTodos.moreLoading ? '正在加载…' : '加载更多')
              : null,
          ]),
        ]),
        currentTodos.phase === 'loading' || currentTodos.phase === 'idle'
          ? h('div', { key: 'loading', className: 'mw-hint' }, '正在读取待办…')
          : currentTodos.phase === 'error'
            ? h('div', { key: 'error', className: 'mw-hint mw-error mw-local-block-error' }, [
              h('span', { key: 'text' }, '无法读取待办。'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button',
                onClick: () => {
                  if (selectionKey !== null) {
                    void fetchTodos(todoState, false, selectionKey, selection)
                  }
                },
              }, '重试'),
            ])
            : currentTodos.items.length === 0
              ? h('div', { key: 'empty', className: 'mw-hint' },
                todoState === 'OPEN' ? '没有待处理事项。' : '还没有待办。')
              : h('div', { key: 'list', className: 'mw-local-card-list' },
                currentTodos.items.map(todo => {
                  const stateLabel = todoStateLabel(todo.state)
                  const body = typeof todo.body === 'string' ? todo.body.trim() : ''
                  const createdText = localFormatTime(todo.createdAt)
                  const todoProjectName = project?.title || snapshotProject?.title || ''
                  const todoSession = currentSessions.phase === 'ready'
                    ? currentSessions.items.find(session => session.sessionId === todo.sessionId)
                    : null
                  const todoSessionName = todoSession ? (todoSession.title || '未命名会话') : ''
                  const nameSuffix = todoProjectName !== '' && todoSessionName !== ''
                    ? ` · ${todoProjectName} / ${todoSessionName}` : ''
                  return h('div', {
                    key: todo.todoId,
                    className: 'mw-local-card mw-local-todo-card',
                  }, [
                    h('div', { key: 'top', className: 'mw-local-card-row' }, [
                      h('span', {
                        key: 'title',
                        className: 'mw-local-card-title mw-local-clamp-2',
                        title: todo.title || '',
                      }, todo.title || '未命名'),
                      h('span', {
                        key: 'state',
                        className: `mw-local-pill ${todoStateClass(todo.state)}`,
                      }, stateLabel),
                    ]),
                    body === ''
                      ? null
                      : h('div', {
                        key: 'body',
                        className: 'mw-local-card-preview mw-local-clamp-2',
                        title: body,
                      }, body),
                    createdText === ''
                      ? null
                      : h('div', { key: 'meta', className: 'mw-local-card-meta' },
                        `创建于 ${createdText}${nameSuffix}`),
                  ])
                })),
        currentTodos.phase === 'ready' && currentTodos.moreError
          ? h('div', { key: 'more-error', className: 'mw-local-more-error' }, [
            h('span', { key: 'text' }, '无法加载更多，请重试。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button mw-button-ghost',
              onClick: () => { void loadMoreTodos() },
            }, '重试'),
          ])
          : null,
      ])

      return h('div', { className: 'mw-page mw-local-page' }, [
        headerFor({
          title: titleText,
          archived,
          subtitle: updatedText === '' ? undefined : `更新于 ${updatedText}`,
        }),
        h('div', {
          key: 'description',
          className: `mw-local-description${description === '' ? ' is-muted' : ''}`,
          title: description === '' ? undefined : description,
        }, description === '' ? '暂无说明' : description),
        agentInfoBlock(true),
        sessionsBlock,
        todosBlock,
      ])
    }

    function LocalSessionPage(props) {
      const localAgent = props.localAgent
      const localStore = localAgent?.store ?? EMPTY_LOCAL_STORE
      const local = useSyncExternalStore(localStore.subscribe, localStore.getSnapshot)
      const selection = local.selected
      const isSession = selection?.kind === 'session'
      const selectionKey = isSession
        ? `session:${selection.agentId}:${selection.projectId}:${selection.sessionId}` : null
      const agentId = selection?.agentId ?? ''
      const projectId = selection?.projectId ?? ''
      const sessionId = selection?.sessionId ?? ''

      const [sessionState, setSessionState] = useState({
        key: null, phase: 'idle', data: null, error: null,
      })
      const [refreshing, setRefreshing] = useState(false)
      const [expandedResult, setExpandedResult] = useState(false)
      const [expandedEvents, setExpandedEvents] = useState({})
      const [events, setEvents] = useState([])
      const [streamStatus, setStreamStatus] = useState('idle')
      const [streamRetryTick, setStreamRetryTick] = useState(0)
      const tokens = useRef({ session: 0 })
      const refreshToken = useRef(0)
      const refreshingRef = useRef(false)
      const abortRef = useRef(null)
      const selectionRef = useRef(null)
      selectionRef.current = selectionKey
      const selectionValueRef = useRef(null)
      selectionValueRef.current = selection
      const eventsRef = useRef([])
      const wasSnapshotDown = useRef(false)
      const localAgentList = Array.isArray(local.agents) ? local.agents : []
      const localProjectList = Array.isArray(local.projects) ? local.projects : []
      const snapshotAgent = localAgentList.find(agent => agent.agentId === agentId) ?? null
      const snapshotProject = localProjectList.find(project =>
        project.agentId === agentId && project.projectId === projectId) ?? null
      const snapshotAccess = !isSession
        ? null
        : local.phase === 'error'
          ? 'UNAVAILABLE'
          : local.phase !== 'ready'
            ? null
            : local.enabled === false
              ? 'UNAVAILABLE'
              : snapshotAgent === null
                ? 'FORBIDDEN'
                : (snapshotAgent.status === 'OFFLINE'
                    || snapshotAgent.status === 'UNAVAILABLE')
                  ? snapshotAgent.status
                  : snapshotProject === null ? 'PROJECT_GONE' : null
      const snapshotAccessRef = useRef(null)
      snapshotAccessRef.current = snapshotAccess

      function stale(kind, token, key) {
        return tokens.current[kind] !== token || selectionRef.current !== key
      }

      async function fetchSession(preserve, key, target) {
        const token = ++tokens.current.session
        if (!preserve) setSessionState({ key, phase: 'loading', data: null, error: null })
        try {
          const data = await localAgentRequest(
            `/agents/${encodeURIComponent(target.agentId)}`
              + `/sessions/${encodeURIComponent(target.sessionId)}`,
            abortRef.current?.signal)
          if (stale('session', token, key)) return
          setSessionState({ key, phase: 'ready', data, error: null })
        } catch (error) {
          if (stale('session', token, key)) return
          setSessionState(previous => ({
            key,
            phase: 'error',
            data: preserve && previous.key === key ? previous.data : null,
            error: localErrorDetails(error),
          }))
        }
      }

      useEffect(() => {
        refreshToken.current += 1
        refreshingRef.current = false
        setRefreshing(false)
        wasSnapshotDown.current = false
        if (selectionKey === null) {
          if (abortRef.current !== null) {
            abortRef.current.abort()
            abortRef.current = null
          }
          return undefined
        }
        if (abortRef.current !== null) abortRef.current.abort()
        const controller = new AbortController()
        abortRef.current = controller
        eventsRef.current = []
        setEvents([])
        setStreamStatus('idle')
        setExpandedEvents({})
        setExpandedResult(false)
        if (selection?.kind === 'session' && snapshotAccess === null) {
          void fetchSession(false, selectionKey, selection)
        }
        return () => {
          tokens.current.session += 1
          if (abortRef.current !== null) {
            abortRef.current.abort()
            abortRef.current = null
          }
        }
      }, [selectionKey])

      // 后台轮询发现离线/不可用、边撤销、项目移除或 /projects 失败：
      // 隐藏旧会话/结果/事件并关闭 SSE；恢复可读后重新读取。
      useEffect(() => {
        if (!isSession || selectionKey === null) return
        if (local.phase !== 'ready' && local.phase !== 'error') return
        if (snapshotAccess !== null) {
          wasSnapshotDown.current = true
          tokens.current.session += 1
          if (abortRef.current !== null) {
            abortRef.current.abort()
            abortRef.current = null
          }
          eventsRef.current = []
          setEvents([])
          setStreamStatus('idle')
          setSessionState({ key: selectionKey, phase: 'idle', data: null, error: null })
          return
        }
        if (local.phase === 'ready' && wasSnapshotDown.current) {
          if (refreshingRef.current) return
          wasSnapshotDown.current = false
          if (abortRef.current !== null) abortRef.current.abort()
          abortRef.current = new AbortController()
          void fetchSession(false, selectionKey, selection)
        }
      }, [local.phase, snapshotAccess, selectionKey])

      async function refreshAll() {
        if (refreshingRef.current) return
        const target = selectionValueRef.current
        const key = selectionRef.current
        if (target === null || target === undefined || key === null) return
        const token = ++refreshToken.current
        refreshingRef.current = true
        setRefreshing(true)
        if (abortRef.current === null) abortRef.current = new AbortController()
        try {
          const jobs = []
          if (typeof localAgent?.actions?.refreshProjects === 'function') {
            jobs.push(Promise.resolve(localAgent.actions.refreshProjects()))
          }
          if (target.kind === 'session') jobs.push(fetchSession(true, key, target))
          await Promise.allSettled(jobs)
        } finally {
          if (refreshToken.current === token) {
            refreshingRef.current = false
            setRefreshing(false)
            if (snapshotAccessRef.current === null) wasSnapshotDown.current = false
          }
        }
      }

      useEffect(() => {
        if (selectionKey === null || selection?.kind !== 'session') return undefined
        if (snapshotAccess !== null) return undefined
        const current = sessionState.key === selectionKey ? sessionState : null
        const detailAgentStatus = current?.data?.agent?.status
        if (current === null || current.phase !== 'ready'
            || detailAgentStatus === 'OFFLINE' || detailAgentStatus === 'UNAVAILABLE') {
          return undefined
        }
        let stopped = false
        let source = null
        let timer = null
        let attempt = 0
        let lastSeq = eventsRef.current.reduce(
          (max, item) => Math.max(max, Number(item.sequence) || 0), 0)
        const closeSource = () => {
          if (source !== null) {
            const currentSource = source
            source = null
            try {
              currentSource.close()
            } catch {
              // ignore
            }
          }
        }
        const scheduleReconnect = () => {
          attempt += 1
          const delay = Math.min(10000, 1000 * (2 ** Math.min(attempt - 1, 3)))
          timer = setTimeout(() => {
            timer = null
            if (!stopped) connect()
          }, delay)
        }
        const connect = () => {
          if (stopped) return
          if (typeof window === 'undefined' || typeof window.EventSource !== 'function') {
            setStreamStatus('error')
            return
          }
          let connOpened = false
          const es = new window.EventSource(
            localAgentStreamUrl(agentId, sessionId, lastSeq))
          source = es
          es.onopen = () => {
            if (stopped || source !== es) return
            connOpened = true
            // 不在 open 时清零退避计数：已打开的流若持续 portal-error/断线，
            // 只有收到新的合法事件才代表连接稳定，避免固定 1 秒无限重连。
            setStreamStatus('live')
          }
          es.addEventListener('event', raw => {
            if (stopped || source !== es) return
            let data
            try {
              data = JSON.parse(raw?.data)
            } catch {
              return
            }
            const sequence = Number(data?.sequence)
            if (!Number.isFinite(sequence) || sequence < 0) return
            if (sequence > lastSeq) {
              lastSeq = sequence
              attempt = 0
            }
            setEvents(previous => {
              if (previous.some(item => Number(item.sequence) === sequence)) return previous
              const next = [...previous, data].sort(
                (left, right) => Number(left.sequence) - Number(right.sequence))
              eventsRef.current = next
              return next
            })
          })
          es.addEventListener('portal-error', raw => {
            if (stopped || source !== es) return
            let payload = {}
            try {
              payload = JSON.parse(raw?.data)
            } catch {
              payload = {}
            }
            closeSource()
            if (payload?.retryable === false) {
              setStreamStatus('error')
              return
            }
            setStreamStatus('reconnecting')
            scheduleReconnect()
          })
          es.onerror = () => {
            if (stopped || source !== es) return
            closeSource()
            // 初次连接或自动重连实例在 open 前失败：按界面权威落到「事件流暂不可用」+ 手动重试。
            if (!connOpened) {
              setStreamStatus('error')
              return
            }
            setStreamStatus('reconnecting')
            scheduleReconnect()
          }
        }
        setStreamStatus(eventsRef.current.length > 0 ? 'reconnecting' : 'connecting')
        connect()
        return () => {
          stopped = true
          if (timer !== null) {
            clearTimeout(timer)
            timer = null
          }
          closeSource()
        }
      }, [selectionKey, sessionState.key, sessionState.phase, streamRetryTick,
        snapshotAccess])

      if (selection === null || selection === undefined || selectionKey === null) {
        return h('div', { className: 'mw-local-session-shell' }, [
          h('div', { key: 'bar', className: 'mw-local-context-bar' }, [
            h('span', { key: 'status', className: 'mw-local-context-status' },
              h('span', { className: 'mw-local-status-dot is-unavailable' })),
            h('span', { key: 'readonly', className: 'mw-local-pill is-readonly' }, '只读'),
          ]),
          h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
            h('div', { key: 'empty', className: 'mw-local-empty' }, '请从项目列表选择本地会话。'),
          ]),
        ])
      }

      const current = sessionState.key === selectionKey
        ? sessionState : { key: selectionKey, phase: 'loading', data: null, error: null }
      const forbidden = current.error?.code === 'E_LOCAL_AGENT_FORBIDDEN'
      const errorAgent = current.error?.agent || null
      const responseAgent = current.phase === 'ready' ? current.data?.agent : null
      const agent = forbidden || snapshotAccess === 'FORBIDDEN'
        ? { agentId, agentName: '本地 Agent', status: 'UNAVAILABLE' }
        : snapshotAccess === 'OFFLINE' || snapshotAccess === 'UNAVAILABLE'
          ? {
            agentId,
            agentName: snapshotAgent?.agentName || '本地 Agent',
            status: snapshotAccess,
          }
          : snapshotAccess === 'PROJECT_GONE'
            ? {
              agentId,
              agentName: snapshotAgent?.agentName || '本地 Agent',
              status: 'CONNECTED',
            }
            : errorAgent || responseAgent || snapshotAgent || {
              agentId, agentName: '本地 Agent', status: 'UNAVAILABLE',
            }
      const agentStatus = agent.status === 'OFFLINE' || agent.status === 'UNAVAILABLE'
        ? agent.status : 'CONNECTED'
      const agentName = agent.agentName || '本地 Agent'

      const contextBar = h('div', { key: 'bar', className: 'mw-local-context-bar' }, [
        h('span', { key: 'status', className: 'mw-local-context-status' }, [
          h('span', {
            key: 'dot',
            className: `mw-local-status-dot ${localStatusClass(agentStatus)}`,
            'aria-hidden': 'true',
          }),
          h('span', { key: 'text', title: `本地 Agent：${agentName} · ${localStatusLabel(agentStatus)}` },
            `${agentName} · ${localStatusLabel(agentStatus)}`),
        ]),
        h('span', { key: 'readonly', className: 'mw-local-pill is-readonly' }, '只读'),
      ])

      if (forbidden || snapshotAccess === 'FORBIDDEN') {
        return h('div', { className: 'mw-local-session-shell' }, [
          contextBar,
          h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
            h('div', { key: 'forbidden', className: 'mw-local-empty' }, [
              h('div', { key: 'title', className: 'mw-local-empty-title' },
                '这个本地 Agent 不可用或不属于当前账号。'),
              h('div', { key: 'hint', className: 'mw-local-empty-hint' },
                '请返回列表刷新后重试。'),
            ]),
          ]),
        ])
      }
      if (snapshotAccess === 'OFFLINE' || snapshotAccess === 'UNAVAILABLE') {
        const offline = snapshotAccess === 'OFFLINE'
        return h('div', { className: 'mw-local-session-shell' }, [
          contextBar,
          h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
            h('div', { key: 'note', className: 'mw-local-status-note' },
              offline
                ? '本地 Agent 当前离线，暂时无法读取项目和会话。'
                : '本地 Agent 暂时不可用，请稍后重试。'),
            h('div', { key: 'actions', className: 'mw-local-status-actions' }, [
              h('button', {
                key: 'refresh',
                type: 'button',
                className: 'mw-button',
                disabled: refreshing,
                onClick: () => { void refreshAll() },
              }, refreshing ? '正在刷新…' : '刷新'),
            ]),
          ]),
        ])
      }
      if (snapshotAccess === 'PROJECT_GONE') {
        return h('div', { className: 'mw-local-session-shell' }, [
          contextBar,
          h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
            h('div', { key: 'error', className: 'mw-local-empty mw-error' }, [
              h('div', { key: 'title', className: 'mw-local-empty-title' }, '无法读取会话。'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button',
                onClick: () => { void refreshAll() },
              }, '重试'),
            ]),
          ]),
        ])
      }
      if (current.error?.code === 'E_LOCAL_AGENT_OFFLINE'
          || current.error?.code === 'E_LOCAL_AGENT_UNAVAILABLE'
          || current.error?.code === 'E_LOCAL_AGENT_DISABLED') {
        const offline = current.error.code === 'E_LOCAL_AGENT_OFFLINE'
        return h('div', { className: 'mw-local-session-shell' }, [
          contextBar,
          h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
            h('div', { key: 'note', className: 'mw-local-status-note' },
              offline
                ? '本地 Agent 当前离线，暂时无法读取项目和会话。'
                : '本地 Agent 暂时不可用，请稍后重试。'),
            h('div', { key: 'actions', className: 'mw-local-status-actions' }, [
              h('button', {
                key: 'refresh',
                type: 'button',
                className: 'mw-button',
                disabled: refreshing,
                onClick: () => { void refreshAll() },
              }, refreshing ? '正在刷新…' : '刷新'),
            ]),
          ]),
        ])
      }
      if (current.phase === 'error') {
        return h('div', { className: 'mw-local-session-shell' }, [
          contextBar,
          h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
            h('div', { key: 'error', className: 'mw-local-empty mw-error' }, [
              h('div', { key: 'title', className: 'mw-local-empty-title' }, '无法读取会话。'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button',
                onClick: () => { void refreshAll() },
              }, '重试'),
            ]),
          ]),
        ])
      }

      const session = current.phase === 'ready' ? current.data?.session : null
      const titleText = session?.title || '未命名会话'
      const projectName = snapshotProject?.title || ''
      const activeText = localFormatTime(session?.lastActiveAt)
      const lastTurn = session?.lastTurn
      const resultText = lastTurn !== null && lastTurn !== undefined
        && typeof lastTurn.finalTextPreview === 'string' && lastTurn.finalTextPreview !== ''
        ? lastTurn.finalTextPreview : ''
      const resultLong = resultText.length > 90 || resultText.includes('\n')
      const sortedEvents = [...events].sort(
        (left, right) => Number(left.sequence) - Number(right.sequence))

      const streamStatusText = streamStatus === 'live' ? '实时'
        : streamStatus === 'reconnecting' ? '连接已断开，正在重试…'
          : '正在连接…'
      const streamStatusClass = streamStatus === 'live' ? 'is-live'
        : streamStatus === 'reconnecting' ? 'is-reconnecting' : 'is-connecting'

      const header = h('div', { key: 'head', className: 'mw-local-session-head' }, [
        h('div', { key: 'text', className: 'mw-local-session-head-text' }, [
          h('div', { key: 'title-row', className: 'mw-local-session-title-row' }, [
            h('h1', { key: 'title', className: 'mw-local-session-title', title: titleText }, titleText),
            h('span', { key: 'role', className: 'mw-local-pill is-neutral' },
              localRoleLabel(session?.role)),
            localSessionStatusElement(session),
          ]),
          h('div', { key: 'meta', className: 'mw-local-session-meta' }, [
            h('button', {
              key: 'project',
              type: 'button',
              className: 'mw-local-link',
              title: projectName === '' ? '项目会话' : `项目：${projectName}`,
              onClick: () => {
                localAgent?.actions?.showLocalProject(agentId, projectId)
              },
            }, projectName === '' ? '项目会话' : `项目：${projectName}`),
            activeText === ''
              ? null
              : h('span', { key: 'active' }, ` · 最近活动 ${activeText}`),
          ]),
        ]),
        h('div', { key: 'actions', className: 'mw-local-session-actions' }, [
          h('button', {
            key: 'refresh',
            type: 'button',
            className: 'mw-button',
            disabled: refreshing,
            onClick: () => { void refreshAll() },
          }, refreshing ? '正在刷新…' : '刷新'),
        ]),
      ])

      const resultSection = h('div', { key: 'result', className: 'mw-local-section' }, [
        h('div', { key: 'head', className: 'mw-local-section-head' }, [
          h('h2', { key: 'title' }, '最近结果'),
        ]),
        lastTurn === null || lastTurn === undefined
          ? h('div', { key: 'empty', className: 'mw-hint' }, '还没有处理记录。')
          : h('div', { key: 'card', className: 'mw-local-card mw-local-result-card' }, [
            localTurnStatusLabel(lastTurn.status) === ''
              ? null
              : h('div', { key: 'status', className: 'mw-local-result-status' },
                localTurnStatusLabel(lastTurn.status)),
            resultText === ''
              ? h('div', { key: 'empty-text', className: 'mw-hint' }, '本轮没有文本结果。')
              : h('div', { key: 'body' }, [
                h('div', {
                  key: 'text',
                  className: `mw-local-result-text${resultLong && !expandedResult
                    ? ' mw-local-clamp-4' : ''}`,
                }, resultText),
                resultLong
                  ? h('button', {
                    key: 'toggle',
                    type: 'button',
                    className: 'mw-local-expand',
                    'aria-expanded': expandedResult ? 'true' : 'false',
                    onClick: () => setExpandedResult(value => !value),
                  }, expandedResult ? '收起' : '展开')
                  : null,
              ]),
          ]),
      ])

      const eventRows = sortedEvents.map(event => {
        const view = localEventView(event)
        const eventKey = `${event.sequence}:${event.eventId || ''}`
        const expanded = expandedEvents[eventKey] === true
        const long = view.summary.length > 90 || view.summary.includes('\n')
        const timeText = localFormatClock(event.occurredAt)
        return h('div', { key: eventKey, className: 'mw-local-event' }, [
          h('div', { key: 'time', className: 'mw-local-event-time' }, timeText),
          h('div', { key: 'body', className: 'mw-local-event-body' }, [
            h('div', { key: 'meta', className: 'mw-local-event-meta' }, [
              h('span', { key: 'dot', className: 'mw-local-event-dot', 'aria-hidden': 'true' }),
              h('span', { key: 'label', className: 'mw-local-event-label' }, view.label),
            ]),
            view.summary === ''
              ? null
              : h('div', {
                key: 'summary',
                className: `mw-local-event-summary${long && !expanded
                  ? ' mw-local-clamp-4' : ''}`,
              }, view.summary),
            long
              ? h('button', {
                key: 'toggle',
                type: 'button',
                className: 'mw-local-expand',
                'aria-expanded': expanded ? 'true' : 'false',
                onClick: () => setExpandedEvents(previous => ({
                  ...previous, [eventKey]: !previous[eventKey],
                })),
              }, expanded ? '收起' : '展开')
              : null,
          ]),
        ])
      })

      const eventsBody = []
      if (streamStatus === 'error') {
        eventsBody.push(h('div', { key: 'stream-error', className: 'mw-local-stream-error' }, [
          h('span', { key: 'text' }, '事件流暂不可用。'),
          h('button', {
            key: 'retry',
            type: 'button',
            className: 'mw-button',
            onClick: () => setStreamRetryTick(value => value + 1),
          }, '重试'),
        ]))
      } else if (streamStatus === 'reconnecting') {
        eventsBody.push(h('div', { key: 'stream-banner', className: 'mw-local-stream-banner' },
          '事件流连接已断开，正在自动重试；已显示的事件仍可查看。'))
      }
      if ((streamStatus === 'connecting' || streamStatus === 'idle')
          && sortedEvents.length === 0) {
        eventsBody.push(h('div', { key: 'stream-loading', className: 'mw-hint' },
          '正在连接事件流…'))
      } else if (streamStatus === 'live' && sortedEvents.length === 0) {
        eventsBody.push(h('div', { key: 'stream-empty', className: 'mw-hint' }, '还没有事件。'))
      }
      if (sortedEvents.length > 0) {
        eventsBody.push(h('div', { key: 'list', className: 'mw-local-event-list' }, eventRows))
      }
      const eventsSection = h('div', { key: 'events', className: 'mw-local-section' }, [
        h('div', { key: 'head', className: 'mw-local-section-head' }, [
          h('h2', { key: 'title' }, '事件'),
          streamStatus === 'error'
            ? null
            : h('span', {
              key: 'status',
              className: `mw-local-stream-status ${streamStatusClass}`,
            }, [
              h('span', { key: 'dot', className: 'mw-local-stream-dot', 'aria-hidden': 'true' }),
              h('span', { key: 'label' }, streamStatusText),
            ]),
        ]),
        ...eventsBody,
      ])

      return h('div', { className: 'mw-local-session-shell' }, [
        contextBar,
        h('div', { key: 'page', className: 'mw-page mw-local-page mw-local-session-content' }, [
          header,
          resultSection,
          eventsSection,
        ]),
      ])
    }

    function TaskDetailPage(props) {
      const { workbench, actions } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const sessions = props.useSessions(state => state)
      const statuses = props.useSessionStatus(state => state)
      const runningSessions = useMemo(
        () => sessionRunningIds(statuses, sessions), [statuses, sessions])
      const useWorkspaces = props.useWorkspaces ?? (selector => selector({}))
      const workspaces = useWorkspaces(state => state)
      const pinnedSessionIds = useMemo(
        () => new Set(workspaces?.pinnedSessionIds ?? []), [workspaces])
      const archivedSessionIds = useMemo(
        () => new Set(workspaces?.archivedSessionIds ?? []), [workspaces])
      const [editing, setEditing] = useState(false)
      const [description, setDescription] = useState('')
      const [descriptionKnown, setDescriptionKnown] = useState(false)
      const [instructions, setInstructions] = useState('')
      const [instructionsKnown, setInstructionsKnown] = useState(false)
      const [saving, setSaving] = useState(false)
      const [saveError, setSaveError] = useState(null)
      const [archiveOpen, setArchiveOpen] = useState(false)
      const [archiveError, setArchiveError] = useState(null)
      const [archiving, setArchiving] = useState(false)
      const [menuOpen, setMenuOpen] = useState(false)
      const saveRequest = useRef(0)
      const archiveRequest = useRef(0)
      const savingRef = useRef(false)

      const task = snapshot.tasks.find(item => item.taskId === snapshot.selectedTaskId)
      const taskId = task?.taskId
      const descriptionTooLong = editing && charCount(description) > 8000
      const instructionsTooLong = editing && charCount(instructions) > 8000

      // 切换任务时退出编辑，避免把上一个任务的草稿带到下一个任务。
      useEffect(() => {
        saveRequest.current += 1
        archiveRequest.current += 1
        savingRef.current = false
        setSaving(false)
        setEditing(false)
        setDescriptionKnown(false)
        setInstructionsKnown(false)
        setSaveError(null)
        setArchiveOpen(false)
        setArchiveError(null)
        setArchiving(false)
        setMenuOpen(false)
      }, [taskId])

      useEffect(() => {
        if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return undefined
        const query = window.matchMedia('(max-width: 1023px) and (pointer: coarse)')
        function onChange() {
          if (query.matches) return
          setMenuOpen(false)
          setArchiveOpen(false)
          setArchiveError(null)
        }
        query.addEventListener?.('change', onChange)
        return () => query.removeEventListener?.('change', onChange)
      }, [])

      function beginEdit() {
        if (task.archived === true) return
        setDescription(task.description ?? '')
        setDescriptionKnown(task.description !== undefined)
        setInstructions(task.instructions ?? '')
        setInstructionsKnown(task.instructions !== undefined)
        setSaveError(null)
        setEditing(true)
      }

      async function saveEdit() {
        if (savingRef.current) return
        savingRef.current = true
        const request = ++saveRequest.current
        const requestTaskId = task.taskId
        setSaving(true)
        setSaveError(null)
        try {
          const patch = {}
          // 详情拉取失败时字段未知；不能把未知当成空串清空已保存内容。
          if (descriptionKnown) patch.description = description.trim()
          if (instructionsKnown) patch.instructions = instructions.trim()
          await actions.updateTask(requestTaskId, patch)
          if (saveRequest.current === request) setEditing(false)
        } catch (error) {
          if (saveRequest.current === request) {
            const code = error instanceof Error ? error.message : String(error)
            setSaveError(code === 'E_ACCESS_DENIED'
              ? '没有权限修改这个项目。'
              : code === 'E_TASK_NOT_FOUND'
                ? '项目不存在或你没有权限，请刷新后重试。'
                : '保存失败，请重试。')
          }
        } finally {
          if (saveRequest.current === request) {
            setSaving(false)
            savingRef.current = false
          }
        }
      }

      async function changeArchive(archived) {
        const request = ++archiveRequest.current
        const requestTaskId = task.taskId
        setArchiveError(null)
        setArchiving(true)
        try {
          await actions.updateTask(requestTaskId, { archived })
          if (archiveRequest.current === request) {
            setArchiveOpen(false)
            actions.notify?.(archived
              ? '已归档，可在“已归档”里恢复。'
              : '已恢复。')
          }
        } catch (error) {
          if (archiveRequest.current === request) {
            const code = error instanceof Error ? error.message : String(error)
            if (archived && code === 'E_TASK_BUSY') {
              setArchiveError('有会话正在运行，先等它结束或停止后再归档。')
            } else {
              setArchiveError(archived ? '归档失败，请重试。' : '恢复失败，请重试。')
            }
          }
        } finally {
          if (archiveRequest.current === request) setArchiving(false)
        }
      }

      function requestArchive() {
        // 详情没加载成功时数量未知，不能按空项目直接归档。
        if (task.detailError) {
          setArchiveOpen(false)
          setArchiveError('无法读取项目，请刷新后重试。')
          return
        }
        const sessionCount = (task.sessions ?? []).length
        const resultCount = (task.results ?? []).length
        const running = (task.sessions ?? []).some(session =>
          runningSessions.has(session.sessionId))
        if (running) {
          setArchiveOpen(false)
          setArchiveError('有会话正在运行，先等它结束或停止后再归档。')
          return
        }
        if (sessionCount === 0 && resultCount === 0) {
          void changeArchive(true)
          return
        }
        setArchiveError(null)
        setArchiveOpen(true)
      }

      if (task === undefined) {
        return h('div', { className: 'mw-page' }, [
          h(PageHeader, { key: 'header', title: '项目', actions: [] }),
          snapshot.errors?.tasks
            ? h('div', { key: 'error', className: 'mw-hint mw-error' }, [
              h('span', { key: 'text' }, '无法加载项目。你的登录仍然有效。'),
              h('button', {
                key: 'retry',
                type: 'button',
                className: 'mw-button',
                onClick: () => actions.refresh(),
              }, '重试'),
            ])
            : h('div', { key: 'empty', className: 'mw-hint' }, '请选择一个项目。'),
        ])
      }
      const archived = task.archived === true
      const creatable = !archived && snapshot.mainSessionId !== null
      const busy = snapshot.creatingTaskId !== null
      const creating = snapshot.creatingTaskId === task.taskId
      const newSessionButton = creatable
        ? h('button', {
          key: 'new-session',
          type: 'button',
          className: 'mw-button',
          disabled: busy,
          onClick: () => { void actions.createTaskSession(task.taskId) },
        }, creating ? '正在新建…' : '新建会话')
        : null
      const needsSessions = new Set(
        snapshot.attention
          .map(attentionSessionId)
          .filter(sessionId => sessionId))
      for (const [sessionId, status] of statuses) {
        if (status?.pendingInteraction !== undefined) needsSessions.add(sessionId)
      }
      const seenDone = new Set(snapshot.seenDone)

      const readActions = [
        h('button', {
          key: 'back',
          type: 'button',
          className: 'mw-button mw-button-ghost',
          onClick: () => actions.openMain(),
        }, '回到主会话'),
        h('button', {
          key: 'refresh',
          type: 'button',
          className: 'mw-button mw-button-ghost',
          onClick: () => actions.refresh(),
        }, '刷新'),
      ]
      const headerActions = archived
        ? [
          h('button', {
            key: 'unarchive',
            type: 'button',
            className: 'mw-button',
            onClick: () => { void changeArchive(false) },
            disabled: archiving,
          }, archiving ? '恢复中…' : '恢复项目'),
          ...readActions,
        ]
        : editing
        ? [
          h('button', {
            key: 'cancel',
            type: 'button',
            className: 'mw-button mw-button-ghost',
            onClick: () => setEditing(false),
            disabled: saving,
          }, '取消'),
          h('button', {
            key: 'save',
            type: 'button',
            className: 'mw-button',
            onClick: () => { void saveEdit() },
            disabled: saving || descriptionTooLong || instructionsTooLong,
          }, saving ? '保存中…' : '保存配置'),
        ]
        : [
          h('button', {
            key: 'edit',
            type: 'button',
            className: 'mw-button',
            onClick: beginEdit,
          }, '编辑配置'),
          h('button', {
            key: 'archive',
            type: 'button',
            className: 'mw-button mw-button-ghost',
            onClick: requestArchive,
          }, '归档项目'),
          h('button', {
            key: 'back',
            type: 'button',
            className: 'mw-button mw-button-ghost',
            onClick: () => actions.openMain(),
          }, '回到主会话'),
          h('button', {
            key: 'refresh',
            type: 'button',
            className: 'mw-button mw-button-ghost',
            onClick: () => actions.refresh(),
          }, '刷新'),
        ]

      const mobileItems = archived
        ? [
          { id: 'main', label: '回到主会话' },
          { id: 'unarchive', label: archiving ? '恢复中…' : '恢复项目', disabled: archiving },
          { id: 'refresh', label: '刷新' },
        ]
        : editing
        ? [
          { id: 'cancel', label: '取消' },
          { id: 'save', label: '保存配置', disabled: saving },
        ]
        : [
          // 移动端项目详情只读；项目提示词不提供移动编辑入口。
          { id: 'new-session', label: '新建会话', disabled: !creatable || busy },
          { id: 'archive', label: '归档项目' },
          { id: 'main', label: '回到主会话' },
          { id: 'refresh', label: '刷新' },
        ]

      function selectMobileAction(id) {
        setMenuOpen(false)
        if (id === 'new-session' && creatable && !busy) {
          void actions.createTaskSession(task.taskId)
        } else if (id === 'archive') {
          requestArchive()
        } else if (id === 'unarchive' && !archiving) { void changeArchive(false) }
        else if (id === 'cancel') setEditing(false)
        else if (id === 'save' && !saving) { void saveEdit() }
        else if (id === 'main') actions.openMain()
        else if (id === 'refresh') actions.refresh()
      }

      const mobileMenu = h(Menu, {
        key: 'mobile-menu',
        open: menuOpen,
        anchor: h('button', {
          type: 'button',
          className: 'mw-icon-button',
          'aria-label': '更多操作',
          onClick: () => setMenuOpen(value => !value),
        }, h(IconEllipsisOutlineRegular, { size: 16 })),
        items: mobileItems,
        onSelect: selectMobileAction,
        onClose: () => setMenuOpen(false),
        align: 'end',
        side: 'bottom',
        portal: true,
      })

      return h('div', { className: 'mw-page' }, [
        h(PageHeader, {
          key: 'header',
          title: task.title,
          subtitle: archived ? '已归档' : undefined,
          actions: [
            h('div', { key: 'desktop', className: 'mw-page-actions-desktop' }, headerActions),
            h('div', { key: 'mobile', className: 'mw-page-actions-mobile' }, mobileMenu),
          ],
        }),
        saveError === null
          ? null
          : h('div', { key: 'save-error', className: 'mw-hint' }, saveError),
        archiveError === null
          ? null
          : h('div', { key: 'archive-error', className: 'mw-hint mw-error' }, archiveError),
        snapshot.createError !== null && snapshot.createError.taskId === task.taskId
          ? h('div', { key: 'create-error', className: 'mw-hint mw-create-error' },
            snapshot.createError.message)
          : null,
        task.detailError
          ? h('div', { key: 'detail-error', className: 'mw-hint mw-error' }, [
            h('span', { key: 'text' }, '无法加载项目。你的登录仍然有效。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button',
              onClick: () => actions.refresh(),
            }, '重试'),
          ])
          : null,
        h('section', { key: 'description', className: 'mw-section' }, [
          h('h2', { key: 'h' }, '项目描述'),
          editing && descriptionKnown
            ? h('div', { key: 'edit-wrap' }, [
              h('div', { key: 'wrap', className: 'mw-textarea-wrap' }, [
                h('textarea', {
                  key: 'edit',
                  className: 'mw-textarea',
                  rows: 4,
                  value: description,
                  placeholder: '这个项目要解决什么、做到什么算完成。',
                  disabled: saving,
                  onChange: event => setDescription(event.target.value),
                }),
                h('span', {
                  key: 'count',
                  className: descriptionTooLong
                    ? 'mw-prefs-counter is-over' : 'mw-prefs-counter',
                }, `${charCount(description)}/8000`),
              ]),
            ])
            : task.detailError
              ? h('div', { key: 'unavailable', className: 'mw-hint' },
                '项目描述暂时无法加载；本次保存不会改动它。')
              : task.description
                ? h('p', { key: 'p' }, task.description)
                : h('div', { key: 'empty', className: 'mw-hint' }, '未填写'),
          descriptionTooLong
            ? h('div', { key: 'over', className: 'mw-field-hint mw-prefs-error-text' },
              '最多 8000 字符')
            : null,
        ]),
        h('section', {
          key: 'instructions',
          className: 'mw-section mw-task-prompt-section',
        }, [
          h('h2', { key: 'h' }, '项目提示词'),
          editing && instructionsKnown
            ? h('div', { key: 'edit-wrap' }, [
              h('div', { key: 'wrap', className: 'mw-textarea-wrap' }, [
                h('textarea', {
                  key: 'edit',
                  className: 'mw-textarea mw-project-instructions-edit',
                  rows: 4,
                  value: instructions,
                  placeholder: '例如：先列来源，再给结论；不要改项目目录外的文件。',
                  disabled: saving,
                  onChange: event => setInstructions(event.target.value),
                }),
                h('span', {
                  key: 'count',
                  className: instructionsTooLong
                    ? 'mw-prefs-counter is-over' : 'mw-prefs-counter',
                }, `${charCount(instructions)}/8000`),
              ]),
              h('p', { key: 'readonly', className: 'mw-project-instructions-readonly' },
                task.instructions || '未填写'),
            ])
            : task.detailError
              ? h('div', { key: 'unavailable', className: 'mw-hint' },
                '项目提示词暂时无法加载；本次保存不会改动它。')
              : task.instructions
                ? h('p', { key: 'p' }, task.instructions)
                : h('div', { key: 'empty', className: 'mw-hint' }, '未填写'),
          h('div', {
            key: 'hint',
            className: instructionsTooLong
              ? 'mw-field-hint mw-prefs-error-text'
              : 'mw-field-hint',
          },
          `只对项目会话生效；不要放密钥或生产凭据。${
            instructionsTooLong ? ' 最多 8000 字符' : ''}`),
        ]),
        h('section', { key: 'sessions', className: 'mw-section' }, [
          h('h2', { key: 'h' }, '会话'),
          task.detailError
            ? h('div', { key: 'unavailable', className: 'mw-hint' }, '无法加载会话。')
            : (task.sessions ?? []).filter(session =>
              !archivedSessionIds.has(session.sessionId)).length === 0
            ? h('div', { key: 'empty', className: 'mw-hint' }, [
              h('span', { key: 'text' }, (task.sessions ?? []).length === 0
                ? '这个项目还没有会话。'
                : '没有未归档会话；已归档会话可在左侧视图选项里找回。'),
              snapshot.mainSessionId === null
                ? h('span', { key: 'no-main' },
                  '主会话还没有准备好，暂时不能新建会话。')
                : null,
              h('div', { key: 'actions', className: 'mw-create-actions' }, [
                newSessionButton,
                h('button', {
                  key: 'back',
                  type: 'button',
                  className: 'mw-button mw-button-ghost',
                  onClick: () => actions.openMain(),
                }, '回主会话'),
              ]),
            ])
            : h('div', { key: 'ready' }, [
              h('div', { key: 'list' }, orderedSessions(
                (task.sessions ?? []).filter(session =>
                  !archivedSessionIds.has(session.sessionId)),
                needsSessions, snapshot.order, pinnedSessionIds, archivedSessionIds)
                .map(session => {
                  const status = statuses.get(session.sessionId)
                  return h('button', {
                    key: session.sessionId,
                    type: 'button',
                    className: 'mw-card mw-card-row',
                    onClick: () => actions.openSession(session.sessionId),
                  }, [
                    h('span', { key: 'title', className: 'mw-card-title' },
                      sessionLabel(session, task, sessions)),
                    h('span', { key: 'dot' }, statusDot({
                      needs: needsSessions.has(session.sessionId),
                      running: runningSessions.has(session.sessionId),
                      done: status?.completionUnread === true
                        && !seenDone.has(session.sessionId),
                      focused: false,
                    })),
                    h('span', { key: 'open', className: 'mw-card-action' }, '打开'),
                  ])
                })),
              newSessionButton === null
                ? null
                // 桌面端这一位置历史上没有新建入口；只在移动端补，保持 A9 桌面不变。
                : h('div', {
                  key: 'actions',
                  className: 'mw-create-actions mw-mobile-only',
                }, [newSessionButton]),
            ]),
        ]),
        h('section', { key: 'results', className: 'mw-section' }, [
          h('h2', { key: 'h' }, '结果'),
          task.detailError
            ? h('div', { key: 'unavailable', className: 'mw-hint' }, '无法加载结果。')
            : (task.results ?? []).length === 0
            ? h('div', { key: 'empty', className: 'mw-hint' }, '还没有结果。')
            : h('div', { key: 'list' }, (task.results ?? []).map(result => {
              const artifacts = Array.isArray(result.artifacts) ? result.artifacts : []
              return h('div', { key: result.resultId, className: 'mw-card' }, [
                h('div', { key: 'summary', className: 'mw-card-text' }, result.summary),
                artifacts.length === 0
                  ? null
                  : h('div', { key: 'artifacts', className: 'mw-card-meta' },
                    artifacts.join(' · ')),
              ])
            })),
        ]),
        archiveOpen
          ? h(Modal, {
            key: 'archive-confirm',
            open: true,
            onClose: () => {
              if (archiving) return
              setArchiveOpen(false)
              setArchiveError(null)
            },
            title: '归档项目？',
            closeLabel: '关闭',
            className: 'mw-task-dialog mw-confirm-dialog',
            footer: [
              h(Button, {
                key: 'cancel',
                variant: 'outline',
                onClick: () => {
                  setArchiveOpen(false)
                  setArchiveError(null)
                },
                disabled: archiving,
              }, '取消'),
              h(Button, {
                key: 'archive',
                variant: 'primary',
                onClick: () => { void changeArchive(true) },
                disabled: archiving,
              }, archiving ? '归档中…' : '归档'),
            ],
          }, h('div', { className: 'mw-dialog-body' }, [
            h('p', { key: 'title', className: 'mw-confirm-title' }, task.title),
            h('p', { key: 'text', className: 'mw-confirm-text' },
              `这个项目有 ${(task.sessions ?? []).length} 条会话、`
              + `${(task.results ?? []).length} 个结果包。`
              + '归档后默认列表不再显示，可以随时恢复。'),
            archiveError === null
              ? null
              : h('div', { key: 'error', className: 'mw-dialog-error' }, archiveError),
          ]))
          : null,
      ])
    }

    function AttentionPage(props) {
      const { workbench, actions } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const sessions = props.useSessions(state => state)
      const [resolveError, setResolveError] = useState(null)
      const taskTitle = taskId => snapshot.tasks.find(task => task.taskId === taskId)?.title
      const sessionTitle = sessionId => {
        if (!sessionId) return ''
        if (sessionId === snapshot.mainSessionId) return '主会话'
        for (const task of snapshot.tasks) {
          const session = (task.sessions ?? [])
            .find(candidate => candidate.sessionId === sessionId)
          if (session !== undefined) return sessionLabel(session, task, sessions)
        }
        return sessions.byId?.[sessionId]?.displayTitle ?? '会话'
      }

      function openTarget(item, target) {
        if (target === 'main') {
          actions.openMain()
        } else if (target === 'task') {
          if (attentionTaskId(item)) actions.selectTask(attentionTaskId(item))
        } else if (target === 'session') {
          if (attentionSessionId(item)) actions.openSession(attentionSessionId(item))
        }
      }

      function primaryAction(item) {
        const first = Array.isArray(item.actions) ? item.actions[0] : undefined
        if (first !== undefined && typeof first.label === 'string'
            && first.label.trim() !== '') {
          return { label: first.label, run: () => openTarget(item, first.target) }
        }
        if (attentionSessionId(item)) {
          return {
            label: '打开会话',
            run: () => actions.openSession(attentionSessionId(item)),
          }
        }
        if (attentionTaskId(item)) {
          return {
            label: '打开项目',
            run: () => actions.selectTask(attentionTaskId(item)),
          }
        }
        return null
      }

      async function markResolved(item) {
        setResolveError(null)
        try {
          await actions.resolveAttention(item.attentionId, 'RESOLVED')
        } catch (error) {
          setResolveError({ attentionId: item.attentionId })
          console.debug?.('moss-attention resolve failed', error)
        }
      }

      const header = h(PageHeader, {
        key: 'header',
        title: snapshot.loading || snapshot.error || snapshot.errors?.attention
          ? '待处理' : `待处理 ${snapshot.attention.length}`,
        subtitle: '只放需要你决定的事；处理完才消失。',
        actions: [h('button', {
          key: 'refresh',
          type: 'button',
          className: 'mw-button',
          onClick: () => actions.refresh(),
        }, '刷新')],
      })

      if (snapshot.loading) {
        return h('div', { className: 'mw-page' }, [header,
          h('div', { key: 'loading', className: 'mw-empty' }, '正在读取待处理…')])
      }
      if (snapshot.error || snapshot.errors?.attention) {
        return h('div', { className: 'mw-page' }, [header,
          h('div', { key: 'error', className: 'mw-empty mw-error' }, [
            h('span', { key: 'text' }, '无法加载待处理。你的登录仍然有效。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button',
              onClick: () => actions.refresh(),
            }, '重试'),
          ])])
      }

      return h('div', { className: 'mw-page' }, [
        header,
        snapshot.attention.length === 0
          ? h('div', { key: 'empty', className: 'mw-empty' }, '没有待处理事项。')
          : h('div', { key: 'list' }, snapshot.attention.map(item => {
            const action = primaryAction(item)
            const body = typeof item.body === 'string' ? item.body.trim() : ''
            return h('div', { key: item.attentionId, className: 'mw-attention' }, [
              h('div', { key: 'title', className: 'mw-attention-title' }, item.title),
              h('div', { key: 'context', className: 'mw-attention-context' },
                [taskTitle(attentionTaskId(item)), sessionTitle(attentionSessionId(item))]
                  .filter(Boolean).join(' · ')),
              body === ''
                ? null
                : h('div', { key: 'body', className: 'mw-attention-body' }, body),
              resolveError?.attentionId === item.attentionId
                ? h('div', { key: 'resolve-error', className: 'mw-hint mw-error' },
                  '处理失败，请重试。')
                : null,
              h('div', { key: 'actions', className: 'mw-attention-actions' }, [
                action === null
                  ? null
                  : h('button', {
                    key: 'primary',
                    type: 'button',
                    className: 'mw-button',
                    onClick: action.run,
                  }, action.label),
                item.dismissible === true
                  ? h('button', {
                    key: 'resolve',
                    type: 'button',
                    className: 'mw-button mw-button-ghost',
                    onClick: () => { void markResolved(item) },
                  }, '标记已处理')
                  : null,
              ]),
            ])
          })),
      ])
    }

    function AttentionPanelIcon({ size }) {
      return h(IconChecklistOutlineRegular, { size })
    }

    /** 顶部只做品牌：登录页的大写 M + Moss 字标。 */
    function MossBrandMark({ size }) {
      return h('span', { className: 'mw-brand-mark', 'aria-hidden': 'true' },
        h('svg', {
          viewBox: '0 0 24 24',
          width: size,
          height: size,
          fill: 'none',
          'aria-hidden': 'true',
        }, [
          h('path', {
            key: 'm',
            d: 'M4 19V7.5L12 14l8-6.5V19',
            stroke: 'currentColor',
            'stroke-width': 1.9,
            'stroke-linecap': 'round',
            'stroke-linejoin': 'round',
          }),
          h('path', {
            key: 'stem',
            d: 'M4 19V5',
            stroke: 'currentColor',
            'stroke-width': 1.9,
            'stroke-linecap': 'round',
          }),
          h('circle', { key: 'dot', cx: 20, cy: 5, r: 1.6, fill: 'currentColor' }),
        ]))
    }

    function MossBrandName({ actions }) {
      const ref = useRef(null)

      // 顶部品牌只保留“点 logo 回主会话”的快捷方式；原生品牌按钮是
      // “新建会话”快捷键，这里接管它，不再让它产生无归属会话。
      useEffect(() => {
        const element = ref.current
        if (element === null) return undefined
        const host = element.closest('button')
          ?? element.closest('[class*="brandIdentity"]')?.parentElement
          ?? null
        if (host === null) return undefined
        const isButton = host.tagName === 'BUTTON'
        const label = '打开 Moss'
        const previous = {
          ariaLabel: host.getAttribute('aria-label'),
          ariaKeyshortcuts: host.getAttribute('aria-keyshortcuts'),
          title: host.getAttribute('title'),
          role: host.getAttribute('role'),
          tabindex: host.getAttribute('tabindex'),
        }
        const apply = () => {
          if (host.getAttribute('aria-label') !== label) {
            host.setAttribute('aria-label', label)
          }
          if (host.getAttribute('aria-keyshortcuts') !== null) {
            host.removeAttribute('aria-keyshortcuts')
          }
          if (host.getAttribute('title') !== label) host.setAttribute('title', label)
          if (!isButton) {
            if (host.getAttribute('role') !== 'button') host.setAttribute('role', 'button')
            if (host.getAttribute('tabindex') !== '0') host.setAttribute('tabindex', '0')
          }
        }
        apply()
        const observer = new MutationObserver(apply)
        observer.observe(host, {
          attributes: true,
          attributeFilter: ['aria-label', 'aria-keyshortcuts', 'title', 'role', 'tabindex'],
        })
        const onClick = event => {
          event.preventDefault()
          event.stopPropagation()
          actions.openMain()
        }
        const onKeyDown = event => {
          if (event.key !== 'Enter' && event.key !== ' ') return
          event.preventDefault()
          event.stopPropagation()
          actions.openMain()
        }
        host.addEventListener('click', onClick, true)
        if (!isButton) host.addEventListener('keydown', onKeyDown, true)
        return () => {
          observer.disconnect()
          host.removeEventListener('click', onClick, true)
          if (!isButton) host.removeEventListener('keydown', onKeyDown, true)
          for (const [name, value] of [
            ['aria-label', previous.ariaLabel],
            ['aria-keyshortcuts', previous.ariaKeyshortcuts],
            ['title', previous.title],
            ['role', previous.role],
            ['tabindex', previous.tabindex],
          ]) {
            if (value === null) host.removeAttribute(name)
            else host.setAttribute(name, value)
          }
        }
      }, [actions])

      return h('span', { ref, className: 'mw-brand-name' }, 'Moss')
    }

    /** 主会话入口：原生“新会话”同款按钮，右侧只留运行/新结果灯。 */
    function MainSessionButton(props) {
      const { workbench, actions, wide } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const sessions = props.useSessions(state => state)
      const statuses = props.useSessionStatus(state => state)
      const runningSessions = useMemo(
        () => sessionRunningIds(statuses, sessions), [statuses, sessions])
      const panelInfo = props.usePanelInfo(info => info)
      const mainSessionId = snapshot.mainSessionId
      const hasMain = mainSessionId !== null && mainSessionId !== undefined
      const status = hasMain ? statuses.get(mainSessionId) : undefined
      const focused = panelInfo !== null && panelInfo !== undefined
        && panelInfo.activePanelId === null
        && (sessions.byId?.[mainSessionId]?.retainedBy?.mainView ?? 0) > 0
      const seenDone = new Set(snapshot.seenDone)
      const running = hasMain && runningSessions.has(mainSessionId)

      // DSH 对“主视图仍保留”的 Session 不暴露 completionUnread；主会话
      // 常驻主视图，所以这里用 running 的 true→false 边沿自己记一次完成。
      const [completed, setCompleted] = useState(false)
      const wasRunning = useRef(false)
      useEffect(() => {
        if (!hasMain || focused || running) {
          wasRunning.current = running
          setCompleted(false)
          return
        }
        if (wasRunning.current) {
          wasRunning.current = false
          setCompleted(true)
        }
      }, [hasMain, focused, running])

      if (!wide) return null
      const done = completed
        || (status?.completionUnread === true && !seenDone.has(mainSessionId))
      const light = !hasMain || focused
        ? null
        : running ? 'running' : done ? 'done' : null
      return h('button', {
        type: 'button',
        className: 'mw-main-session',
        onClick: () => actions.openMain(),
        disabled: !hasMain,
        'aria-label': '打开主会话',
        title: '打开主会话',
      }, [
        h('span', { key: 'label', className: 'mw-main-session-label' }, '主会话'),
        light === null
          ? null
          : h('span', {
            key: 'light',
            className: `mw-main-session-light is-${light}`,
          }),
      ])
    }

    // 断线自愈：Host 被空闲回收后，DSH 自带重连没有入口重新拉起 Host，
    // 只会一直停在“没有连接”。这里在确认断开后刷新当前地址，让 portal 的
    // 根入口重新 ensureStarted；5 秒确认、60 秒冷却，避免网络抖动和刷新风暴。
    const RECONNECT_WAIT_MS = 5000
    const RECONNECT_SHOW_MS = 2000
    const RECONNECT_COOLDOWN_MS = 60000
    const RECONNECT_RELOAD_DELAY_MS = 800
    const RECONNECT_STORAGE_KEY = 'moss.workbench.lastAutoReloadAt'
    const RECONNECT_WAITING = '连接已断开，正在尝试恢复…'
    const RECONNECT_RELOADING = '正在重新进入工作台…'
    const RECONNECT_OFFLINE = '网络已断开，恢复后将自动重连'

    function installConnectionRecovery(ctx) {
      const connection = ctx.connection
      const state = connection?.state
      if (state === undefined || typeof state.getSnapshot !== 'function'
          || typeof state.subscribe !== 'function') {
        return
      }
      ctx.effect(() => {
        if (typeof window === 'undefined') return undefined
        const browser = window
        const doc = browser.document
        if (doc === undefined || doc === null) return undefined
        let banner = null
        let bannerText = null
        let showTimer = null
        let textTimer = null
        let reloadTimer = null
        let disconnectedAt = null
        let reloading = false
        let lastReload = 0
        let connectedOnce = false

        function clear(timer) {
          if (timer !== null) clearTimeout(timer)
          return null
        }

        function lastReloadAt() {
          try {
            const value = Number(browser.sessionStorage?.getItem(RECONNECT_STORAGE_KEY))
            if (Number.isFinite(value) && value > 0) {
              return Math.max(lastReload, value)
            }
          } catch {
            // 存储不可用时只依赖当前页面的内存值。
          }
          return lastReload
        }

        function rememberReload(at) {
          lastReload = at
          try {
            browser.sessionStorage?.setItem(RECONNECT_STORAGE_KEY, String(at))
          } catch {
            // 存储不可用时冷却只在当前页面生效。
          }
        }

        function removeBanner() {
          if (banner !== null) {
            if (typeof banner.remove === 'function') banner.remove()
            else if (banner.parentNode !== null) banner.parentNode.removeChild(banner)
          }
          banner = null
          bannerText = null
        }

        function showBanner(text) {
          if (banner === null) {
            if (doc.body === undefined || doc.body === null) return
            banner = doc.createElement('div')
            banner.className = 'mw-reconnect-banner'
            banner.setAttribute('role', 'status')
            banner.setAttribute('aria-live', 'polite')
            const dot = doc.createElement('span')
            dot.className = 'mw-reconnect-banner-dot'
            bannerText = doc.createElement('span')
            bannerText.className = 'mw-reconnect-banner-text'
            banner.appendChild(dot)
            banner.appendChild(bannerText)
            doc.body.appendChild(banner)
          }
          if (bannerText !== null) bannerText.textContent = text
        }

        function clearTimers() {
          showTimer = clear(showTimer)
          textTimer = clear(textTimer)
          reloadTimer = clear(reloadTimer)
        }

        function reset() {
          clearTimers()
          disconnectedAt = null
          removeBanner()
        }

        function schedule() {
          if (reloading) return
          const now = Date.now()
          const lastReload = lastReloadAt()
          const reloadAt = Math.max(
            (disconnectedAt ?? now) + RECONNECT_WAIT_MS,
            lastReload > 0 ? lastReload + RECONNECT_COOLDOWN_MS : 0)
          const delay = Math.max(RECONNECT_RELOAD_DELAY_MS, reloadAt - now)
          const textDelay = Math.max(0, delay - RECONNECT_RELOAD_DELAY_MS)
          const showDelay = Math.min(RECONNECT_SHOW_MS, textDelay)
          clearTimers()
          showTimer = setTimeout(() => {
            showTimer = null
            showBanner(textDelay <= showDelay ? RECONNECT_RELOADING : RECONNECT_WAITING)
          }, showDelay)
          if (textDelay > showDelay) {
            textTimer = setTimeout(() => {
              textTimer = null
              showBanner(RECONNECT_RELOADING)
            }, textDelay)
          }
          reloadTimer = setTimeout(() => {
            reloadTimer = null
            reloading = true
            rememberReload(Date.now())
            try {
              browser.location?.reload?.()
            } catch {
              // 刷新被拦截时不要卡死在“已断开但不再安排”的状态；
              // 冷却已写入，下一次安排会自然退到 60 秒后。
              reloading = false
              disconnectedAt = null
              schedule()
            }
          }, delay)
        }

        function isOnline() {
          return browser.navigator?.onLine !== false
        }

        // 只有“曾经连上过”才自动恢复：首次连接中的 connecting 不算断线。
        // DSH 在已连接后重试时发布 connecting；disconnected 只出现在浏览器离线。
        function isLost() {
          if (!connectedOnce) return false
          const value = state.getSnapshot()
          return value === 'disconnected' || value === 'connecting'
        }

        function onDisconnected() {
          if (reloading || disconnectedAt !== null) return
          disconnectedAt = Date.now()
          if (!isOnline()) {
            clearTimers()
            showBanner(RECONNECT_OFFLINE)
            return
          }
          schedule()
        }

        function onOffline() {
          if (reloading) return
          clearTimers()
          disconnectedAt = null
          showBanner(RECONNECT_OFFLINE)
        }

        function onOnline() {
          if (reloading) return
          if (!isLost()) {
            removeBanner()
            return
          }
          disconnectedAt = Date.now()
          schedule()
          // 网络已经回来，不要继续显示“网络已断开”。
          showBanner(RECONNECT_WAITING)
        }

        function onState() {
          const value = state.getSnapshot()
          if (value === 'connected') {
            connectedOnce = true
            reset()
            reloading = false
            // 初始快照可能是本地缓存出来的 connected；浏览器已离线时仍要
            // 如实提示，而不是等下一次 online/offline 事件。
            if (!isOnline()) showBanner(RECONNECT_OFFLINE)
            return
          }
          if (!connectedOnce) {
            if (!isOnline()) showBanner(RECONNECT_OFFLINE)
            else removeBanner()
            return
          }
          if (isLost()) onDisconnected()
        }

        const unsubscribe = state.subscribe(onState)
        browser.addEventListener?.('online', onOnline)
        browser.addEventListener?.('offline', onOffline)
        onState()
        return () => {
          if (typeof unsubscribe === 'function') unsubscribe()
          browser.removeEventListener?.('online', onOnline)
          browser.removeEventListener?.('offline', onOffline)
          reset()
        }
      }, 'moss-workbench: reconnect after disconnect')
    }

    /** 把 PWA 的 head 声明补进移动端页面；桌面完全 no-op。 */
    function installPwaHead(ctx) {
      ctx.effect(() => {
        if (typeof document === 'undefined' || !document.head) return undefined
        if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return undefined
        if (!window.matchMedia('(max-width: 1023px) and (pointer: coarse)').matches) return undefined
        try {
          const installed = []
          function ensure(selector, create) {
            if (document.head.querySelector(selector) !== null) return
            const node = create()
            document.head.appendChild(node)
            installed.push(node)
          }
          ensure('link[rel="manifest"]', () => {
            const link = document.createElement('link')
            link.rel = 'manifest'
            link.href = '/manifest.webmanifest'
            return link
          })
          ensure('link[rel="apple-touch-icon"]', () => {
            const link = document.createElement('link')
            link.rel = 'apple-touch-icon'
            link.href = '/icons/apple-touch-icon.png'
            return link
          })
          ensure('meta[name="apple-mobile-web-app-capable"]', () => {
            const meta = document.createElement('meta')
            meta.name = 'apple-mobile-web-app-capable'
            meta.content = 'yes'
            return meta
          })
          ensure('meta[name="apple-mobile-web-app-title"]', () => {
            const meta = document.createElement('meta')
            meta.name = 'apple-mobile-web-app-title'
            meta.content = 'Moss'
            return meta
          })
          return () => {
            for (const node of installed) node.remove()
          }
        } catch {
          return undefined
        }
      }, 'moss-workbench: PWA head')
    }

    async function apply(ctx) {
      // $mount 自己把卸载挂在调用方 fiber 上；这里无需重复登记。
      await ctx.remote.$mount({
        package: PACKAGE,
        descriptors: DESCRIPTORS,
      })

      // `$mount` 之后该命名空间才存在；用 reflect.get 读取，避免在静态
      // inject 里等待一个由本插件事后才创建的依赖。
      const remote = ctx.reflect.get('remote.mossWorkbench', false)
      if (remote === undefined) {
        throw new Error('moss-workbench: remote.mossWorkbench is unavailable after mount')
      }
      installConnectionRecovery(ctx)
      installPwaHead(ctx)
      ctx.slots.inject('settings.section', () => ctx.slots.register({
        name: 'settings.section',
        id: 'moss-preferences',
        order: 20,
        label: () => '偏好',
        inject: () => ({
          load: () => remote.getPreferences(),
          save: request => remote.savePreferences(request),
          defaults: () => remote.getPromptDefaults(),
        }),
      }, PreferencesSection))
      const store = createStore()
      const localAgent = createLocalAgentController(ctx)
      let refreshing = false
      let expandedInitialized = false

      async function refresh() {
        if (refreshing) return
        refreshing = true
        try {
          const value = resultValue(await remote.getWorkbench())
          const tasks = Array.isArray(value.tasks) ? value.tasks : []
          const attention = Array.isArray(value.attention) ? value.attention : []
          const current = store.getSnapshot()
          const kept = current.expanded.filter(id => tasks.some(task => task.taskId === id))
          // 首次加载优先展开当前选中的项目；没有选中时才回退到第一项。
          const selected = current.selectedTaskId !== null
            && tasks.some(task => task.taskId === current.selectedTaskId)
            ? current.selectedTaskId : null
          const fallback = selected !== null
            ? [selected]
            : tasks.length > 0 ? [tasks[0].taskId] : []
          const expanded = !expandedInitialized && kept.length === 0 ? fallback : kept
          // 首次加载失败时不要锁定初始化状态；恢复后仍应展开当前项目。
          if (!value.errors?.tasks && !value.errors?.main) {
            expandedInitialized = true
          }
          store.update({
            loading: false,
            error: null,
            errors: value.errors ?? {},
            mainSessionId: value.mainSessionId ?? null,
            tasks,
            attention,
            expanded,
          })
        } catch (error) {
          store.update({
            loading: false,
            error: error instanceof Error ? error.message : String(error),
          })
        } finally {
          refreshing = false
        }
      }

      const seenDone = new Set()
      let createErrorTimer = null

      function createErrorMessage(error) {
        const code = error instanceof Error ? error.message : String(error)
        switch (code) {
          case 'E_TASK_ARCHIVED':
            return '这个项目已经归档，不能再新建会话。'
          case 'E_NO_MAIN_SESSION':
            return '主会话还没有准备好，请先打开主会话。'
          case 'E_SESSION_BECAME_MAIN':
            return '当前没有可用的主会话，刚创建的会话已成为主会话，请刷新后从主会话进入。'
          case 'E_SESSION_IS_MAIN':
            return '这条会话是主会话，不能挂到项目下。'
          case 'E_SESSION_LINKED_OTHER':
            return '这条会话已经归属其他项目，请刷新后重试。'
          case 'E_SESSION_DISCARDED':
            return '这次创建已取消，请重试。'
          case 'E_TASK_NOT_FOUND':
            return '项目不存在或你没有权限，请刷新后重试。'
          case 'E_ACCESS_DENIED':
            return '没有权限在这个项目里新建会话。'
          case 'E_UNAVAILABLE':
            return '服务暂时不可用，请稍后重试。'
          case 'E_WORKSPACE_UNAVAILABLE':
          case 'E_TASK_CWD':
            return '项目目录还没有准备好，请刷新后重试。'
          default:
            return '新建会话失败，请重试。'
        }
      }

      function showCreateError(taskId, error) {
        if (createErrorTimer !== null) clearTimeout(createErrorTimer)
        store.update({
          creatingTaskId: null,
          createError: { taskId, message: createErrorMessage(error) },
        })
        createErrorTimer = setTimeout(() => {
          const current = store.getSnapshot()
          if (current.createError !== null && current.createError.taskId === taskId) {
            store.update({ createError: null })
          }
          createErrorTimer = null
        }, 2600)
        if (typeof createErrorTimer === 'object' && createErrorTimer !== null
            && typeof createErrorTimer.unref === 'function') {
          createErrorTimer.unref()
        }
      }

      // 新建 / 分支期间禁止“空白 root 归档”兜底误伤尚未 link 的会话。
      function bumpInternal(delta) {
        const current = store.getSnapshot().internalActivity
        store.update({ internalActivity: Math.max(0, current + delta) })
      }

      function focusedSessionId() {
        const rows = Object.values(ctx.sessions.list.getSnapshot().byId ?? {})
        const focused = rows.find(row => (row.retainedBy?.mainView ?? 0) > 0)
        return focused === undefined ? null : focused.id
      }

      // 分支门禁：源会话在 Session 表里的 taskId 是唯一事实。先查项目，再 fork，
      // fork 成功后把 child 挂回同一项目；link 失败就归档 child 并向上抛错。
      const originalFork = typeof ctx.sessions?.fork === 'function'
        ? ctx.sessions.fork.bind(ctx.sessions) : null
      if (originalFork !== null) {
        try {
          ctx.sessions.fork = async opts => {
            // side chat 也走 sessions.fork，但不是项目分支；只放行已知的 side，
            // 其他带 origin 的调用仍走门禁，避免将来新增入口静默绕过 link。
            if (opts?.origin === 'side') {
              return originalFork(opts)
            }
            bumpInternal(1)
            try {
              const project = resultValue(await remote.getSessionProject({
                sessionId: opts?.sessionId,
              }))
              if (project?.taskId === null || project?.taskId === undefined) {
                throw new Error('E_SESSION_IS_MAIN')
              }
              if (project.archived === true) throw new Error('E_TASK_ARCHIVED')
              if (ctx.workspaces?.list?.getSnapshot?.()
                ?.archivedSessionIds?.includes(opts.sessionId) === true) {
                throw new Error('E_SESSION_ARCHIVED')
              }
              const child = await originalFork(opts)
              const childId = typeof child === 'string' ? child : child?.sessionId
              if (typeof childId !== 'string' || childId === '') {
                throw new Error('E_CREATE_FAILED')
              }
              try {
                resultValue(await remote.linkSessionBranch({
                  sourceSessionId: opts.sessionId,
                  childSessionId: childId,
                }))
              } catch (error) {
                try {
                  await ctx.uiWorkspace.archiveSession(childId)
                } catch { /* 归档失败不掩盖 link 失败 */ }
                throw error instanceof Error ? error : new Error(String(error))
              }
              return childId
            } finally {
              bumpInternal(-1)
            }
          }
        } catch (error) {
          ctx.logger.warn(
            `moss-workbench: cannot wrap sessions.fork: ${
              error instanceof Error ? error.message : error}`)
        }
      }

      const actions = {
        refresh,
        notify(message) {
          ctx.contextMenus?.notify?.(message)
        },
        openMain() {
          const state = store.getSnapshot()
          if (state.mainSessionId === null) {
            ctx.contextMenus?.notify?.('主会话还没有准备好，请稍后重试')
            return
          }
          // ledger 里的主会话可能还没进入 DSH catalog；直接 retain 会让整个 slot 崩掉。
          if (ctx.sessions.list.getSnapshot().byId?.[state.mainSessionId] === undefined) {
            ctx.contextMenus?.notify?.('主会话还在加载，请稍后重试')
            return
          }
          seenDone.add(state.mainSessionId)
          store.update({ seenDone: [...seenDone] })
          localAgent.actions.clearSelection()
          ctx.layout.selectPanel(null)
          ctx.uiWorkspace.openSession(state.mainSessionId)
        },
        openSession(sessionId) {
          // 与 openMain 同理：DSH catalog 不认识这条会话时 retain 会打崩 slot。
          if (ctx.sessions.list.getSnapshot().byId?.[sessionId] === undefined) return
          const state = store.getSnapshot()
          const parent = state.tasks.find(task =>
            (task.sessions ?? []).some(session => session.sessionId === sessionId))
          if (parent !== undefined && !state.expanded.includes(parent.taskId)) {
            store.update({ expanded: [...state.expanded, parent.taskId] })
          }
          seenDone.add(sessionId)
          store.update({ seenDone: [...seenDone] })
          localAgent.actions.clearSelection()
          ctx.layout.selectPanel(null)
          ctx.uiWorkspace.openSession(sessionId)
          if (typeof document !== 'undefined') {
            setTimeout(() => {
              document.querySelector(`[data-session-id="${sessionId}"]`)
                ?.scrollIntoView({ block: 'nearest' })
            }, 80)
          }
        },
        archiveSession(sessionId) {
          // 同步抛错也要变成 rejected Promise，否则 effect 里的 .catch 挂不上。
          return Promise.resolve().then(() => ctx.uiWorkspace.archiveSession(sessionId))
        },
        clearSeen(ids) {
          let changed = false
          for (const id of ids) {
            if (seenDone.delete(id)) changed = true
          }
          if (changed) store.update({ seenDone: [...seenDone] })
        },
        selectTask(taskId) {
          const state = store.getSnapshot()
          const expanded = new Set(state.expanded)
          if (state.selectedTaskId === taskId && expanded.has(taskId)) {
            expanded.delete(taskId)
          } else {
            expanded.add(taskId)
          }
          store.update({ selectedTaskId: taskId, expanded: [...expanded] })
          localAgent.actions.clearSelection()
          ctx.layout.selectPanel(TASK_PANEL)
        },
        expandTask(taskId) {
          const state = store.getSnapshot()
          if (state.expanded.includes(taskId)) return
          store.update({ expanded: [...state.expanded, taskId] })
        },
        rememberSessions(sessionIds) {
          const state = store.getSnapshot()
          const order = { ...state.order }
          let next = Object.keys(order).length
          let changed = false
          for (const sessionId of sessionIds) {
            if (!(sessionId in order)) {
              order[sessionId] = next++
              changed = true
            }
          }
          if (changed) store.update({ order })
        },
        openAttention() {
          localAgent.actions.clearSelection()
          ctx.layout.selectPanel(ATTENTION_PANEL)
        },
        async createTask(input) {
          const created = resultValue(await remote.createTask(input))
          await refresh()
          return created
        },
        async getTask(taskId) {
          return resultValue(await remote.getTask({ taskId }))
        },
        async updateTask(taskId, patch) {
          resultValue(await remote.updateTask({ taskId, ...patch }))
          await refresh()
        },
        /**
         * 项目行 `+`：让 DSH 建一条空白会话，再登记成该项目的 Worker。
         * 不弹表单、不预填内容；失败时不留下半成品会话。
         */
        async createTaskSession(taskId) {
          const state = store.getSnapshot()
          if (state.creatingTaskId !== null) return null
          const taskRow = state.tasks.find(task => task.taskId === taskId)
          if (taskRow === undefined) return null
          // 没有 MAIN 时不能建：session/created 会把这条例会话升格成 MAIN。
          if (state.mainSessionId === null) {
            showCreateError(taskId, new Error('E_NO_MAIN_SESSION'))
            return null
          }
          if (taskRow.archived === true) {
            showCreateError(taskId, new Error('E_TASK_ARCHIVED'))
            return null
          }
          const expanded = state.expanded.includes(taskId)
            ? state.expanded
            : [...state.expanded, taskId]
          store.update({ creatingTaskId: taskId, createError: null, expanded })
          bumpInternal(1)
          let sessionId = null
          let failure = null
          try {
            const task = resultValue(await remote.getTask({ taskId }))
            if (task.archived === true) {
              throw new Error('E_TASK_ARCHIVED')
            }
            if (typeof task.cwd !== 'string' || task.cwd === '') {
              throw new Error('E_WORKSPACE_UNAVAILABLE')
            }
            // 有 DSH workspace 时按 workspaceId 创建，打开后才是普通会话页面；
            // 没有时才退回 cwd。
            const options = task.workspaceId !== undefined && task.workspaceId !== null
              ? { workspaceId: task.workspaceId }
              : { cwd: task.cwd }
            const created = await ctx.sessions.create(options)
            sessionId = typeof created === 'string' ? created : created?.sessionId
            if (typeof sessionId !== 'string' || sessionId === '') {
              throw new Error('E_CREATE_FAILED')
            }
            resultValue(await remote.linkTaskSession({
              taskId,
              sessionId,
              cwd: task.cwd,
            }))
          } catch (error) {
            failure = error
          }
          if (failure !== null && sessionId !== null) {
            // link 的响应可能在服务端已提交后丢失；先问 discard：
            // 已归属本 Task 说明 link 实际成功；MAIN 或未知错误不归档。
            let discarded = false
            try {
              resultValue(await remote.discardTaskSession({ sessionId }))
              discarded = true
            } catch (discardError) {
              const code = discardError instanceof Error
                ? discardError.message : String(discardError)
              if (code === 'E_SESSION_LINKED') {
                // 只在本 Task 真的包含这条会话时才认作成功。
                try {
                  const check = resultValue(await remote.getTask({ taskId }))
                  const linked = (check.sessions ?? [])
                    .some(session => session.sessionId === sessionId)
                  if (linked) {
                    failure = null
                  } else {
                    failure = new Error('E_SESSION_LINKED_OTHER')
                  }
                } catch {
                  failure = new Error('E_SESSION_LINKED_OTHER')
                }
              }
              // MAIN / 已放弃 / 网络错误：状态未知，不归档，避免删掉可能仍有效的会话。
            }
            if (discarded) {
              try {
                await Promise.resolve(ctx.uiWorkspace.archiveSession(sessionId))
              } catch { /* 归档失败不阻塞错误提示 */ }
            }
          }
          if (failure !== null) {
            bumpInternal(-1)
            showCreateError(taskId, failure)
            return null
          }
          const current = store.getSnapshot()
          const expandedNow = current.expanded.includes(taskId)
            ? current.expanded
            : [...current.expanded, taskId]
          seenDone.add(sessionId)
          store.update({
            creatingTaskId: null,
            createError: null,
            expanded: expandedNow,
            seenDone: [...seenDone],
          })
          // 空白 root 兜底必须等侧栏数据里已出现这条新会话、并且已经打开它之后再解除，
          // 否则 refresh 失败/慢时会把刚 link 好的项目会话当空白 root 归档。
          try {
            await refresh()
            actions.openSession(sessionId)
          } finally {
            bumpInternal(-1)
          }
          return sessionId
        },
        async resolveAttention(attentionId, to = 'RESOLVED') {
          resultValue(await remote.resolveAttention({
            attentionId, to, by: 'user', reason: 'marked by user',
          }))
          await refresh()
        },
      }

      const injected = {
        workbench: store,
        actions,
        contextMenus: ctx.contextMenus,
        focusedSessionId,
        searchSessions: (query, signal) => ctx.sessions.search(query, signal),
        localAgent: { store: localAgent.store, actions: localAgent.actions },
      }
      ctx.effect(() => {
        void refresh()
        const timer = setInterval(() => { void refresh() }, 2500)
        return () => clearInterval(timer)
      }, 'moss-workbench: refresh')

      ctx.effect(() => localAgent.start(), 'moss-workbench: local agent')

      // 原生 session.new 快捷键仍会创建无归属会话；品牌接管后把它改成打开 Moss。
      // 读取 catalog 里的实际 binding，用户改键后依然匹配。
      ctx.effect(() => {
        if (typeof window === 'undefined'
            || typeof window.addEventListener !== 'function') return undefined
        function onKeyDown(event) {
          if (event.defaultPrevented || event.repeat) return
          const shortcuts = ctx.shortcuts
          if (shortcuts === undefined) return
          const row = shortcuts.catalog.getSnapshot()
            .find(item => item.id === 'session.new')
          const binding = row?.binding
          if (binding === null || binding === undefined) return
          if (binding.code !== event.code) return
          const modifiers = new Set(binding.modifiers)
          if (event.ctrlKey !== modifiers.has('control')
              || event.altKey !== modifiers.has('alt')
              || event.shiftKey !== modifiers.has('shift')
              || event.metaKey !== modifiers.has('meta')) return
          // 没有主会话时也不能让原生快捷键新开一个无归属会话。
          event.preventDefault()
          event.stopPropagation()
          if (store.getSnapshot().mainSessionId === null) return
          actions.openMain()
        }
        window.addEventListener('keydown', onKeyDown, true)
        return () => window.removeEventListener('keydown', onKeyDown, true)
      }, 'moss-workbench: brand owns new-session shortcut')

      // 主会话没有分支：原生 session.fork 快捷键同样拦在源头。
      ctx.effect(() => {
        if (typeof window === 'undefined'
            || typeof window.addEventListener !== 'function') return undefined
        function onKeyDown(event) {
          if (event.defaultPrevented || event.repeat) return
          const shortcuts = ctx.shortcuts
          if (shortcuts === undefined) return
          const state = store.getSnapshot()
          if (state.mainSessionId === null) return
          if (focusedSessionId() !== state.mainSessionId) return
          const row = shortcuts.catalog.getSnapshot()
            .find(item => item.id === 'session.fork')
          const binding = row?.binding
          if (binding === null || binding === undefined) return
          if (binding.code !== event.code) return
          const modifiers = new Set(binding.modifiers)
          if (event.ctrlKey !== modifiers.has('control')
              || event.altKey !== modifiers.has('alt')
              || event.shiftKey !== modifiers.has('shift')
              || event.metaKey !== modifiers.has('meta')) return
          event.preventDefault()
          event.stopPropagation()
        }
        window.addEventListener('keydown', onKeyDown, true)
        return () => window.removeEventListener('keydown', onKeyDown, true)
      }, 'moss-workbench: main has no fork shortcut')

      ctx.slots.inject('sidebar.workspaces', () => ctx.slots.register({
        name: 'sidebar.workspaces',
        priority: -1,
        inject: () => injected,
      }, WorkbenchSidebar))

      // 方案 B：顶部品牌行即主会话入口。用更低的优先级遮蔽官方品牌，
      // 名字槽同时负责状态点和“点击 = 打开 Moss”。
      ctx.slots.inject('sidebar.brand.mark', () => ctx.slots.register({
        name: 'sidebar.brand.mark',
        priority: -1,
      }, MossBrandMark))

      ctx.slots.inject('sidebar.brand.name', () => ctx.slots.register({
        name: 'sidebar.brand.name',
        priority: -1,
        inject: () => injected,
      }, MossBrandName))

      // 原生“新会话”行改为主会话入口；任务会话从任务行创建。
      ctx.slots.inject('sidebar.session.action', () => ctx.slots.register({
        name: 'sidebar.session.action',
        id: 'moss-main-session',
        inject: () => injected,
      }, MainSessionButton))

      ctx.slots.inject('main', () => ctx.slots.register({
        name: 'main',
        key: TASK_PANEL,
        inject: () => injected,
      }, TaskDetailPage))

      ctx.slots.inject('main', () => ctx.slots.register({
        name: 'main',
        key: ATTENTION_PANEL,
        inject: () => injected,
      }, AttentionPage))

      ctx.slots.inject('main', () => ctx.slots.register({
        name: 'main',
        key: LOCAL_PROJECT_PANEL,
        inject: () => injected,
      }, LocalProjectPage))

      ctx.slots.inject('main', () => ctx.slots.register({
        name: 'main',
        key: LOCAL_SESSION_PANEL,
        inject: () => injected,
      }, LocalSessionPage))

      ctx.slots.inject('sidebar.panellist', () => ctx.slots.register({
        name: 'sidebar.panellist',
        id: ATTENTION_PANEL,
        order: 20,
        label: () => '待处理',
        inject: () => injected,
      }, AttentionPanelIcon))

      ctx.slots.inject('sidebar.panellist.trailing', () => ctx.slots.register({
        name: 'sidebar.panellist.trailing',
        id: ATTENTION_PANEL,
        inject: () => injected,
      }, AttentionTrailing))

      // v37：展示层把 Moss Agent Envelope 渲染成 Assignment / Report block；
      // 仅改绘制文本，模型输入与 DSH JSONL 仍保留完整信封（供恢复与归因）。
      if (ctx.uiConversation?.userText?.register) {
        ctx.effect(() => ctx.uiConversation.userText.register(createMossEnvelopeRule()),
          'moss-workbench: agent envelope rule')
      }
      ctx.slots.inject('conversation.user.text.node', () => ctx.slots.register({
        name: 'conversation.user.text.node',
        key: MOSS_ENVELOPE_RULE_ID,
        priority: 100,
        inject: () => ({
          openArtifact: (targetSessionId, path) => {
            const sidebarRight = ctx.sidebarRight
              ?? (typeof ctx.get === 'function' ? ctx.get('sidebarRight') : undefined)
            if (!sidebarRight || typeof sidebarRight.openResource !== 'function') {
              throw new Error('moss-workbench: sidebarRight.openResource unavailable')
            }
            sidebarRight.openResource(mossSessionFileAddress(targetSessionId, path))
          },
        }),
      }, MossEnvelopeBlock))

      // 会话归属由创建入口决定，这里不再提供任务切换；原生工作区标签
      // 只保留静态的任务名，下拉菜单整体留空。
      ctx.slots.inject('conversation.hero.workspace', () => ctx.slots.register({
        name: 'conversation.hero.workspace',
        priority: -1,
        inject: () => ({}),
      }, () => null))
    }

    function AttentionTrailing({ workbench }) {
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      if (snapshot.attention.length === 0) return null
      return h('span', { className: 'mw-trailing-count' }, String(snapshot.attention.length))
    }

    exports.apply = apply
    exports.inject = [
      'slots', 'remote', 'uiWorkspace', 'layout', 'sessions', 'shortcuts',
      'contextMenus', 'workspaces', 'connection', 'uiConversation', 'sidebarRight',
    ]
    return module.exports
  },
  meta: () => ({
    stylesheets: {
      'moss-workbench.css': {
        text: () => `
/* 主会话没有分支入口：按 DSH chat 全部 locale 的 aria-label 精确隐藏原生分支按钮。 */
html[data-moss-no-branch] button[aria-label="在新对话中分支"],
html[data-moss-no-branch] button[aria-label="Branch into a new conversation"],
html[data-moss-no-branch] button[aria-label="新しい会話に分岐"],
html[data-moss-no-branch] button[aria-label="Pasar a una nueva conversación"],
html[data-moss-no-branch] button[aria-label="Lancez-vous dans une nouvelle conversation"],
html[data-moss-no-branch] button[aria-label="Verzweigen Sie in ein neues Gespräch"],
html[data-moss-no-branch] button[aria-label="Перейти к новому разговору"],
html[data-moss-no-branch] button[aria-label="Ramifique para uma nova conversa"]{display:none!important}
/* 断线自愈提示：顶部浮层，不改变 DSH 布局，不挡点击。 */
.mw-reconnect-banner{box-sizing:border-box;position:fixed;top:12px;left:50%;transform:translateX(-50%);z-index:80;display:flex;align-items:center;gap:8px;max-width:min(420px,calc(100vw - 32px));padding:8px 14px;border:0.5px solid var(--dsw-alias-border-l3);border-radius:var(--dsw-radius-md);background:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 12%,var(--dsw-alias-button-elevated-fill));color:var(--dsw-alias-label-primary);font-size:13px;line-height:20px;box-shadow:0 4px 16px rgba(0,0,0,.12);pointer-events:none}
.mw-reconnect-banner-dot{width:8px;height:8px;border-radius:50%;background:var(--dsw-alias-state-warn-primary);flex:none}
.mw-reconnect-banner-text{min-width:0;overflow-wrap:anywhere}
.mw-sidebar{display:flex;flex-direction:column;gap:1px;padding:4px 8px 12px;min-width:0}
.mw-row{display:flex;align-items:center;gap:6px;width:100%;min-width:0;height:32px;padding:0 8px;border:0;border-radius:var(--dsw-radius-md);background:transparent;background-clip:padding-box;color:var(--dsw-alias-label-primary);cursor:pointer;text-align:left;font:inherit;font-size:14px;line-height:20px}
.mw-row:hover{background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-row.selected{background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-session-row.is-archived{opacity:.55}
.mw-row:disabled{cursor:default;color:var(--dsw-alias-label-tertiary)}
.mw-row:disabled:hover{background-color:transparent}
.mw-row:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-2px}
.mw-brand-name{display:inline-flex;align-items:center;min-width:0}
.mw-brand-mark{display:inline-flex;align-items:center;justify-content:center;color:var(--dsw-alias-label-primary)}
[data-slot='sidebar.session.action']:has(.mw-main-session),
[data-slot-children='sidebar.session.action']:has(.mw-main-session){flex:1 1 auto;min-width:0;display:flex}
.mw-main-session{position:relative;flex:1 1 auto;width:100%;min-width:0;display:flex;align-items:center;justify-content:center;height:38px;padding:8px 12px;box-sizing:border-box;border:0.5px solid var(--dsw-alias-border-l3);border-radius:var(--dsw-radius-md);background:var(--dsw-alias-button-elevated-fill);color:var(--dsw-alias-label-primary);font:inherit;font-size:14px;font-weight:500;cursor:pointer}
.mw-main-session:hover{background:var(--dsw-alias-button-floating-hover)}
.mw-main-session:disabled{cursor:default;opacity:.55}
.mw-main-session:focus-visible{outline:var(--dsw-focus-ring-width) solid var(--dsw-focus-ring-color, var(--dsw-alias-state-business-primary));outline-offset:-2px}
.mw-main-session-label{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-main-session-light{position:absolute;top:6px;right:8px;width:8px;height:8px;border-radius:50%;pointer-events:none}
.mw-main-session-light.is-running{background:var(--dsw-alias-state-business-primary);animation:mw-main-light-breathe 2s ease-in-out infinite}
.mw-main-session-light.is-done{background:var(--dsw-alias-state-success-primary);box-shadow:0 0 0 2px color-mix(in srgb, var(--dsw-alias-state-success-primary) 22%, transparent)}
@keyframes mw-main-light-breathe{0%,100%{box-shadow:0 0 0 2px color-mix(in srgb, var(--dsw-alias-state-business-primary) 16%, transparent);opacity:.7}50%{box-shadow:0 0 0 5px color-mix(in srgb, var(--dsw-alias-state-business-primary) 8%, transparent);opacity:1}}
@media (prefers-reduced-motion: reduce){.mw-main-session-light.is-running{animation:none}}
.mw-icon{display:inline-flex;align-items:center;justify-content:center;width:16px;height:20px;flex:none;color:var(--dsw-alias-label-tertiary)}
.mw-task-row .mw-icon-active{color:var(--dsw-alias-state-business-primary)}
.mw-title{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-dot{display:inline-flex;align-items:center;justify-content:center;width:16px;height:16px;flex:none}
.mw-status-dot{width:6px;height:6px;border-radius:50%;flex:none}
.mw-status-dot.is-warning{background:var(--dsw-alias-state-warn-primary)}
.mw-status-dot.is-done{background:var(--dsw-alias-state-success-primary)}
.mw-status-dot.is-ended{background:var(--mw-local-offline)}
.mw-status-dot.is-ongoing{background:var(--dsw-alias-state-business-primary);animation:mw-main-light-breathe 2s ease-in-out infinite}
@media (prefers-reduced-motion: reduce){.mw-status-dot.is-ongoing{animation:none}}
.mw-error{display:flex;flex-direction:column;align-items:flex-start;gap:8px}
.mw-actions{display:flex;align-items:center;gap:1px;flex:none;opacity:0;visibility:hidden}
.mw-task-row{display:flex;align-items:center;gap:2px;min-width:0;border-radius:var(--dsw-radius-md);padding-right:4px}
.mw-task-row:hover,.mw-task-row.selected{background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-task-row:hover .mw-actions,.mw-task-row:focus-within .mw-actions,.mw-task-row.menu-open .mw-actions{opacity:1;visibility:visible}
.mw-task-main{display:flex;align-items:center;gap:6px;flex:1;min-width:0;height:32px;padding:0 8px;border:0;border-radius:var(--dsw-radius-md);background:transparent;color:var(--dsw-alias-label-primary);font:inherit;font-size:14px;line-height:20px;text-align:left;cursor:pointer}
.mw-task-main:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-2px}
.mw-icon-button{display:inline-flex;align-items:center;justify-content:center;width:22px;height:22px;padding:0;border:0;border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-secondary);cursor:pointer}
.mw-icon-button:hover{background-color:var(--dsw-alias-interactive-bg-hover);color:var(--dsw-alias-label-primary)}
.mw-icon-button:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-2px}
.mw-icon-button:disabled{opacity:.55;cursor:default}
.mw-icon-button:disabled:hover{background-color:transparent;color:var(--dsw-alias-label-secondary)}
.mw-spinner{display:inline-block;width:12px;height:12px;border:2px solid currentColor;border-right-color:transparent;border-radius:50%;animation:mw-spin .8s linear infinite}
.mw-create-error{color:var(--dsw-alias-state-error-primary)}
.mw-create-actions{display:flex;gap:8px;margin-top:4px}
@media (prefers-reduced-motion: reduce){.mw-spinner{animation-duration:2.4s}}
@keyframes mw-spin{to{transform:rotate(360deg)}}
.mw-session-row{padding-left:30px;color:var(--dsw-alias-label-secondary)}
.mw-session-row .mw-title{font-size:14px}
.mw-session-empty{margin:0 0 2px 30px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-flat-session{padding-left:8px}
.mw-flat-task{flex:none;max-width:45%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-group-head{display:flex;align-items:center;gap:4px;min-height:28px;padding:8px 8px 2px;color:var(--dsw-alias-label-tertiary);font-size:12px;line-height:18px;font-weight:500}
.mw-section-label{flex:none;max-width:45%;overflow:hidden;white-space:nowrap;transition:max-width .18s var(--ds-ease-in-out),opacity .12s var(--ds-ease-in-out),margin-right .18s var(--ds-ease-in-out)}
.mw-section-label-hidden{max-width:0;opacity:0;visibility:hidden;margin-right:-4px}
.mw-search-box{display:flex;align-items:center;gap:2px;flex:0 1 auto;min-width:28px;height:28px;margin-left:auto;border:1px solid transparent;border-radius:var(--dsw-radius-sm);cursor:text}
.mw-search-box:not(.expanded):hover{background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-search-box.expanded{flex:1;min-width:0;margin-left:0;padding:0 4px;background-color:var(--dsw-alias-bg-base);border-color:var(--dsw-alias-border-l2)}
.mw-group-head .mw-icon-button{width:26px;height:26px}
.mw-view-toggle{display:flex;padding:0 4px 4px}
.mw-view-toggle .mw-segmented{width:100%}
.mw-view-toggle .mw-segmented button{flex:1;padding:4px 10px;font-size:12px;line-height:18px}
.mw-count{display:inline-flex;align-items:center;justify-content:center;min-width:16px;height:16px;padding:0 4px;margin-left:2px;border-radius:8px;box-sizing:border-box;font-size:11px;line-height:16px;background:color-mix(in srgb, var(--dsw-alias-state-business-primary) 18%, transparent);color:var(--dsw-alias-state-business-primary)}
.mw-count.has-warn{background:color-mix(in srgb, var(--dsw-alias-state-warn-primary) 20%, transparent);color:var(--dsw-alias-state-warn-primary)}
.mw-segmented button.is-active .mw-count{background:rgba(255,255,255,.2);color:#fff}
.mw-segmented button.is-active .mw-count.has-warn{background:var(--dsw-alias-state-warn-primary);color:#fff}
.mw-search-button{display:inline-flex;align-items:center;justify-content:center;width:26px;height:26px;flex:none;padding:0;border:0;border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-secondary);cursor:pointer}
.mw-search-button:hover{color:var(--dsw-alias-label-primary)}
.mw-search-button:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-2px}
.mw-search-input{flex:1;min-width:0;height:26px;padding:0 2px;border:0;background:transparent;color:var(--dsw-alias-label-primary);font:inherit;font-size:13px;line-height:26px;outline:none}
.mw-search-input::placeholder{color:var(--dsw-alias-label-tertiary)}
.mw-search-clear{display:inline-flex;align-items:center;justify-content:center;width:24px;height:24px;flex:none;padding:0;border:0;border-radius:var(--dsw-radius-sm);background:transparent;color:var(--dsw-alias-label-tertiary);cursor:pointer}
.mw-search-clear:hover{color:var(--dsw-alias-label-primary);background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-group-actions{display:flex;align-items:center;gap:2px;margin-left:auto}
.mw-search-hit{height:auto;flex-direction:column;align-items:flex-start;gap:2px;padding:6px 8px}
.mw-search-hit-title{width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:14px;line-height:20px;color:var(--dsw-alias-label-primary)}
.mw-search-hit-sub{width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-hint{padding:6px 10px 10px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-create{display:flex;gap:4px;padding:0 4px 6px 8px}
.mw-create-input{flex:1;min-width:0;height:28px;padding:0 8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-primary);font:inherit;font-size:13px}
.mw-create-input:focus{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-1px}
.mw-create-submit{height:28px;padding:0 10px;border:0;border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-state-business-primary);color:var(--dsw-alias-label-primary-foreground);font:inherit;font-size:13px;cursor:pointer}
.mw-page{height:100%;overflow:auto;padding:32px 40px;box-sizing:border-box;color:var(--dsw-alias-label-primary)}
.mw-page-header{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;margin-bottom:24px}
.mw-page-header h1{margin:0;font-size:24px;line-height:32px;font-weight:600}
.mw-page-subtitle{margin-top:4px;color:var(--dsw-alias-label-tertiary);font-size:12px;line-height:18px}
.mw-page-actions{display:flex;gap:8px;flex:none;flex-wrap:wrap;justify-content:flex-end}
.mw-button{height:30px;padding:0 12px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-primary);font:inherit;font-size:13px;cursor:pointer}
.mw-button:hover{background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-button-ghost{border-color:transparent;background:transparent;color:var(--dsw-alias-label-secondary)}
.mw-button:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-section{margin:24px 0}
.mw-section h2{margin:0 0 8px;font-size:12px;line-height:18px;font-weight:500;color:var(--dsw-alias-label-tertiary)}
.mw-section p{margin:0;font-size:14px;line-height:22px;white-space:pre-wrap}
.mw-textarea{display:block;width:100%;min-height:64px;box-sizing:border-box;padding:8px 10px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-primary);font:inherit;font-size:14px;line-height:22px;resize:vertical}
.mw-textarea:focus{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-1px}
.mw-task-dialog{width:min(760px,calc(100vw - 48px));max-height:calc(100vh - 48px)}
.mw-dialog-body{display:flex;flex-direction:column;gap:20px;min-width:0}
.mw-field{display:flex;flex-direction:column;gap:8px;min-width:0}
.mw-field-label{font-size:13px;line-height:18px;font-weight:500;color:var(--dsw-alias-label-secondary)}
.mw-field-input,.mw-field-textarea{width:100%;box-sizing:border-box;padding:8px 10px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-primary);font:inherit;font-size:14px;line-height:22px}
.mw-field-input{height:40px}
.mw-field-textarea{min-height:140px;resize:vertical}
.mw-field-input:focus,.mw-field-textarea:focus{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:-1px}
.mw-field-hint{font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-prefs{display:flex;flex-direction:column;gap:20px;max-width:640px;min-width:0;padding:4px 0 24px}
.mw-prefs-header h2{margin:0;font-size:18px;line-height:26px;font-weight:600;color:var(--dsw-alias-label-primary)}
.mw-prefs-header p{margin:4px 0 0;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-segmented{display:inline-flex;gap:2px;padding:2px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);width:fit-content;max-width:100%}
.mw-segmented button{appearance:none;border:0;border-radius:calc(var(--dsw-radius-sm) - 2px);background:transparent;color:var(--dsw-alias-label-secondary);font:inherit;font-size:13px;line-height:20px;padding:5px 12px;cursor:pointer}
.mw-segmented button:hover:not(:disabled){background:var(--dsw-alias-card-fill-hover);color:var(--dsw-alias-label-primary)}
.mw-segmented button.is-active{background:var(--dsw-alias-state-business-primary);color:#fff}
.mw-segmented button:disabled{opacity:.55;cursor:default}
.mw-textarea-wrap{position:relative;min-width:0}
.mw-prefs-textarea{padding-bottom:30px;min-height:120px}
.mw-prefs-counter{position:absolute;right:10px;bottom:8px;font-size:11px;line-height:16px;color:var(--dsw-alias-label-tertiary);pointer-events:none}
.mw-prefs-counter.is-over{color:var(--dsw-alias-state-error-primary)}
.mw-prefs-error{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:8px 10px;border:1px solid var(--dsw-alias-state-error-primary);border-radius:var(--dsw-radius-sm);color:var(--dsw-alias-state-error-primary);font-size:13px;line-height:20px}
.mw-prefs-error-text{font-size:12px;line-height:18px;color:var(--dsw-alias-state-error-primary)}
.mw-prefs-success{padding:8px 10px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);color:var(--dsw-alias-state-business-primary);font-size:13px;line-height:20px}
.mw-prefs-advanced{border-top:1px solid var(--dsw-alias-border-l2);padding-top:12px}
.mw-prefs-advanced-toggle{appearance:none;border:0;background:transparent;padding:0;color:var(--dsw-alias-label-primary);font:inherit;font-size:13px;line-height:20px;font-weight:500;cursor:pointer}
.mw-prefs-advanced-body{display:flex;flex-direction:column;gap:14px;margin-top:12px}
.mw-prefs-layer{display:flex;flex-direction:column;gap:8px;padding:12px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base)}
.mw-prefs-layer-head{display:flex;align-items:center;gap:8px;min-width:0}
.mw-prefs-layer-name{font-size:13px;line-height:20px;font-weight:500;color:var(--dsw-alias-label-primary)}
.mw-prefs-tag{font-size:11px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-prefs-layer-head .mw-button{margin-left:auto}
.mw-prefs-footer{display:flex;align-items:center;gap:12px;padding-top:4px}
.mw-project-instructions-readonly{display:none}
@media (max-width:1023px) and (pointer:coarse){
  .mw-task-instructions-field,.mw-task-prompt-section,
  .mw-project-instructions-edit{display:none}
  .mw-project-instructions-readonly{display:block}
}
@media (max-width:767px){
  .mw-prefs{max-width:none;padding-bottom:16px}
  .mw-segmented{width:100%}
  .mw-segmented button{flex:1;padding-left:6px;padding-right:6px}
}
.mw-folder{display:flex;align-items:center;gap:8px;padding:9px 12px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-secondary);font-size:13px;line-height:20px}
.mw-folder-icon{display:inline-flex;color:var(--dsw-alias-label-tertiary)}
.mw-dialog-error{padding:8px 10px;border:1px solid var(--dsw-alias-state-error-primary);border-radius:var(--dsw-radius-sm);color:var(--dsw-alias-state-error-primary);font-size:13px;line-height:20px}
.mw-card{padding:12px 14px;margin-bottom:8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill);font-size:14px;line-height:22px}
.mw-card-row{display:flex;align-items:center;justify-content:space-between;gap:12px;width:100%;cursor:pointer;text-align:left;color:var(--dsw-alias-label-primary);font:inherit}
.mw-card-row:hover{background-color:var(--dsw-alias-card-fill-hover)}
.mw-card-title{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-card-action{flex:none;color:var(--dsw-alias-label-tertiary);font-size:12px;line-height:18px}
.mw-card-text{white-space:pre-wrap}
.mw-card-meta{margin-top:4px;color:var(--dsw-alias-label-tertiary);font-size:12px;line-height:18px;word-break:break-all}
.mw-empty{padding:32px 0;color:var(--dsw-alias-label-tertiary);font-size:14px}
.mw-attention{padding:14px 16px;margin-bottom:8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill)}
.mw-attention-title{font-size:14px;line-height:22px;font-weight:500}
.mw-attention-context{margin-top:4px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary);white-space:pre-wrap}
.mw-attention-body{margin-top:6px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-primary);white-space:pre-wrap;word-break:break-word}
.mw-attention-actions{display:flex;flex-wrap:wrap;gap:8px;margin-top:12px}
.mw-trailing-count{font-size:11px;line-height:16px;color:var(--dsw-alias-label-tertiary)}
/* 会话归属由创建入口决定：把原生工作区触发按钮收成静态标签。 */
button[aria-label="选择工作区"]{pointer-events:none;cursor:default}
button[aria-label="选择工作区"]>svg:last-child{display:none}
/* v22 移动办公：只在窄屏触屏生效；桌面布局完全不变。 */
.mw-page-actions-desktop{display:flex;gap:8px;flex-wrap:wrap;justify-content:flex-end}
.mw-page-actions-mobile{display:none}
.mw-mobile-only{display:none}
.mw-confirm-text{margin:0;font-size:14px;line-height:22px;color:var(--dsw-alias-label-secondary);white-space:pre-wrap}
.mw-confirm-title{margin:0;font-size:15px;line-height:22px;font-weight:500;color:var(--dsw-alias-label-primary);white-space:pre-wrap}
@media (max-width: 1023px) and (pointer: coarse) {
  .mw-page{padding:16px 16px calc(16px + env(safe-area-inset-bottom))}
  .mw-page-header{flex-direction:column;align-items:stretch;gap:12px;margin-bottom:16px}
  .mw-page-header h1{font-size:20px;line-height:28px}
  .mw-page-actions{justify-content:flex-end}
  .mw-page-actions-desktop{display:none}
  .mw-page-actions-mobile{display:flex;justify-content:flex-end;width:100%}
  .mw-mobile-only{display:flex}
  .mw-button,.mw-row,.mw-create-submit{min-height:44px}
  .mw-button{padding:0 14px;font-size:14px}
  .mw-icon-button,.mw-search-button,.mw-search-clear{min-width:44px;min-height:44px}
  .mw-actions{opacity:1;visibility:visible}
  .mw-task-row{min-height:44px}
  .mw-task-main{height:44px}
  .mw-sidebar{padding:4px 4px 12px}
  .mw-row{height:44px;font-size:15px}
  .mw-search-input{height:44px;font-size:15px}
  .mw-search-box{height:44px}
  .mw-group-head{min-height:44px}
  .mw-create-input{height:44px;font-size:15px}
  .mw-task-dialog{width:100vw;max-width:100vw;height:100dvh;max-height:100dvh;border-radius:0;margin:0}
  .mw-confirm-dialog{width:calc(100vw - 32px);max-width:420px;height:auto;max-height:calc(100dvh - 48px);border-radius:var(--dsw-radius-lg);margin:auto}
  .mw-dialog-body{gap:16px}
  .mw-field-textarea{min-height:96px}
  .mw-section{margin:20px 0}
  .mw-section p,.mw-card-text,.mw-attention-body{font-size:15px;line-height:24px}
  .mw-attention-body{max-height:40dvh;overflow:auto}
  .mw-card{padding:14px 16px}
  .mw-attention{padding:16px}
  .mw-attention-actions .mw-button{flex:1 1 auto}
  .mw-reconnect-banner{top:calc(12px + env(safe-area-inset-top))}
  .mw-empty{padding:24px 0}
}
/* v37：Agent 信封消息保持右侧位置，以独立彩色卡片展示；隐藏信封与内部字段。 */
:is([data-chat-flow-kind="user"]:has(.mw-envelope-block), [data-chat-flow-kind="steering"]:has(.mw-envelope-block)) [data-slot-factory="conversation.chat.user.content"]>div:has([data-message-bubble] .mw-envelope-block){max-width:min(620px,92%)!important;width:100%!important}
:is([data-chat-flow-kind="user"]:has(.mw-envelope-block), [data-chat-flow-kind="steering"]:has(.mw-envelope-block)) [data-message-bubble]:has(.mw-envelope-block){max-width:none!important;width:100%!important;padding:0!important;background:transparent!important;border-radius:0!important;white-space:normal!important;word-break:normal!important}
.mw-envelope-compact{display:block;min-width:0;max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-envelope-block{--env-accent:var(--dsw-alias-state-business-primary);--env-bg:color-mix(in srgb,var(--dsw-alias-state-business-primary) 6%,var(--dsw-alias-bg-base));--env-border:color-mix(in srgb,var(--dsw-alias-state-business-primary) 30%,var(--dsw-alias-border-l2));--env-border-strong:color-mix(in srgb,var(--dsw-alias-state-business-primary) 44%,var(--dsw-alias-border-l2));--env-shadow:0 3px 14px color-mix(in srgb,var(--dsw-alias-state-business-primary) 10%,transparent),0 1px 2px rgba(0,0,0,.05);position:relative;box-sizing:border-box;display:block;width:min(620px,92%);max-width:100%;margin:0;padding:13px 15px 14px;text-align:left;white-space:normal;color:var(--dsw-alias-label-primary);background:var(--env-bg);border:1px solid var(--env-border);border-radius:15px;box-shadow:var(--env-shadow);transition:border-color .16s ease,box-shadow .16s ease;font-size:14px;line-height:22px}
:is([data-chat-flow-kind="user"], [data-chat-flow-kind="steering"]):has(.mw-envelope-block) .mw-envelope-block{width:100%}
@media (hover:hover){.mw-envelope-block:hover{border-color:var(--env-border-strong);box-shadow:0 6px 20px color-mix(in srgb,var(--env-accent) 13%,transparent),0 1px 2px rgba(0,0,0,.05)}}
.mw-envelope-block.is-assignment{--env-accent:var(--dsw-alias-state-business-primary);--env-bg:color-mix(in srgb,var(--dsw-alias-state-business-primary) 6%,var(--dsw-alias-bg-base));--env-border:color-mix(in srgb,var(--dsw-alias-state-business-primary) 30%,var(--dsw-alias-border-l2));--env-border-strong:color-mix(in srgb,var(--dsw-alias-state-business-primary) 44%,var(--dsw-alias-border-l2));--env-shadow:0 3px 14px color-mix(in srgb,var(--dsw-alias-state-business-primary) 10%,transparent),0 1px 2px rgba(0,0,0,.05)}
.mw-envelope-block.is-report{--env-accent:var(--dsw-alias-state-success-primary);--env-bg:color-mix(in srgb,var(--dsw-alias-state-success-primary) 6%,var(--dsw-alias-bg-base));--env-border:color-mix(in srgb,var(--dsw-alias-state-success-primary) 30%,var(--dsw-alias-border-l2));--env-border-strong:color-mix(in srgb,var(--dsw-alias-state-success-primary) 44%,var(--dsw-alias-border-l2));--env-shadow:0 3px 14px color-mix(in srgb,var(--dsw-alias-state-success-primary) 10%,transparent),0 1px 2px rgba(0,0,0,.05)}
.mw-envelope-block.is-report.is-failed{--env-accent:var(--dsw-alias-state-error-primary);--env-bg:color-mix(in srgb,var(--dsw-alias-state-error-primary) 6%,var(--dsw-alias-bg-base));--env-border:color-mix(in srgb,var(--dsw-alias-state-error-primary) 30%,var(--dsw-alias-border-l2));--env-border-strong:color-mix(in srgb,var(--dsw-alias-state-error-primary) 44%,var(--dsw-alias-border-l2));--env-shadow:0 3px 14px color-mix(in srgb,var(--dsw-alias-state-error-primary) 10%,transparent),0 1px 2px rgba(0,0,0,.05)}
.mw-envelope-head{display:flex;align-items:flex-start;gap:8px;min-width:0;margin-bottom:5px}
.mw-envelope-identity{display:flex;align-items:center;flex-wrap:wrap;gap:8px;min-width:0;flex:1}
.mw-envelope-icon{display:inline-flex;align-items:center;justify-content:center;width:26px;height:26px;border-radius:8px;flex:none;color:var(--env-accent);background:color-mix(in srgb,var(--env-accent) 14%,transparent);box-shadow:inset 0 0 0 1px color-mix(in srgb,var(--env-accent) 16%,transparent)}
.mw-envelope-icon svg{width:14px;height:14px;display:block}
.mw-envelope-title{font-size:13px;font-weight:650;line-height:22px;letter-spacing:.01em;color:var(--dsw-alias-label-primary)}
.mw-envelope-status{display:inline-flex;align-items:center;gap:4px;height:21px;padding:0 8px;border-radius:999px;font-size:11px;font-weight:600;line-height:21px;background:color-mix(in srgb,var(--env-accent) 13%,transparent);color:var(--env-accent);flex:none}
.mw-envelope-status::before{content:"";width:5px;height:5px;border-radius:50%;background:currentColor;flex:none}
.mw-envelope-status.is-neutral{background:color-mix(in srgb,var(--dsw-alias-label-tertiary) 14%,transparent);color:var(--dsw-alias-label-secondary)}
.mw-envelope-actions{display:flex;align-items:center;gap:2px;flex:none;margin:-2px -4px 0 0}
.mw-envelope-copy{appearance:none;display:inline-flex;align-items:center;justify-content:center;width:28px;height:28px;padding:0;border:0;border-radius:7px;background:transparent;color:var(--dsw-alias-label-tertiary);cursor:pointer;transition:background .14s ease,color .14s ease;font:inherit}
.mw-envelope-copy svg{width:13px;height:13px;display:block;flex:none}
.mw-envelope-copy .copy-check{display:none}
.mw-envelope-copy:hover{background:color-mix(in srgb,var(--env-accent) 11%,transparent);color:var(--env-accent)}
.mw-envelope-copy:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-envelope-copy.is-copied{color:var(--env-accent)}
.mw-envelope-copy.is-copied .copy-icon{display:none}
.mw-envelope-copy.is-copied .copy-check{display:block}
.mw-envelope-meta{display:flex;flex-wrap:wrap;align-items:center;gap:4px 8px;margin:0 0 10px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary);overflow-wrap:anywhere}
.mw-envelope-reason{display:inline-flex;align-items:center;padding:1px 6px;border-radius:5px;background:color-mix(in srgb,var(--dsw-alias-state-error-primary) 11%,transparent);color:var(--dsw-alias-state-error-primary);font-weight:500;overflow-wrap:anywhere}
.mw-envelope-body-wrap{position:relative;display:block}
.mw-envelope-body{display:block;white-space:pre-wrap;overflow-wrap:anywhere;color:var(--dsw-alias-label-primary);font-size:14px;line-height:22px}
.mw-envelope-body-wrap.is-collapsed .mw-envelope-body{max-height:176px;overflow:hidden}
.mw-envelope-body-wrap.is-collapsed::after{content:"";position:absolute;left:0;right:0;bottom:33px;height:46px;pointer-events:none;background:linear-gradient(to bottom,transparent,var(--env-bg))}
.mw-envelope-toggle{appearance:none;display:inline-flex;align-items:center;gap:3px;margin-top:5px;padding:4px 8px 4px 2px;border:0;border-radius:6px;background:transparent;color:var(--env-accent);cursor:pointer;font:inherit;font-size:12px;font-weight:500;line-height:20px}
.mw-envelope-toggle svg{width:14px;height:14px;display:block;transition:transform .18s ease}
.mw-envelope-toggle[aria-expanded="true"] svg{transform:rotate(180deg)}
.mw-envelope-toggle:hover{background:color-mix(in srgb,var(--env-accent) 10%,transparent)}
.mw-envelope-toggle:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-envelope-artifacts{display:flex;align-items:flex-start;flex-wrap:wrap;gap:5px 6px;margin-top:11px;padding-top:10px;border-top:1px solid color-mix(in srgb,var(--env-accent) 16%,transparent);color:var(--dsw-alias-label-tertiary);font-size:12px;line-height:18px}
.mw-envelope-artifacts-label{display:inline-flex;align-items:center;height:24px;color:var(--dsw-alias-label-tertiary);flex:none}
.mw-envelope-artifact{appearance:none;display:inline-flex;align-items:center;gap:4px;max-width:100%;min-height:24px;padding:2px 7px;border:1px solid transparent;border-radius:6px;background:color-mix(in srgb,var(--env-accent) 8%,transparent);color:var(--dsw-alias-label-secondary);font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:11.5px;line-height:18px;cursor:pointer;transition:background .14s ease,border-color .14s ease,color .14s ease}
.mw-envelope-artifact svg{width:12px;height:12px;display:block;flex:none;opacity:.72}
.mw-envelope-artifact span{overflow-wrap:anywhere}
.mw-envelope-artifact:hover{background:color-mix(in srgb,var(--env-accent) 14%,transparent);border-color:color-mix(in srgb,var(--env-accent) 24%,transparent);color:var(--env-accent)}
.mw-envelope-artifact:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-envelope-artifact-more{appearance:none;display:inline-flex;align-items:center;min-height:24px;padding:2px 7px;border:1px dashed color-mix(in srgb,var(--env-accent) 30%,var(--dsw-alias-border-l2));border-radius:6px;background:transparent;color:var(--env-accent);cursor:pointer;font:inherit;font-size:11.5px;font-weight:500;line-height:18px}
.mw-envelope-artifact-more:hover{background:color-mix(in srgb,var(--env-accent) 10%,transparent)}
.mw-envelope-artifact-more:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-envelope-artifacts-overflow{display:inline-flex;align-items:center;min-height:24px;color:var(--dsw-alias-label-tertiary);font-size:11.5px;line-height:18px}
.mw-envelope-sr-only{position:absolute;width:1px;height:1px;padding:0;margin:-1px;overflow:hidden;clip:rect(0,0,0,0);white-space:nowrap;border:0}
.mw-envelope-notice{position:fixed;left:50%;bottom:calc(96px + env(safe-area-inset-bottom,0px));transform:translateX(-50%);z-index:30;padding:5px 10px;border-radius:8px;background:var(--dsw-alias-label-primary);color:var(--dsw-alias-bg-base);font-size:12px;line-height:18px;white-space:nowrap;box-shadow:0 6px 18px rgba(0,0,0,.16);pointer-events:none}
@media (max-width:767px){
  :is([data-chat-flow-kind="user"]:has(.mw-envelope-block), [data-chat-flow-kind="steering"]:has(.mw-envelope-block)) [data-slot-factory="conversation.chat.user.content"]>div:has([data-message-bubble] .mw-envelope-block){max-width:94%!important}
  .mw-envelope-block{padding:12px 13px 13px}
  .mw-envelope-copy{width:32px;height:32px}
  .mw-envelope-toggle{min-height:44px}
}
@media (prefers-reduced-motion:reduce){
  .mw-envelope-block,.mw-envelope-copy,.mw-envelope-artifact,.mw-envelope-toggle svg{transition:none}
}
/* v47：只读本地 Agent 项目/会话；沿用 v38 柔和状态色与设备图标。 */
:root{
  --mw-local-online:#2E7D5E;
  --mw-local-online-bg:rgba(46,125,94,.10);
  --mw-local-offline:#75807A;
  --mw-local-offline-bg:rgba(117,128,122,.10);
}
body[data-ds-dark-theme]{
  --mw-local-online:#79AD91;
  --mw-local-online-bg:rgba(121,173,145,.13);
  --mw-local-offline:#7C8580;
  --mw-local-offline-bg:rgba(124,133,128,.13);
}
.mw-local-device-icon{display:block;flex:none;color:var(--mw-local-offline)}
.mw-local-device-icon.is-connected{color:var(--mw-local-online)}
.mw-local-device-icon.is-offline,.mw-local-device-icon.is-unavailable{color:var(--mw-local-offline)}
.mw-local-status-dot{display:inline-block;width:8px;height:8px;border-radius:50%;flex:none;background:var(--mw-local-offline)}
.mw-local-status-dot.is-connected{background:var(--mw-local-online)}
.mw-local-status-dot.is-offline,.mw-local-status-dot.is-unavailable{background:var(--mw-local-offline)}
.mw-local-project-icon{width:16px;height:16px;display:inline-flex;align-items:center;justify-content:center}
.mw-local-project-row{padding-right:4px}
.mw-local-project-main{width:100%}
.mw-local-archived{margin-left:auto;flex:none;font-size:11px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-local-session-row{min-width:0}
.mw-local-session-row .mw-title{font-size:14px}
.mw-local-session-error{display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.mw-local-placeholder-row{color:var(--dsw-alias-label-secondary);height:32px;padding:0 8px}
.mw-local-placeholder-row .mw-title{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-placeholder-icon{display:inline-flex;align-items:center;justify-content:center;width:16px;height:16px;flex:none}
.mw-local-sidebar-hint,.mw-local-sidebar-error{margin:0}
.mw-local-sidebar-error{display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.mw-local-inline-retry{height:24px;padding:0 8px;font-size:12px;line-height:18px}
.mw-page.mw-local-page{max-width:920px;margin:0 auto}
.mw-local-page .mw-page-header h1{font-size:20px;line-height:28px;font-weight:650;min-width:0;max-width:100%}
.mw-local-page .mw-page-header>div:first-child{min-width:0;max-width:100%}
.mw-local-page .mw-page-header{margin-bottom:12px}
.mw-local-title-row{display:inline-flex;align-items:center;gap:8px;min-width:0;max-width:100%}
.mw-local-title-text{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-oneline{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.mw-local-pill{display:inline-flex;align-items:center;height:22px;padding:0 8px;border-radius:999px;font-size:11px;line-height:22px;font-weight:500;white-space:nowrap;flex:none}
.mw-local-pill.is-readonly,.mw-local-pill.is-neutral{background:color-mix(in srgb,var(--dsw-alias-label-tertiary) 12%,transparent);color:var(--dsw-alias-label-secondary)}
.mw-local-pill.is-warn{background:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 16%,transparent);color:var(--dsw-alias-state-warn-primary)}
.mw-local-pill.is-success{background:color-mix(in srgb,var(--dsw-alias-state-success-primary) 16%,transparent);color:var(--dsw-alias-state-success-primary)}
.mw-local-description{margin:0 0 20px;font-size:14px;line-height:22px;color:var(--dsw-alias-label-primary);white-space:pre-wrap;overflow-wrap:anywhere;display:-webkit-box;-webkit-line-clamp:3;-webkit-box-orient:vertical;overflow:hidden}
.mw-local-description.is-muted{color:var(--dsw-alias-label-tertiary)}
.mw-local-info-block{padding:12px 14px;margin:0 0 20px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill)}
.mw-local-info-label{font-size:12px;line-height:18px;font-weight:500;color:var(--dsw-alias-label-tertiary);margin-bottom:4px}
.mw-local-info-status{display:flex;align-items:center;gap:8px;font-size:14px;line-height:22px;color:var(--dsw-alias-label-primary);min-width:0}
.mw-local-info-status span:last-child{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-capability{margin-top:4px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary);display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.mw-local-capability-error{color:var(--dsw-alias-label-tertiary)}
.mw-local-section{margin:24px 0}
.mw-local-section-head{display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:8px;min-height:28px}
.mw-local-section-head h2{margin:0;font-size:12px;line-height:18px;font-weight:500;color:var(--dsw-alias-label-tertiary)}
.mw-local-section-actions{display:flex;align-items:center;gap:8px;flex-wrap:wrap;justify-content:flex-end}
.mw-local-todo-filter{margin:0}
.mw-local-todo-filter button{padding:3px 10px;font-size:12px;line-height:18px}
.mw-local-card-list{display:flex;flex-direction:column;gap:8px}
.mw-local-card{display:block;box-sizing:border-box;width:100%;padding:12px 14px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill);color:var(--dsw-alias-label-primary);font:inherit;text-align:left;min-width:0}
.mw-local-card-button{cursor:pointer}
.mw-local-card-button:hover{background-color:var(--dsw-alias-card-fill-hover)}
.mw-local-card-button:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-local-card-row{display:flex;align-items:center;gap:8px;min-width:0;flex-wrap:wrap}
.mw-local-card-title{flex:1;min-width:0;font-size:14px;line-height:22px;font-weight:500;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-card-title.mw-local-clamp-2{white-space:normal;overflow-wrap:anywhere}
.mw-local-card-preview{margin-top:4px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary);overflow-wrap:anywhere;white-space:pre-wrap}
.mw-local-card-preview.mw-local-clamp-2{display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.mw-local-card-preview.mw-local-oneline{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.mw-local-card-meta{margin-top:4px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary);overflow-wrap:anywhere}
.mw-local-card-status{display:inline-flex;align-items:center;gap:4px;flex:none;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-local-card-status.is-running{color:var(--dsw-alias-state-business-primary)}
.mw-local-more-error{display:flex;align-items:center;gap:8px;margin-top:8px;font-size:12px;line-height:18px;color:var(--dsw-alias-state-error-primary)}
.mw-local-block-error{display:flex;align-items:center;gap:8px;flex-wrap:wrap;padding:0 0 8px}
.mw-local-empty{padding:24px 0;color:var(--dsw-alias-label-tertiary);font-size:14px;line-height:22px}
.mw-local-empty.mw-error{align-items:flex-start;gap:10px;display:flex;flex-direction:column}
.mw-local-empty-title{font-size:14px;line-height:22px;color:var(--dsw-alias-label-primary);margin-bottom:4px}
.mw-local-empty-hint{font-size:13px;line-height:20px;color:var(--dsw-alias-label-tertiary)}
.mw-local-status-note{padding:12px 14px;margin-bottom:16px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill);color:var(--dsw-alias-label-secondary);font-size:14px;line-height:22px}
.mw-local-status-actions{display:flex;gap:8px}
.mw-local-session-shell{display:flex;flex-direction:column;height:100%;min-height:0}
.mw-local-context-bar{display:flex;align-items:center;justify-content:space-between;gap:12px;height:36px;min-height:36px;padding:0 24px;box-sizing:border-box;border-bottom:1px solid var(--dsw-alias-border-l2);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-secondary);font-size:12px;line-height:18px;flex:none}
.mw-local-context-status{display:inline-flex;align-items:center;gap:6px;min-width:0;overflow:hidden}
.mw-local-context-status span:last-child{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-session-content{flex:1;min-height:0;height:auto;overflow:auto}
.mw-local-session-head{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;margin-bottom:20px}
.mw-local-session-head-text{min-width:0}
.mw-local-session-title-row{display:flex;align-items:center;gap:8px;min-width:0;flex-wrap:wrap}
.mw-local-session-title{margin:0;font-size:20px;line-height:28px;font-weight:650;color:var(--dsw-alias-label-primary);min-width:0;max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-session-meta{margin-top:4px;display:flex;align-items:center;gap:2px;flex-wrap:wrap;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-local-link{appearance:none;display:inline-block;max-width:100%;border:0;background:transparent;padding:0;margin:0;color:var(--dsw-alias-state-business-primary);font:inherit;font-size:12px;line-height:18px;cursor:pointer;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;vertical-align:bottom}
.mw-local-link:hover{text-decoration:underline}
.mw-local-link:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-local-session-actions{display:flex;gap:8px;flex:none}
.mw-local-result-card{background:var(--dsw-alias-card-fill)}
.mw-local-result-status{font-size:12px;line-height:18px;font-weight:500;color:var(--dsw-alias-label-secondary);margin-bottom:4px}
.mw-local-result-text{font-size:14px;line-height:22px;color:var(--dsw-alias-label-primary);white-space:pre-wrap;overflow-wrap:anywhere}
.mw-local-clamp-4{display:-webkit-box;-webkit-line-clamp:4;-webkit-box-orient:vertical;overflow:hidden}
.mw-local-clamp-2{display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.mw-local-expand{appearance:none;border:0;background:transparent;padding:2px 0;margin-top:4px;color:var(--dsw-alias-state-business-primary);font:inherit;font-size:12px;line-height:18px;cursor:pointer}
.mw-local-expand:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-local-stream-status{display:inline-flex;align-items:center;gap:5px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary);flex:none}
.mw-local-stream-dot{display:inline-block;width:6px;height:6px;border-radius:50%;background:currentColor}
.mw-local-stream-status.is-live{color:var(--mw-local-online)}
.mw-local-stream-status.is-connecting{color:var(--dsw-alias-label-tertiary)}
.mw-local-stream-status.is-reconnecting{color:var(--dsw-alias-state-warn-primary)}
.mw-local-stream-banner{padding:8px 12px;margin-bottom:8px;border:1px solid color-mix(in srgb,var(--dsw-alias-state-warn-primary) 35%,var(--dsw-alias-border-l2));border-radius:var(--dsw-radius-sm);background:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 8%,transparent);color:var(--dsw-alias-label-secondary);font-size:12px;line-height:18px}
.mw-local-stream-error{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-bottom:8px}
.mw-local-event-list{border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill);overflow:hidden}
.mw-local-event{display:flex;align-items:flex-start;gap:10px;padding:10px 12px;border-bottom:1px solid var(--dsw-alias-border-l2);font-size:13px;line-height:20px;min-width:0}
.mw-local-event:last-child{border-bottom:0}
.mw-local-event-time{flex:none;width:82px;font-size:12px;line-height:20px;color:var(--dsw-alias-label-tertiary);font-variant-numeric:tabular-nums;white-space:nowrap}
.mw-local-event-body{flex:1;min-width:0;overflow-wrap:anywhere}
.mw-local-event-meta{display:flex;align-items:center;gap:6px;min-width:0}
.mw-local-event-dot{display:inline-block;width:6px;height:6px;border-radius:50%;background:var(--dsw-alias-label-tertiary);flex:none}
.mw-local-event-label{font-size:12px;line-height:20px;font-weight:500;color:var(--dsw-alias-label-secondary)}
.mw-local-event-summary{margin-top:2px;color:var(--dsw-alias-label-primary);white-space:pre-wrap;overflow-wrap:anywhere}
@media (max-width:1023px) and (pointer:coarse){
  .mw-local-project-row,.mw-local-placeholder-row{min-height:44px}
  .mw-local-project-main{height:44px}
  .mw-local-placeholder-row{height:44px}
  .mw-local-card-button,.mw-local-todo-card,.mw-local-event-summary,.mw-local-expand,.mw-local-link{min-height:40px}
  .mw-local-todo-filter button,.mw-local-inline-retry{min-height:40px}
  .mw-local-card-button{padding:14px 16px}
  .mw-local-context-bar{padding:0 16px}
  .mw-local-session-head{flex-direction:column;align-items:stretch;gap:12px}
  .mw-local-session-actions{justify-content:flex-end}
  .mw-local-section-actions{width:100%;justify-content:space-between}
  .mw-page.mw-local-page{padding-left:16px;padding-right:16px}
  .mw-local-event-time{width:70px}
}
@media (max-width:767px){
  .mw-page.mw-local-page{padding:14px 14px calc(16px + env(safe-area-inset-bottom))}
  .mw-local-context-bar{padding:0 14px}
  .mw-local-title-text{white-space:normal;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;overflow-wrap:anywhere}
  .mw-local-session-title{white-space:normal;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;overflow-wrap:anywhere}
  .mw-local-card-row{align-items:flex-start}
  .mw-local-event{gap:8px;padding:10px}
  .mw-local-event-time{width:64px}
}
`,
      },
    },
  }),
})
