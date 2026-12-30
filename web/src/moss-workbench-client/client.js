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
    const LOCAL_SESSION_PANEL = 'moss-local-session'
    const NODE_STATUS_LABELS = {
      online: '在线', offline: '离线', incompatible: '版本不兼容',
      revoked: '已撤销', unknown: '状态未知',
    }
    function nodeStatusLabel(status) {
      return NODE_STATUS_LABELS[status] ?? NODE_STATUS_LABELS.unknown
    }
    function isLocalTask(task) {
      return task?.nodeId !== undefined && task?.nodeId !== null && task.nodeId !== 'server'
    }
    function nodeInfoOf(task) {
      const node = task?.node && typeof task.node === 'object' ? task.node : {}
      const nodeId = task?.nodeId ?? node.nodeId ?? 'server'
      const builtin = nodeId === 'server' || node.builtin === true
      const status = builtin ? 'online' : (node.status ?? task?.nodeStatus ?? 'unknown')
      return {
        nodeId,
        name: builtin ? (node.name ?? '服务器（内置）') : (node.name ?? nodeId),
        status,
        reason: node.reason ?? task?.nodeReason ?? null,
        lastSeenAt: node.lastSeenAt ?? task?.lastSeenAt ?? null,
        version: node.version ?? node.agentVersion ?? null,
        agentVersion: node.agentVersion ?? node.version ?? null,
        dshVersion: node.dshVersion ?? null,
        mossHome: node.mossHome ?? null,
        builtin,
      }
    }
    function formatLastSeen(value) {
      if (value === null || value === undefined || value === '') return '尚未连接'
      const time = typeof value === 'number' ? value : Date.parse(String(value))
      if (!Number.isFinite(time)) return String(value)
      const diffMs = Math.max(0, Date.now() - time)
      const minutes = Math.floor(diffMs / 60000)
      if (minutes < 1) return '刚刚'
      if (minutes < 60) return `${minutes} 分钟前`
      const hours = Math.floor(minutes / 60)
      if (hours < 24) return `${hours} 小时前`
      const days = Math.floor(hours / 24)
      if (days < 30) return `${days} 天前`
      try {
        return new Date(time).toLocaleDateString('zh-CN')
      } catch {
        return String(value)
      }
    }
    function nodeStatusDetail(info) {
      if (info.builtin) return '在线'
      switch (info.status) {
        case 'online': return '在线 · 刚刚活跃'
        case 'offline': return info.lastSeenAt
          ? `离线 · 上次在线 ${formatLastSeen(info.lastSeenAt)}`
          : '离线 · 尚未连接'
        case 'incompatible': return '版本不兼容，请升级 moss node 后重试。'
        case 'revoked': return '已撤销'
        case 'unknown': return info.reason ?? '暂时无法确认节点状态，请稍后重试。'
        default: return info.reason ?? '暂时无法确认节点状态，请稍后重试。'
      }
    }
    function nodeStatusWarning(info) {
      if (info.builtin) return null
      switch (info.status) {
        case 'offline': return '节点离线，暂时无法打开会话或读取文件。'
        case 'incompatible': return '节点版本不兼容，暂时无法打开会话或读取文件。'
        case 'revoked': return '节点已撤销，无法访问项目会话和文件。'
        case 'unknown': return '暂时无法确认节点状态，请稍后重试。'
        default: return null
      }
    }
    function nodeFolderTitle(task) {
      const info = nodeInfoOf(task)
      if (info.builtin) return '运行节点：服务器（内置） · 在线'
      switch (info.status) {
        case 'online': return `运行节点：${info.name} · 在线`
        case 'offline': return info.lastSeenAt
          ? `运行节点：${info.name} · 离线，上次在线 ${formatLastSeen(info.lastSeenAt)}`
          : `运行节点：${info.name} · 离线，尚未连接`
        case 'incompatible': return `运行节点：${info.name} · ${info.reason ?? '版本不兼容，请升级 moss node 后重试。'}`
        case 'revoked': return `运行节点：${info.name} · ${info.reason ?? '已撤销'}`
        default: return `运行节点：${info.name} · 状态未知${info.reason ? `：${info.reason}` : ''}`
      }
    }
    function ProjectFolderIcon({ task, active }) {
      const info = nodeInfoOf(task)
      const status = info.status
      const label = nodeFolderTitle(task)
      const folderPath = 'M6 4h4l2 2h6a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H6a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1z'
      const screenPath = 'M5 7a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H6a1 1 0 0 1-1-1V7z'
      const basePath = 'M3 19h18'
      const children = []
      if (info.builtin) {
        children.push(h('path', {
          key: 'folder', d: folderPath, fill: 'none', stroke: 'currentColor',
          strokeWidth: 1.6, strokeLinejoin: 'round',
        }))
      } else {
        children.push(h('path', {
          key: 'screen', d: screenPath, fill: 'none', stroke: 'currentColor',
          strokeWidth: 1.6, strokeLinejoin: 'round',
        }))
        children.push(h('path', {
          key: 'base', d: basePath, fill: 'none', stroke: 'currentColor',
          strokeWidth: 1.6, strokeLinecap: 'round',
        }))
        let mark = null
        if (status === 'offline') {
          mark = { d: 'M4 4l16 16', strokeWidth: 1.8 }
        } else if (status !== 'online') {
          if (status === 'incompatible') {
            mark = { d: 'M12 9v4m0 2.5v.5', strokeWidth: 2 }
          } else if (status === 'revoked') {
            mark = { d: 'M9.5 10l5 5m0-5l-5 5', strokeWidth: 2 }
          } else {
            mark = {
              d: 'M10.2 10.5a1.8 1.8 0 1 1 2.8 1.5c-.6.4-1 .8-1 1.5m0 1.4v.3',
              strokeWidth: 1.8,
            }
          }
        }
        if (mark) {
          children.push(h('path', {
            key: 'mark', d: mark.d, fill: 'none', stroke: 'currentColor',
            strokeWidth: mark.strokeWidth, strokeLinecap: 'round', strokeLinejoin: 'round',
          }))
        }
      }
      return h('svg', {
        key: 'project-node',
        className: `mw-node-folder is-${info.builtin ? 'server' : status}${active ? ' is-active' : ''}`,
        width: 16,
        height: 16,
        viewBox: '0 0 24 24',
        role: 'img',
        title: label,
        'aria-label': label,
        'data-node-status': info.builtin ? 'server' : status,
        'data-node-id': info.nodeId,
      }, children)
    }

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
    function sessionRunningIds(statuses, sessions, tasks) {
      const byId = sessions?.byId ?? {}
      const running = new Set()
      for (const [sessionId, status] of statuses ?? []) {
        if (status?.running === true) running.add(sessionId)
      }
      for (const [sessionId, summary] of Object.entries(byId)) {
        if (summary?.running === true) running.add(sessionId)
      }
      for (const task of tasks ?? []) {
        for (const session of task.sessions ?? []) {
          if (session?.running === true) running.add(session.sessionId)
        }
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
      method('listConfirmations', 'ListConfirmationsRequest'),
      method('createLocalSession', 'CreateLocalSessionRequest'),
      method('updateTask', 'UpdateTaskRequest'),
      method('linkTaskSession', 'LinkTaskSessionRequest'),
      method('discardTaskSession', 'DiscardTaskSessionRequest'),
      method('getSessionProject', 'GetSessionProjectRequest'),
      method('linkSessionBranch', 'LinkSessionBranchRequest'),
      method('resolveAttention', 'ResolveAttentionRequest'),
      method('getResultPack', 'GetResultPackRequest'),
      method('markSessionRead', 'MarkSessionReadRequest'),
      method('renameLocalSession', 'RenameLocalSessionRequest'),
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
      activeLocalSession: null,
      localRename: null,
      localDelete: null,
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
      const taskId = task?.taskId
      const localTitle = typeof session.title === 'string' ? session.title.trim() : ''
      if (isLocalTask(task) && localTitle && localTitle !== taskId) return localTitle
      const display = sessions.byId?.[session.sessionId]?.displayTitle
      if (display && display !== taskId) return display
      if (localTitle && localTitle !== taskId) return localTitle
      return '新会话'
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

    function localRenameErrorText(error) {
      const code = error instanceof Error ? error.message : String(error)
      switch (code) {
        case 'E_SESSION_TITLE_INVALID': return '会话标题不能为空或过长。'
        case 'E_NODE_HOST_NOT_READY': return '本地 Host 尚未就绪，请稍后重试。'
        case 'E_NODE_OFFLINE': return '节点离线，暂时无法重命名。'
        case 'E_NODE_INCOMPATIBLE': return '节点版本不兼容，暂时无法重命名。'
        case 'E_NODE_REVOKED': return '节点已撤销，无法重命名。'
        case 'E_SESSION_RENAME_TIMEOUT': return '节点响应超时，请重试。'
        default: return '重命名失败，请重试。'
      }
    }

    function LocalRenameDialog(props) {
      const { request, actions } = props
      const [title, setTitle] = useState(request.currentTitle ?? '')
      const [saving, setSaving] = useState(false)
      const [error, setError] = useState(null)
      const trimmed = title.trim()
      const tooLong = [...trimmed].length > 200
      const canSubmit = trimmed !== '' && !tooLong && !saving
      async function submit() {
        if (!canSubmit) return
        setSaving(true)
        setError(null)
        try {
          await actions.renameLocalSession(request.sessionId, trimmed)
          actions.closeLocalRename()
        } catch (failure) {
          setError(localRenameErrorText(failure))
        } finally {
          setSaving(false)
        }
      }
      return h(Modal, {
        open: true,
        onClose: () => { if (!saving) actions.closeLocalRename() },
        title: '重命名会话',
        closeLabel: '关闭',
        className: 'mw-task-dialog',
        footer: [
          h(Button, {
            key: 'cancel',
            variant: 'outline',
            onClick: () => actions.closeLocalRename(),
            disabled: saving,
          }, '取消'),
          h(Button, {
            key: 'save',
            variant: 'primary',
            onClick: () => { void submit() },
            disabled: !canSubmit,
          }, saving ? '保存中…' : '保存'),
        ],
      }, h('div', { className: 'mw-dialog-body' }, [
        h('div', { key: 'title', className: 'mw-field' }, [
          h('label', { key: 'label', className: 'mw-field-label', htmlFor: 'mw-rename-title' },
            '会话标题'),
          h('input', {
            key: 'input',
            id: 'mw-rename-title',
            className: 'mw-field-input',
            value: title,
            placeholder: '输入会话标题',
            disabled: saving,
            maxLength: 200,
            'data-modal-autofocus': '',
            onChange: event => setTitle(event.target.value),
            onKeyDown: event => {
              if (event.key === 'Enter') {
                event.preventDefault()
                void submit()
              }
            },
          }),
          tooLong
            ? h('div', { key: 'long', className: 'mw-field-hint' }, '会话标题最多 200 个字符。')
            : null,
        ]),
        error === null
          ? null
          : h('div', { key: 'error', className: 'mw-dialog-error', role: 'alert' }, error),
      ]))
    }

    function localDeleteErrorText(error) {
      const code = error instanceof Error ? error.message : String(error)
      switch (code) {
        case 'E_UNAVAILABLE': return '会话运行中，不能删除。'
        case 'E_NODE_OFFLINE': return '节点离线，暂时无法删除。'
        case 'E_ACCESS_DENIED': return '没有权限删除这个会话。'
        default: return '删除失败，请重试。'
      }
    }

    function LocalDeleteDialog({ request, actions }) {
      const [saving, setSaving] = useState(false)
      const [error, setError] = useState(null)
      async function submit() {
        if (saving) return
        setSaving(true)
        setError(null)
        try {
          await actions.deleteLocalSession(request.sessionId)
          actions.closeLocalDelete()
        } catch (failure) {
          setError(localDeleteErrorText(failure))
        } finally {
          setSaving(false)
        }
      }
      return h(Modal, {
        open: true,
        onClose: () => { if (!saving) actions.closeLocalDelete() },
        title: '删除会话？',
        closeLabel: '关闭',
        className: 'mw-task-dialog mw-confirm-dialog',
        footer: [
          h(Button, {
            key: 'cancel',
            variant: 'outline',
            onClick: () => { if (!saving) actions.closeLocalDelete() },
            disabled: saving,
          }, '取消'),
          h(Button, {
            key: 'delete',
            variant: 'primary',
            onClick: () => { void submit() },
            disabled: saving,
          }, saving ? '删除中…' : '删除会话'),
        ],
      }, h('div', { className: 'mw-dialog-body' }, [
        h('p', { key: 'title', className: 'mw-confirm-title' },
          `删除「${request.title || request.sessionId}」？`),
        h('p', { key: 'text', className: 'mw-confirm-text' },
          '删除后，这个会话将无法在 Moss 中访问；本地文件和会话记录不会被删除。'),
        error === null
          ? null
          : h('div', { key: 'error', className: 'mw-dialog-error', role: 'alert' }, error),
      ]))
    }

    function WorkbenchSidebar(props) {
      const { workbench, actions } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const sessions = props.useSessions(state => state)
      const statuses = props.useSessionStatus(state => state)
      const runningSessions = useMemo(
        () => sessionRunningIds(statuses, sessions, snapshot.tasks),
        [statuses, sessions, snapshot.tasks])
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
      const archivedSessionIds = useMemo(() => {
        const ids = new Set(workspaces?.archivedSessionIds ?? [])
        for (const task of snapshot.tasks) {
          for (const session of task.sessions ?? []) {
            if (session?.archived === true) ids.add(session.sessionId)
          }
        }
        return ids
      }, [workspaces, snapshot.tasks])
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
        for (const task of snapshot.tasks) {
          for (const session of task.sessions ?? []) {
            if (session?.pendingInteraction === true) set.add(session.sessionId)
          }
        }
        return set
      }, [snapshot.attention, snapshot.tasks, statuses])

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
            else if ((status?.completionUnread === true || session.completionUnread === true)
                && !seenDone.has(sessionId)) state = 'done'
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

      function renderDot(session) {
        const sessionId = session?.sessionId
        const status = statuses.get(sessionId)
        return statusDot({
          needs: needsSessions.has(sessionId),
          running: runningSessions.has(sessionId),
          done: (status?.completionUnread === true || session?.completionUnread === true)
            && !seenDone.has(sessionId),
          focused: focusedSession === sessionId
            || snapshot.activeLocalSession?.sessionId === sessionId,
        })
      }

      // 项目会话行使用 DSH 原生会话右键菜单（置顶 / 重命名 / 已读 / 分支 / 归档）。
      // 主会话是自绘入口按钮，不挂菜单。
      function openSessionMenuAt(session, task, point) {
        const menus = props.contextMenus
        if (menus === undefined || typeof menus.open !== 'function') return
        // DSH 自动命名前 displayTitle 可能就是 Task id；与左栏一致地回退到「新会话」。
        const rawTitle = sessions.byId?.[session.sessionId]?.displayTitle
        const localTitle = typeof session.title === 'string' ? session.title.trim() : ''
        const displayTitle = typeof rawTitle === 'string' && rawTitle !== ''
            && rawTitle !== task?.taskId
          ? rawTitle
          : (localTitle && localTitle !== task?.taskId
            ? localTitle
            : (task === null ? '新会话' : sessionLabel(session, task, sessions)))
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
      } else if (shownTasks.length === 0) {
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
            h('span', { key: 'dot', className: 'mw-dot' }, renderDot(session)),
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
      for (const task of tasks) {
        // 与 DSH 原生侧栏一致：选中的背景只给唯一一个会话行 / 打开的项目详情行；
        // 项目行只把前导图标点亮，表示它包含当前会话。
        const isSelected = taskPanelOpen && snapshot.selectedTaskId === task.taskId
        const containsFocused = focusedTaskId === task.taskId
        const archived = task.archived === true
        const busy = snapshot.creatingTaskId !== null
        const creating = snapshot.creatingTaskId === task.taskId
        const taskNode = nodeInfoOf(task)
        const localNodeBlocked = !taskNode.builtin && taskNode.status !== 'online'
        const showNew = !archived && snapshot.mainSessionId !== null
        const creatable = showNew && !localNodeBlocked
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
              title: nodeFolderTitle(task),
              'aria-label': nodeFolderTitle(task),
            }, h(ProjectFolderIcon, { task, active: containsFocused })),
            h('span', { key: 'title', className: 'mw-title' }, task.title),
          ]),
          h('span', { key: 'actions', className: 'mw-actions' }, [
            showNew ? h(IconButton, {
              key: 'new',
              title: localNodeBlocked ? nodeStatusDetail(taskNode)
                : creating ? '正在新建会话…' : busy ? '正在新建另一个会话…' : '新建会话',
              disabled: busy || !creatable,
              onClick: () => { if (creatable) void actions.createTaskSession(task.taskId) },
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
            h('span', { key: 'dot', className: 'mw-dot' }, renderDot(session)),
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
        snapshot.localRename === null ? null : h(LocalRenameDialog, {
          key: `rename-${snapshot.localRename.sessionId}`,
          request: snapshot.localRename,
          actions,
        }),
        snapshot.localDelete === null ? null : h(LocalDeleteDialog, {
          key: `delete-${snapshot.localDelete.sessionId}`,
          request: snapshot.localDelete,
          actions,
        }),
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
      const [nodes, setNodes] = useState([])
      const [preference, setPreference] = useState(null)
      const [selectedNode, setSelectedNode] = useState('')
      const [nodesLoading, setNodesLoading] = useState(false)
      const [nodesError, setNodesError] = useState(false)
      const [saving, setSaving] = useState(false)
      const [error, setError] = useState(null)
      const descriptionTooLong = charCount(description) > 8000
      const localNodes = nodes.filter(node => node.builtin !== true && node.nodeId !== 'server')
      const availableNodes = localNodes.filter(node => node.status === 'online')
      const choiceNodes = [
        { nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true },
        ...(availableNodes.length > 0 ? localNodes : []),
      ]
      const pref = preference?.defaultNodeId ?? null
      let preferenceWarning = null
      if (preference?.unavailable) {
        const unavailable = preference.unavailable
        const reason = unavailable.reason ?? nodeStatusLabel(unavailable.status)
        preferenceWarning = `默认节点「${unavailable.name ?? unavailable.nodeId}」${reason}；新建项目时需要另选节点或等它上线。`
      } else if (pref !== null && pref !== 'server'
          && !availableNodes.some(node => node.nodeId === pref)) {
        const target = localNodes.find(node => node.nodeId === pref)
        preferenceWarning = target
          ? `默认节点「${target.name}」${target.reason ?? nodeStatusLabel(target.status)}；新建项目时需要另选节点或等它上线。`
          : '默认节点不可用；新建项目时需要另选节点或等它上线。'
      }

      useEffect(() => {
        if (!open) return undefined
        setTitle('')
        setDescription('')
        setSelectedNode('')
        setSaving(false)
        setError(null)
        setNodes([])
        setPreference(null)
        setNodesError(false)
        setNodesLoading(true)
        let cancelled = false
        const loadNodes = async () => {
          if (typeof fetch !== 'function') {
            if (!cancelled) { setNodesLoading(false); setNodes([{ nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true }]); setSelectedNode('server') }
            return
          }
          try {
            const response = await fetch('/portal/api/nodes', { credentials: 'same-origin', cache: 'no-store' })
            const data = await response.json().catch(() => ({}))
            if (cancelled) return
            if (!response.ok) {
              setNodesError(true)
              setNodes([{ nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true }])
              setSelectedNode('')
              setNodesLoading(false)
              return
            }
            const list = Array.isArray(data.nodes) ? data.nodes : []
            const prefView = data.preference ?? null
            setNodes(list)
            setPreference(prefView)
            let initial = ''
            if (prefView?.unavailable) {
              initial = ''
            } else if (typeof prefView?.defaultNodeId === 'string' && prefView.defaultNodeId !== '') {
              const chosen = list.find(node => node.nodeId === prefView.defaultNodeId)
              if (chosen && (chosen.builtin === true || chosen.status === 'online')) initial = chosen.nodeId
            } else {
              initial = list.some(node => node.nodeId === 'server') ? 'server' : ''
            }
            setSelectedNode(initial)
          } catch {
            if (!cancelled) {
              setNodesError(true)
              setNodes([{ nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true }])
              setSelectedNode('')
            }
          } finally {
            if (!cancelled) setNodesLoading(false)
          }
        }
        void loadNodes()
        return () => { cancelled = true }
      }, [open])

      function createProjectErrorMessage(failure) {
        const code = failure instanceof Error ? failure.message : String(failure)
        if (code === 'E_ACCESS_DENIED') return '没有权限创建项目。'
        if (code === 'E_WORKSPACE_UNAVAILABLE' || code === 'E_TASK_CWD') {
          return '项目目录还没有准备好，请刷新后重试。'
        }
        if (code === 'E_NODE_OFFLINE') return '节点离线，暂时无法创建本地项目。'
        if (code === 'E_NODE_INCOMPATIBLE') return '节点版本不兼容，请先升级 moss node 后重试。'
        if (code === 'E_NODE_REVOKED') return '节点已撤销，无法创建本地项目。'
        if (code === 'E_NODE_UNKNOWN_STATUS' || code === 'E_NODE_UNKNOWN') return '暂时无法确认节点状态，请稍后重试。'
        if (code === 'E_DEFAULT_NODE_UNAVAILABLE') return '默认节点不可用；新建项目时需要另选节点或等它上线。'
        if (code === 'E_PROJECT_DIR_INVALID' || code === 'E_PROJECT_DIR_CREATE_FAILED'
            || code === 'E_PROJECT_DIR_SYMLINK' || code === 'E_PROJECT_DIR_NOT_DIRECTORY'
            || code === 'E_PROJECT_DIR_TRAVERSAL' || code === 'E_PROJECT_DIR_OUTSIDE_HOME'
            || code === 'E_PROJECT_DIR_ABSOLUTE' || code === 'E_PROJECT_DIR_CONFLICT'
            || code === 'E_PROJECT_DIR_IN_USE' || code === 'E_PROJECT_DIR_NOT_DIRECTORY') {
          return '目录存在同名文件或无法访问'
        }
        return '创建失败，请重试。'
      }

      async function submit() {
        if (saving) return
        if (title.trim() === '') {
          setError('项目名称不能为空')
          return
        }
        if (selectedNode === '') {
          setError('请选择运行节点')
          return
        }
        if (descriptionTooLong) {
          setError('项目描述最多 8000 字符')
          return
        }
        setSaving(true)
        setError(null)
        try {
          await onCreate({
            title: title.trim(),
            description: description.trim(),
            nodeId: selectedNode,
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

      const canSubmit = !saving && !nodesLoading && !nodesError && title.trim() !== '' && selectedNode !== '' && !descriptionTooLong
      const noAvailableLocal = !nodesLoading && !nodesError && availableNodes.length === 0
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
            disabled: !canSubmit,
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
        h('div', { key: 'node', className: 'mw-field mw-task-node-field' }, [
          h('label', {
            key: 'label', className: 'mw-field-label', htmlFor: 'mw-task-node',
          }, '运行节点'),
          nodesLoading
            ? h('div', { key: 'loading', className: 'mw-field-hint' }, '正在加载节点…')
            : h('select', {
              key: 'select',
              id: 'mw-task-node',
              className: 'mw-field-input mw-field-select',
              value: selectedNode,
              disabled: saving,
              onChange: event => setSelectedNode(event.target.value),
            }, [
              selectedNode === '' ? h('option', { key: 'placeholder', value: '' }, '请选择运行节点') : null,
              ...choiceNodes.map(node => {
                const usable = node.builtin === true || node.status === 'online'
                return h('option', {
                  key: node.nodeId,
                  value: node.nodeId,
                  disabled: !usable,
                  title: node.reason ?? undefined,
                }, node.builtin === true
                  ? '服务器（始终可用）'
                  : `${node.name ?? node.nodeId} · ${nodeStatusLabel(node.status)}${usable ? '' : '（不可选）'}`)
              }),
            ]),
          preferenceWarning !== null
            ? h('div', { key: 'pref-warning', className: 'mw-field-hint mw-prefs-error-text', role: 'alert' }, preferenceWarning)
            : null,
          noAvailableLocal
            ? h('div', { key: 'no-local', className: 'mw-field-hint' },
              '还没有可用的本地节点，先到 设置 → 节点 配对。')
            : null,
          nodesError
            ? h('div', { key: 'nodes-error', className: 'mw-field-hint mw-prefs-error-text', role: 'alert' }, '节点列表加载失败，请稍后重试。')
            : null,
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

    function TaskDetailPage(props) {
      const { workbench, actions } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const sessions = props.useSessions(state => state)
      const statuses = props.useSessionStatus(state => state)
      const runningSessions = useMemo(
        () => sessionRunningIds(statuses, sessions, snapshot.tasks),
        [statuses, sessions, snapshot.tasks])
      const useWorkspaces = props.useWorkspaces ?? (selector => selector({}))
      const workspaces = useWorkspaces(state => state)
      const pinnedSessionIds = useMemo(
        () => new Set(workspaces?.pinnedSessionIds ?? []), [workspaces])
      const archivedSessionIds = useMemo(() => {
        const ids = new Set(workspaces?.archivedSessionIds ?? [])
        for (const task of snapshot.tasks) {
          for (const session of task.sessions ?? []) {
            if (session?.archived === true) ids.add(session.sessionId)
          }
        }
        return ids
      }, [workspaces, snapshot.tasks])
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
      const taskNode = nodeInfoOf(task)
      const localNodeBlocked = !taskNode.builtin && taskNode.status !== 'online'
      const creatable = !archived && snapshot.mainSessionId !== null
      const canCreateSession = creatable && !localNodeBlocked
      const busy = snapshot.creatingTaskId !== null
      const creating = snapshot.creatingTaskId === task.taskId
      const newSessionButton = creatable
        ? h('button', {
          key: 'new-session',
          type: 'button',
          className: 'mw-button',
          disabled: busy || !canCreateSession,
          title: localNodeBlocked ? nodeStatusDetail(taskNode) : undefined,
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
      for (const task of snapshot.tasks) {
        for (const session of task.sessions ?? []) {
          if (session?.pendingInteraction === true) needsSessions.add(session.sessionId)
        }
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
          { id: 'new-session', label: '新建会话', disabled: !canCreateSession || busy },
          { id: 'archive', label: '归档项目' },
          { id: 'main', label: '回到主会话' },
          { id: 'refresh', label: '刷新' },
        ]

      function selectMobileAction(id) {
        setMenuOpen(false)
        if (id === 'new-session' && canCreateSession && !busy) {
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
        h('section', { key: 'node-info', className: 'mw-section mw-task-node-info' }, [
          h('h2', { key: 'h' }, '运行节点'),
          taskNode.builtin
            ? h('div', { key: 'server', className: 'mw-node-info-row mw-node-info-status' }, [
              h('span', {
                key: 'dot',
                className: 'mw-node-dot is-online',
                'aria-hidden': 'true',
              }),
              h('span', { key: 'value', className: 'mw-node-info-value' }, '服务器（内置） · 在线'),
            ])
            : h('div', { key: 'grid', className: 'mw-node-info-grid' }, [
              h('div', { key: 'name', className: 'mw-node-info-row mw-node-info-status' }, [
                h('span', {
                  key: 'dot',
                  className: `mw-node-dot is-${taskNode.status}`,
                  'aria-hidden': 'true',
                }),
                h('span', { key: 'value', className: `mw-node-info-value is-${taskNode.status}` },
                  `${taskNode.name} · ${nodeStatusLabel(taskNode.status)}`),
              ]),
              h('div', { key: 'seen', className: 'mw-node-info-row' }, [
                h('span', { key: 'label', className: 'mw-node-info-label' }, '上次在线'),
                h('span', { key: 'value', className: 'mw-node-info-value' },
                  formatLastSeen(taskNode.lastSeenAt)),
              ]),
              taskNode.agentVersion
                ? h('div', { key: 'ver', className: 'mw-node-info-row' }, [
                  h('span', { key: 'label', className: 'mw-node-info-label' }, '版本'),
                  h('span', { key: 'value', className: 'mw-node-info-value' }, taskNode.agentVersion),
                ])
                : null,
              h('div', { key: 'home', className: 'mw-node-info-row' }, [
                h('span', { key: 'label', className: 'mw-node-info-label' }, 'Moss 主目录'),
                h('span', {
                  key: 'value',
                  className: 'mw-node-info-value mw-ellipsis',
                  title: taskNode.mossHome ?? '',
                }, taskNode.mossHome ?? '—'),
              ]),
              h('div', { key: 'pdir', className: 'mw-node-info-row' }, [
                h('span', { key: 'label', className: 'mw-node-info-label' }, '项目目录'),
                h('span', {
                  key: 'value',
                  className: 'mw-node-info-value mw-ellipsis',
                  title: task.projectDir ?? '',
                }, task.projectDir ?? '—'),
              ]),
              taskNode.reason
                ? h('div', { key: 'reason', className: 'mw-node-info-row' }, [
                  h('span', { key: 'label', className: 'mw-node-info-label' }, '状态说明'),
                  h('span', { key: 'value', className: 'mw-node-info-value mw-prefs-error-text' },
                    taskNode.reason),
                ])
                : null,
              nodeStatusWarning(taskNode)
                ? h('div', {
                  key: 'warn',
                  className: `mw-node-info-warn is-${taskNode.status}`,
                }, nodeStatusWarning(taskNode))
                : null,
            ]),
        ]),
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
                      done: (status?.completionUnread === true
                          || session.completionUnread === true)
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
        () => sessionRunningIds(statuses, sessions, snapshot.tasks),
        [statuses, sessions, snapshot.tasks])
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

    function localOpenError(code) {
      switch (code) {
        case 'E_NODE_OFFLINE':
          return { code, title: '节点离线，暂时无法打开这个会话。', detail: '请确认 Mac 上的 moss node 正在运行后重试。', retry: true }
        case 'E_NODE_INCOMPATIBLE':
          return { code, title: '节点版本不兼容，暂时无法打开这个会话。', detail: '请升级 moss node 后重试。', retry: true }
        case 'E_NODE_REVOKED':
          return { code, title: '节点已撤销，无法访问这个本地会话。', detail: '如需继续本地工作，请重新配对节点。', retry: false }
        case 'E_SESSION_NOT_FOUND':
        case 'E_NOT_FOUND':
          return { code, title: '这个会话不可用，可能已被归档或无权访问。', detail: '', retry: false }
        case 'E_ACCESS_DENIED':
          return { code, title: '没有权限打开这个会话。', detail: '', retry: false }
        case 'E_NODE_UNKNOWN_STATUS':
        case 'E_NODE_UNKNOWN':
          return { code, title: '暂时无法确认节点状态，请稍后重试。', detail: '节点状态刷新后会自动更新。', retry: true }
        case 'E_NODE_CONNECTION':
          return { code, title: '与本地节点的连接中断。', detail: '', retry: true }
        default:
          return { code: code ?? 'E_NODE_CONNECTION', title: '与本地节点的连接中断。', detail: '', retry: true }
      }
    }

    function LocalSessionPanel(props) {
      const { workbench } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const active = snapshot.activeLocalSession
      if (!active) {
        return h('div', { className: 'mw-page' }, [
          h(PageHeader, { key: 'header', title: '本地会话', actions: [] }),
          h('div', { key: 'empty', className: 'mw-hint' }, '请从项目里打开本地会话。'),
        ])
      }
      const task = snapshot.tasks.find(item => item.taskId === active.taskId)
      const info = nodeInfoOf(task ?? { nodeId: active.nodeId })
      const label = info.builtin ? '在线' : nodeStatusLabel(info.status)
      return h('div', { className: 'mw-local-session', 'data-local-session': active.sessionId }, [
        h('div', { key: 'context', className: 'mw-local-session-bar' }, [
          h('div', { key: 'node', className: 'mw-local-session-node' },
            `${info.name} · ${label}`),
          h('div', { key: 'kind', className: 'mw-local-session-kind' }, '本地会话'),
        ]),
        h('div', { key: 'body', className: 'mw-local-session-body' }, [
          h('div', { key: 'state', className: 'mw-local-session-state', role: 'status' },
            `正在打开 ${info.name} 上的本地会话…`),
        ]),
      ])
    }

    function NodesSection() {
      const [state, setState] = useState({ status: 'loading', error: null, nodes: [], preference: {}, pairing: {}, defaults: {} })
      const [refreshing, setRefreshing] = useState(false)
      const [refreshError, setRefreshError] = useState(null)
      const [pairing, setPairing] = useState(null)
      const [pairingBusy, setPairingBusy] = useState(false)
      const [pairingError, setPairingError] = useState(null)
      const [copied, setCopied] = useState(false)
      const [revoking, setRevoking] = useState(null)
      const [busyNode, setBusyNode] = useState(null)
      const [revokeError, setRevokeError] = useState(null)
      const [prefBusy, setPrefBusy] = useState(false)
      const [prefError, setPrefError] = useState(null)
      const [tick, setTick] = useState(() => Date.now())
      const copiedTimer = useRef(null)
      const stateRef = useRef(state)
      stateRef.current = state
      const load = async (silent = false) => {
        if (typeof fetch !== 'function') {
          if (!silent) setState({ status: 'error', error: '无法加载节点。你的登录仍然有效。', nodes: [], preference: {}, pairing: {}, defaults: {} })
          return
        }
        try {
          const response = await fetch('/portal/api/nodes', { credentials: 'same-origin', cache: 'no-store' })
          const data = await response.json().catch(() => ({}))
          if (!response.ok) {
            if (response.status === 403) {
              if (!silent) setState({ status: 'error', error: '没有权限管理节点。', nodes: [], preference: {}, pairing: {}, defaults: {} })
              else setRefreshError('刷新失败，请重试。')
              return
            }
            throw new Error(data.error ?? 'E_NODE_LOAD')
          }
          setRefreshError(null)
          const nextPairing = data.pairing ?? {}
          if (nextPairing.active !== true) setPairing(null)
          setState({
            status: 'ready', error: null,
            nodes: Array.isArray(data.nodes) ? data.nodes : [],
            preference: data.preference ?? {},
            pairing: nextPairing,
            defaults: data.defaults ?? {},
          })
        } catch {
          if (stateRef.current.status === 'ready' || silent) {
            setRefreshError('刷新失败，请重试。')
          } else {
            setState({ status: 'error', error: '无法加载节点。你的登录仍然有效。', nodes: [], preference: {}, pairing: {}, defaults: {} })
          }
        }
      }
      useEffect(() => {
        void load()
        const timer = setInterval(() => {
          if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return
          void load(true)
        }, 5000)
        return () => clearInterval(timer)
      }, [])
      useEffect(() => {
        const timer = setInterval(() => setTick(Date.now()), 1000)
        return () => clearInterval(timer)
      }, [])
      useEffect(() => () => {
        if (copiedTimer.current !== null) clearTimeout(copiedTimer.current)
      }, [])

      const now = Date.now()
      const generated = pairing && Date.parse(pairing.expiresAt) > now ? pairing : null
      const serverPairingExpiresAt = state.pairing?.active === true ? state.pairing.expiresAt : null
      const serverPairingActive = serverPairingExpiresAt && Date.parse(serverPairingExpiresAt) > now

      const createPairing = async () => {
        if (pairingBusy) return
        setPairingBusy(true)
        setPairingError(null)
        setCopied(false)
        try {
          const response = await fetch('/portal/api/nodes/pairing-codes', {
            method: 'POST', credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' }, body: '{}',
          })
          const data = await response.json().catch(() => ({}))
          if (!response.ok) throw new Error(data.error ?? 'E_PAIRING')
          setPairing(data)
          setTick(Date.now())
          await load(true)
        } catch {
          setPairingError('生成配对码失败，请重试。')
        } finally { setPairingBusy(false) }
      }
      const copyPairing = async () => {
        if (!generated) return
        let ok = false
        try {
          if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
            await navigator.clipboard.writeText(generated.code)
            ok = true
          }
        } catch { ok = false }
        if (ok) {
          setCopied(true)
          if (copiedTimer.current !== null) clearTimeout(copiedTimer.current)
          copiedTimer.current = setTimeout(() => { copiedTimer.current = null; setCopied(false) }, 2000)
        }
      }
      const revokeNode = async (nodeId) => {
        if (busyNode !== null) return
        setBusyNode(nodeId)
        setRevokeError(null)
        try {
          const response = await fetch(`/portal/api/nodes/${encodeURIComponent(nodeId)}/revoke`, {
            method: 'POST', credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' }, body: '{}',
          })
          if (!response.ok) throw new Error('E_REVOKE')
          setRevoking(null)
          await load(true)
        } catch {
          setRevokeError({ nodeId, message: '撤销失败，请重试。' })
        } finally { setBusyNode(null) }
      }
      const savePreference = async (value) => {
        if (prefBusy) return
        setPrefBusy(true)
        setPrefError(null)
        try {
          const response = await fetch('/portal/api/nodes/preference', {
            method: 'PUT', credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ defaultNodeId: value === '' ? null : value }),
          })
          const data = await response.json().catch(() => ({}))
          if (!response.ok) throw new Error(data.error ?? 'E_PREF')
          setState(prev => ({ ...prev, preference: data, error: null }))
        } catch {
          setPrefError('保存默认节点失败，请重试。')
        } finally { setPrefBusy(false) }
      }
      const selectedDefault = state.preference?.defaultNodeId ?? ''
      const localNodes = state.nodes.filter(node => node.builtin !== true && node.nodeId !== 'server')
      const serverNode = state.nodes.find(node => node.builtin === true || node.nodeId === 'server')
        ?? { nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true }
      const unavailableDefault = state.preference?.unavailable
      const unavailableReason = unavailableDefault
        ? (unavailableDefault.reason ?? nodeStatusLabel(unavailableDefault.status))
        : null
      return h('div', { className: 'mw-page mw-nodes-page' }, [
        h(PageHeader, {
          key: 'header',
          title: '节点',
          subtitle: '把本地 Mac 接入 Moss，让项目和会话在你的电脑上运行。',
          actions: [
            h('button', {
              key: 'refresh', type: 'button', className: 'mw-button mw-button-ghost',
              disabled: refreshing || state.status === 'loading',
              onClick: () => { setRefreshing(true); void load(true).finally(() => setRefreshing(false)) },
            }, refreshing ? '刷新中…' : '刷新'),
          ],
        }),
        refreshError === null
          ? null
          : h('div', { key: 'refresh-error', className: 'mw-hint mw-error', role: 'alert' }, refreshError),
        state.status === 'error'
          ? h('div', { key: 'error', className: 'mw-hint mw-error', role: 'alert' }, [
            h('span', { key: 'text' }, state.error ?? '无法加载节点。你的登录仍然有效。'),
            state.error === '没有权限管理节点。'
              ? null
              : h('button', {
                key: 'retry', type: 'button', className: 'mw-button',
                onClick: () => { setState(prev => ({ ...prev, status: 'loading' })); void load() },
              }, '重试'),
          ])
          : state.status === 'loading'
            ? h('div', { key: 'loading', className: 'mw-hint' }, '正在加载节点…')
            : h('div', { key: 'content' }, [
              h('section', { key: 'nodes', className: 'mw-section' }, [
                h('h2', { key: 'h' }, '本机节点'),
                localNodes.length === 0
                  ? h('div', { key: 'empty', className: 'mw-hint' }, '还没有本地节点。生成配对码，把 Mac 接入 Moss。')
                  : null,
                h('div', { key: 'list', className: 'mw-node-list' }, [serverNode, ...localNodes].map(node => {
                  const builtin = node.builtin === true || node.nodeId === 'server'
                  const info = nodeInfoOf({ nodeId: node.nodeId, node })
                  const fullName = builtin ? '服务器（内置）' : (node.name ?? node.nodeId)
                  return h('div', {
                    key: node.nodeId,
                    className: `mw-node-card${builtin ? ' is-builtin' : ''}`,
                    'data-node-id': node.nodeId,
                    'data-node-status': builtin ? 'server' : info.status,
                  }, [
                    h('div', { key: 'head', className: 'mw-node-card-head' }, [
                      h('span', { key: 'name', className: 'mw-node-card-name', title: fullName }, fullName),
                      h('span', { key: 'status', className: `mw-node-status-text is-${builtin ? 'online' : info.status}` }, [
                        h('span', { key: 'dot', className: `mw-node-dot is-${builtin ? 'online' : info.status}`, 'aria-hidden': 'true' }),
                        nodeStatusLabel(builtin ? 'online' : info.status),
                      ]),
                    ]),
                    builtin
                      ? h('div', { key: 'detail', className: 'mw-node-card-detail' }, '服务器节点，始终由 Moss 托管。')
                      : h('div', { key: 'detail', className: 'mw-node-card-detail' }, nodeStatusDetail(info)),
                    builtin
                      ? null
                      : h('div', { key: 'meta', className: 'mw-node-card-meta' }, [
                        h('span', { key: 'ver', className: 'mw-node-card-line' },
                          `版本 ${node.agentVersion ?? node.version ?? '—'}`),
                        h('span', {
                          key: 'home', className: 'mw-node-card-line mw-ellipsis',
                          title: node.mossHome ?? '',
                        }, `Moss 主目录：${node.mossHome ?? '—'}`),
                        h('span', { key: 'home-note', className: 'mw-node-card-note' },
                          'Moss 主目录由本机 moss node 配置并上报。'),
                      ]),
                    builtin
                      ? null
                      : node.status === 'revoked'
                        ? h('div', { key: 'revoked', className: 'mw-hint' }, '此节点已失效，项目和会话不可访问。')
                        : revoking === node.nodeId
                          ? h('div', { key: 'confirm', className: 'mw-node-revoke-confirm', role: 'alertdialog' }, [
                            h('p', { key: 'warn', className: 'mw-node-revoke-text' },
                              '撤销后，这台 Mac 上的项目和会话将无法继续从 Moss 访问；已派发的任务不会自动改派。'),
                            h('div', { key: 'btns', className: 'mw-actions' }, [
                              h('button', {
                                key: 'no', type: 'button', className: 'mw-button mw-button-ghost',
                                disabled: busyNode === node.nodeId,
                                onClick: () => { setRevoking(null); setRevokeError(null) },
                              }, '取消'),
                              h('button', {
                                key: 'yes', type: 'button', className: 'mw-button mw-button-danger',
                                disabled: busyNode === node.nodeId,
                                onClick: () => { void revokeNode(node.nodeId) },
                              }, busyNode === node.nodeId ? '撤销中…' : '确认撤销'),
                            ]),
                          ])
                          : h('div', { key: 'actions', className: 'mw-actions' }, [
                            h('button', {
                              key: 'revoke', type: 'button', className: 'mw-button mw-button-danger-ghost',
                              onClick: () => { setRevoking(node.nodeId); setRevokeError(null) },
                            }, '撤销'),
                          ]),
                    revokeError !== null && revokeError.nodeId === node.nodeId
                      ? h('div', { key: 'revoke-error', className: 'mw-hint mw-error', role: 'alert' },
                        revokeError.message)
                      : null,
                  ])
                })),
              ]),
              h('section', { key: 'pairing', className: 'mw-section' }, [
                h('h2', { key: 'h' }, '添加本地节点'),
                h('p', { key: 'desc', className: 'mw-hint' }, '生成一次性配对码，在本机运行 moss node 完成配对。'),
                generated !== null
                  ? h('div', { key: 'code', className: 'mw-node-pair-card', 'data-pairing-code': generated.code }, [
                    h('div', { key: 'row', className: 'mw-node-pair-row' }, [
                      h('span', { key: 'label', className: 'mw-hint' }, '配对码'),
                      h('code', { key: 'value', className: 'mw-node-pair-code' }, generated.code),
                      h('button', {
                        key: 'copy', type: 'button', className: 'mw-button', onClick: () => { void copyPairing() },
                      }, copied ? '已复制' : '复制配对码'),
                    ]),
                    h('div', { key: 'expires', className: 'mw-hint' }, '15 分钟内有效，仅可使用一次。'),
                    h('ol', { key: 'steps', className: 'mw-node-pair-steps' }, [
                      h('li', { key: 's1' }, '1. 在 Mac 打开终端，运行 moss node'),
                      h('li', { key: 's2' }, '2. 输入上面的配对码'),
                      h('li', { key: 's3' }, '3. 本页节点出现并变为「在线」即完成'),
                    ]),
                    h('div', { key: 'actions', className: 'mw-actions' }, [
                      h('button', {
                        key: 'regen', type: 'button', className: 'mw-button', disabled: pairingBusy,
                        onClick: () => { void createPairing() },
                      }, pairingBusy ? '生成中…' : '重新生成配对码'),
                    ]),
                  ])
                  : pairing !== null
                    ? h('div', { key: 'expired', className: 'mw-node-pair-card' }, [
                      h('div', { key: 'expired-text', className: 'mw-hint mw-error' }, '配对码已过期，请重新生成。'),
                      h('div', { key: 'actions', className: 'mw-actions' }, [
                        h('button', {
                          key: 'regen', type: 'button', className: 'mw-button', disabled: pairingBusy,
                          onClick: () => { void createPairing() },
                        }, pairingBusy ? '生成中…' : '重新生成配对码'),
                      ]),
                    ])
                    : serverPairingActive
                      ? h('div', { key: 'active', className: 'mw-node-pair-card' }, [
                        h('div', { key: 'active-text', className: 'mw-hint' }, '已有有效配对码，仅可使用一次。'),
                        h('div', { key: 'actions', className: 'mw-actions' }, [
                          h('button', {
                            key: 'regen', type: 'button', className: 'mw-button', disabled: pairingBusy,
                            onClick: () => { void createPairing() },
                          }, pairingBusy ? '生成中…' : '重新生成配对码'),
                        ]),
                      ])
                      : h('div', { key: 'actions', className: 'mw-actions' }, [
                        h('button', {
                          key: 'pair', type: 'button', className: 'mw-button', disabled: pairingBusy,
                          onClick: () => { void createPairing() },
                        }, pairingBusy ? '生成中…' : '生成配对码'),
                      ]),
                pairingError === null
                  ? null
                  : h('div', { key: 'pair-error', className: 'mw-hint mw-error', role: 'alert' }, pairingError),
              ]),
              h('section', { key: 'preference', className: 'mw-section mw-node-pref-card' }, [
                h('div', { key: 'head', className: 'mw-node-pref-head' }, [
                  h('div', { key: 'title', className: 'mw-node-pref-title' }, '新建项目默认节点'),
                  h('select', {
                    key: 'select',
                    className: 'mw-field-input mw-field-select',
                    value: selectedDefault,
                    disabled: prefBusy || state.status !== 'ready',
                    'aria-label': '新建项目默认节点',
                    onChange: event => { void savePreference(event.target.value) },
                  }, [
                    h('option', { key: 'unset', value: '' }, '未设置（默认服务器）'),
                    h('option', { key: 'server', value: 'server' }, '服务器'),
                    ...localNodes.map(node => {
                      const usable = node.status === 'online'
                      return h('option', {
                        key: node.nodeId, value: node.nodeId, disabled: !usable,
                      }, `${node.name ?? node.nodeId} · ${nodeStatusLabel(node.status)}${usable ? '' : '（不可选）'}`)
                    }),
                  ]),
                ]),
                h('p', { key: 'desc', className: 'mw-hint' },
                  '只影响新建项目；已有项目绑定的节点不会改变。新建项目时若未显式指定节点，先参考这里。'),
                unavailableDefault
                  ? h('div', { key: 'unavailable', className: 'mw-hint mw-prefs-error-text', role: 'alert' },
                    `默认节点「${unavailableDefault.name ?? unavailableDefault.nodeId}」${unavailableReason}；新建项目时需要另选节点或等它上线。`)
                  : null,
                prefError === null
                  ? null
                  : h('div', { key: 'pref-error', className: 'mw-hint mw-error', role: 'alert' }, prefError),
              ]),
              h('p', { key: 'footnote', className: 'mw-hint mw-nodes-footnote' },
                '节点状态会定期刷新；节点模型密钥和本地文件不会上传到 Moss。'),
            ]),
      ])
    }

    const EMPTY_CONFIRMATION_FEED = Object.freeze({ proposals: [], nodes: [] })
    const confirmationFeed = {
      key: null,
      proposals: [],
      nodes: [],
      data: EMPTY_CONFIRMATION_FEED,
      signature: '',
      listeners: new Set(),
      timer: null,
      inFlight: false,
      lastNodesAt: 0,
      remote: null,
    }
    function notificationHidden() {
      return typeof document !== 'undefined' && document.visibilityState === 'hidden'
    }
    function publishConfirmationFeed(proposals, nodes) {
      const nextData = { proposals, nodes }
      const signature = JSON.stringify(nextData)
      confirmationFeed.proposals = proposals
      confirmationFeed.nodes = nodes
      if (signature === confirmationFeed.signature) return
      confirmationFeed.signature = signature
      confirmationFeed.data = nextData
      for (const listener of [...confirmationFeed.listeners]) {
        try { listener() } catch { /* ignore */ }
      }
    }
    async function fetchConfirmationList(mainSessionId, remote) {
      if (typeof fetch !== 'function' && !remote) return null
      try {
        if (remote && typeof remote.listConfirmations === 'function') {
          const result = await remote.listConfirmations({ mainSessionId })
          const data = resultValue(result)
          return Array.isArray(data?.proposals) ? data.proposals : []
        }
        const response = await fetch(
          `/portal/api/confirmations?mainSessionId=${encodeURIComponent(mainSessionId)}`,
          { credentials: 'same-origin', cache: 'no-store' })
        if (!response.ok) return null
        const data = await response.json().catch(() => ({}))
        return Array.isArray(data.proposals) ? data.proposals : []
      } catch {
        return null
      }
    }
    async function fetchConfirmationNodes() {
      if (typeof fetch !== 'function') return null
      try {
        const response = await fetch('/portal/api/nodes', { credentials: 'same-origin', cache: 'no-store' })
        if (!response.ok) return null
        const data = await response.json().catch(() => ({}))
        return Array.isArray(data.nodes) ? data.nodes : []
      } catch {
        return null
      }
    }
    async function pollConfirmationFeed(force = false) {
      const key = confirmationFeed.key
      if (!key || confirmationFeed.inFlight) return
      confirmationFeed.inFlight = true
      try {
        const remote = confirmationFeed.remote
        const proposals = await fetchConfirmationList(key, remote)
        let nodes = confirmationFeed.nodes
        if (force || Date.now() - confirmationFeed.lastNodesAt > 4900) {
          const fetchedNodes = await fetchConfirmationNodes()
          if (fetchedNodes !== null) {
            nodes = fetchedNodes
            confirmationFeed.lastNodesAt = Date.now()
          }
        }
        if (confirmationFeed.key !== key) return
        if (proposals !== null) {
          publishConfirmationFeed(proposals, nodes)
        } else if (nodes !== confirmationFeed.nodes) {
          publishConfirmationFeed(confirmationFeed.proposals, nodes)
        }
      } finally {
        confirmationFeed.inFlight = false
      }
    }
    function stopConfirmationFeed() {
      if (confirmationFeed.timer !== null) clearInterval(confirmationFeed.timer)
      confirmationFeed.timer = null
    }
    function ensureConfirmationFeed(mainSessionId, remote) {
      if (remote) confirmationFeed.remote = remote
      if (confirmationFeed.key !== mainSessionId) {
        stopConfirmationFeed()
        confirmationFeed.key = mainSessionId
        confirmationFeed.proposals = []
        confirmationFeed.nodes = []
        confirmationFeed.signature = ''
        confirmationFeed.data = EMPTY_CONFIRMATION_FEED
        confirmationFeed.lastNodesAt = 0
        confirmationFeed.inFlight = false
      }
      if (confirmationFeed.timer === null) {
        void pollConfirmationFeed(true)
        confirmationFeed.timer = setInterval(() => {
          if (notificationHidden()) return
          void pollConfirmationFeed(false)
        }, 2000)
      }
    }
    function subscribeConfirmationFeed(mainSessionId, remote, listener) {
      ensureConfirmationFeed(mainSessionId, remote)
      confirmationFeed.listeners.add(listener)
      return () => {
        confirmationFeed.listeners.delete(listener)
        if (confirmationFeed.listeners.size === 0) stopConfirmationFeed()
      }
    }
    async function refreshConfirmationFeed() {
      if (confirmationFeed.inFlight) {
        await new Promise(resolve => setTimeout(resolve, 120))
      }
      await pollConfirmationFeed(true)
    }
    function selectLatestAssistantMessageId(snapshot) {
      const nodes = snapshot?.nodes
      const lookup = id => (nodes && typeof nodes.get === 'function' ? nodes.get(id)
        : (nodes && id in nodes ? nodes[id] : undefined))
      const messageIdOf = node => {
        if (!node) return null
        const id = node.data?.finalNode?.messageId ?? node.data?.messageId
          ?? node.finalNode?.messageId ?? node.messageId
        return typeof id === 'string' && id !== '' ? id : null
      }
      const order = Array.isArray(snapshot?.order) ? snapshot.order : []
      for (let index = order.length - 1; index >= 0; index -= 1) {
        const node = lookup(order[index])
        const kind = node?.kind ?? node?.type ?? node?.role
        if (kind === 'assistant-step' || kind === 'assistant') {
          const id = messageIdOf(node)
          if (id !== null) return id
        }
      }
      const entries = Array.isArray(nodes) ? nodes
        : (nodes instanceof Map ? [...nodes.values()] : Object.values(nodes ?? {}))
      for (let index = entries.length - 1; index >= 0; index -= 1) {
        const node = entries[index]
        const kind = node?.kind ?? node?.type ?? node?.role
        if (kind === 'assistant-step' || kind === 'assistant') {
          const id = messageIdOf(node)
          if (id !== null) return id
        }
      }
      return null
    }
    function confirmationErrorText(code, kind) {
      const create = kind === 'create_project'
      switch (code) {
        case 'E_NODE_OFFLINE':
          return create
            ? '节点离线，暂时无法创建本地项目。请确认 Mac 上的 moss node 正在运行后重试。'
            : '节点不可用，暂时无法创建会话。'
        case 'E_NODE_INCOMPATIBLE':
          return '节点版本不兼容，请先升级 moss node 后重试。'
        case 'E_NODE_REVOKED':
          return create ? '节点已撤销，无法创建本地项目。' : '节点不可用，暂时无法创建会话。'
        case 'E_NODE_UNAVAILABLE':
          return create
            ? '节点离线，暂时无法创建本地项目。请确认 Mac 上的 moss node 正在运行后重试。'
            : '节点不可用，暂时无法创建会话。'
        case 'E_TASK_ARCHIVED':
          return '项目已归档，无法创建会话。'
        case 'E_NODE_UNKNOWN_STATUS':
        case 'E_NODE_UNKNOWN':
          return '暂时无法确认节点状态，请稍后重试。'
        case 'E_DEFAULT_NODE_UNAVAILABLE':
          return create
            ? '节点离线，暂时无法创建本地项目。请确认 Mac 上的 moss node 正在运行后重试。'
            : '节点不可用，暂时无法创建会话。'
        case 'E_PROJECT_DIR_NOT_DIRECTORY':
        case 'E_PROJECT_DIR_INVALID':
        case 'E_PROJECT_DIR_TRAVERSAL':
        case 'E_PROJECT_DIR_SYMLINK':
        case 'E_PROJECT_DIR_OUTSIDE_HOME':
        case 'E_PROJECT_DIR_ABSOLUTE':
        case 'E_PROJECT_DIR_CREATE_FAILED':
        case 'E_PROJECT_DIR_CONFLICT':
        case 'E_PROJECT_DIR_IN_USE':
          return '目录存在同名文件或无法访问'
        case 'E_TITLE_REQUIRED':
        case 'E_CONFIRMATION_TITLE_REQUIRED':
          return '项目名称不能为空'
        case 'E_DESCRIPTION_TOO_LONG':
        case 'E_CONFIRMATION_DESCRIPTION_TOO_LONG':
          return '项目描述最多 8000 字符'
        case 'E_TASK_REQUIRED':
        case 'E_CONFIRMATION_TASK_REQUIRED':
          return '请选择项目。'
        case 'E_BRIEF_REQUIRED':
          return '请填写本次任务。'
        case 'E_BRIEF_TOO_LONG':
          return '本次任务最多 4000 字。'
        case 'E_CONFIRMATION_NODE_FIXED':
          return '运行节点随项目绑定，不能单独更换。'
        case 'E_CONFIRMATION_EXPIRED':
          return '方案已过期，请让主会话重新生成。'
        case 'E_CONFIRMATION_BUSY':
          return '方案正在执行，请稍候。'
        case 'E_ASSIGNMENT_CANCELLED':
          return create ? '确认失败，请重试。' : '上次执行未完成，已清理，请重新确认重试。'
        case 'E_ACCESS_DENIED':
          return create ? '没有权限创建项目。' : '没有权限创建会话。'
        case 'E_NOT_FOUND':
        case 'E_CONFIRMATION_NOT_FOUND':
          return '方案不存在或无权访问。'
        default:
          return '确认失败，请重试。'
      }
    }
    function proposalAnchorTurn(proposal) {
      const value = proposal?.anchorTurn
      if (value === undefined || value === null || value === '') return null
      return String(value)
    }
    const TURN_ANCHOR_KEY = 'moss.confirmations.turnAnchors'
    const proposalTurnAnchor = (() => {
      try {
        if (typeof localStorage === 'undefined') return new Map()
        const parsed = JSON.parse(localStorage.getItem(TURN_ANCHOR_KEY) || '{}')
        return new Map(parsed && typeof parsed === 'object' ? Object.entries(parsed) : [])
      } catch { return new Map() }
    })()
    function saveTurnAnchors() {
      try {
        if (typeof localStorage === 'undefined') return
        localStorage.setItem(TURN_ANCHOR_KEY, JSON.stringify(Object.fromEntries(proposalTurnAnchor)))
      } catch { /* ignore */ }
    }
    const MW_CONFIRM_BLOCK_MAX_HEIGHT = 240
    const MW_CONFIRM_BLOCK_LINE_CHARS = 42
    function mossConfirmBlockNeedsCollapse(resultText, rows) {
      const estimatedLines = value => {
        const text = typeof value === 'string' ? value.replace(/(?:\r?\n)+$/u, '') : ''
        if (text === '') return 1
        return text.split(/\r?\n/u).reduce((total, line) => (
          total + Math.max(1, Math.ceil(charCount(line) / MW_CONFIRM_BLOCK_LINE_CHARS))
        ), 0)
      }
      let height = 20
      if (rows.length > 0) {
        height += 8
        rows.forEach(([, value], index) => {
          height += 18 + 8 + estimatedLines(value) * 20 + (index > 0 ? 8 : 0)
        })
      }
      return height > MW_CONFIRM_BLOCK_MAX_HEIGHT
    }
    function ConfirmationCards(props) {
      const { workbench, remote } = props
      const snapshot = useSyncExternalStore(workbench.subscribe, workbench.getSnapshot)
      const mainSessionId = snapshot.mainSessionId
      const scopeSession = props.sessionId ?? props.scope?.sessionId
        ?? props.session?.sessionId ?? null
      const visible = scopeSession === null || scopeSession === mainSessionId
      const activeOnly = props.activeOnly === true
      const activeSessionRunning = activeOnly && props.session?.running === true
      const turn = activeOnly ? null : (typeof props.turn === 'number' ? props.turn
        : (typeof props.turn?.turn === 'number' ? props.turn.turn : null))
      const latestTurn = typeof props.latestTurnOf === 'function'
        ? props.latestTurnOf(scopeSession) : null
      const subscribe = React.useCallback(listener => {
        if (!visible || !mainSessionId) return () => {}
        return subscribeConfirmationFeed(mainSessionId, remote, listener)
      }, [visible, mainSessionId, remote])
      const getSnapshot = React.useCallback(() => (
        visible && mainSessionId && confirmationFeed.key === mainSessionId
          ? confirmationFeed.data
          : EMPTY_CONFIRMATION_FEED
      ), [visible, mainSessionId])
      const feed = useSyncExternalStore(subscribe, getSnapshot, getSnapshot)
      const [tokens, setTokens] = useState({})
      const [edits, setEdits] = useState({})
      const [busy, setBusy] = useState({})
      const [errors, setErrors] = useState({})
      const [expandedBlocks, setExpandedBlocks] = useState({})
      const tokensRef = useRef({})
      const loadingTokensRef = useRef(new Set())
      tokensRef.current = tokens
      const allProposals = feed.proposals
      const proposals = useMemo(() => {
        if (!visible) return []
        if (activeOnly) {
          if (!activeSessionRunning) return []
          const active = allProposals.filter(proposal => {
            const status = String(proposal.status ?? '').toLowerCase()
            return status === 'pending' || status === 'executing'
              || status === 'confirmed' || status === 'cancelled' || status === 'expired'
          })
          if (latestTurn === null) {
            return active.filter(proposal => {
              const status = String(proposal.status ?? '').toLowerCase()
              return status === 'pending' || status === 'executing'
            })
          }
          const anchored = []
          for (const proposal of active) {
            const serverAnchor = proposalAnchorTurn(proposal)
            if (serverAnchor !== null) {
              if (serverAnchor === String(latestTurn)) anchored.push(proposal)
              continue
            }
            const key = `${scopeSession ?? ''}:${proposal.proposalId}`
            let turnAnchor = proposalTurnAnchor.get(key)
            const status = String(proposal.status ?? '').toLowerCase()
            if (turnAnchor === undefined) {
              if (status !== 'pending' && status !== 'executing') continue
              turnAnchor = latestTurn
              proposalTurnAnchor.set(key, turnAnchor)
              saveTurnAnchors()
            }
            if (turnAnchor === latestTurn) anchored.push(proposal)
          }
          return anchored
        }
        if (turn === null) return allProposals
        return allProposals.filter(proposal => {
          const serverAnchor = proposalAnchorTurn(proposal)
          if (serverAnchor !== null) return serverAnchor === String(turn)
          const key = `${scopeSession ?? ''}:${proposal.proposalId}`
          const anchored = proposalTurnAnchor.get(key)
          if (anchored !== undefined) return anchored === turn
          const status = String(proposal.status ?? '').toLowerCase()
          if (status !== 'pending' && status !== 'executing') return false
          // 无持久锚点的历史终态提案不堆到最新轮；待确认提案由最新 closed turn 的 tail 认领。
          if (latestTurn !== null && latestTurn !== turn) return false
          proposalTurnAnchor.set(key, turn)
          saveTurnAnchors()
          return true
        })
      }, [visible, allProposals, turn, latestTurn, scopeSession, activeOnly, activeSessionRunning])
      const tasks = snapshot.tasks ?? []
      const nodes = feed.nodes
      const visibleIds = proposals.map(proposal => proposal.proposalId).join(',')
      useEffect(() => {
        setEdits(prev => {
          let changed = false
          const next = { ...prev }
          for (const proposal of proposals) {
            if (next[proposal.proposalId] !== undefined) continue
            changed = true
            next[proposal.proposalId] = proposal.kind === 'create_project'
              ? {
                title: proposal.title ?? '',
                description: proposal.description ?? '',
                nodeId: proposal.nodeId ?? '',
              }
              : {
                taskId: proposal.taskId ?? '',
                brief: proposal.brief ?? '',
              }
          }
          return changed ? next : prev
        })
      }, [visibleIds])
      const issueToken = async (proposalId, kind = 'create_project') => {
        if (loadingTokensRef.current.has(proposalId)) return null
        loadingTokensRef.current.add(proposalId)
        try {
          const response = await fetch(`/portal/api/confirmations/${encodeURIComponent(proposalId)}/token`, {
            method: 'POST', credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' }, body: '{}',
          })
          const data = await response.json().catch(() => ({}))
          if (!response.ok || typeof data.confirmToken !== 'string') {
            const code = data.error ?? 'E_CONFIRMATION_TOKEN'
            setErrors(prev => ({
              ...prev,
              [proposalId]: code === 'E_CONFIRMATION_EXPIRED'
                ? '方案已过期，请让主会话重新生成。'
                : code === 'E_CONFIRMATION_BUSY' ? '确认中…'
                  : confirmationErrorText(code, kind),
            }))
            return null
          }
          setTokens(prev => ({ ...prev, [proposalId]: data.confirmToken }))
          return data.confirmToken
        } catch {
          setErrors(prev => ({ ...prev, [proposalId]: '确认失败，请重试。' }))
          return null
        } finally {
          loadingTokensRef.current.delete(proposalId)
        }
      }
      if (!visible || proposals.length === 0) return null
      const updateEdit = (proposalId, patch) => setEdits(prev => ({
        ...prev, [proposalId]: { ...(prev[proposalId] ?? {}), ...patch },
      }))
      const clearToken = (id) => setTokens(prev => {
        if (!(id in prev)) return prev
        const next = { ...prev }
        delete next[id]
        return next
      })
      const confirm = async (proposal) => {
        const id = proposal.proposalId
        if (busy[id]) return
        const edit = edits[id] ?? {}
        if (proposal.kind === 'create_project') {
          if (String(edit.title ?? '').trim() === '') {
            setErrors(prev => ({ ...prev, [id]: '项目名称不能为空' }))
            return
          }
          if (charCount(edit.description ?? '') > 8000) {
            setErrors(prev => ({ ...prev, [id]: '项目描述最多 8000 字符' }))
            return
          }
          if (String(edit.nodeId ?? '') === '') {
            setErrors(prev => ({ ...prev, [id]: '暂时无法确认节点状态，请稍后重试。' }))
            return
          }
        } else {
          if (String(edit.taskId ?? '') === '') {
            setErrors(prev => ({ ...prev, [id]: '请选择项目。' }))
            return
          }
          if (String(edit.brief ?? '').trim() === '') {
            setErrors(prev => ({ ...prev, [id]: '请填写本次任务。' }))
            return
          }
          if (charCount(edit.brief ?? '') > 4000) {
            setErrors(prev => ({ ...prev, [id]: '本次任务最多 4000 字。' }))
            return
          }
        }
        setBusy(prev => ({ ...prev, [id]: true }))
        setErrors(prev => ({ ...prev, [id]: null }))
        try {
          let token = tokensRef.current[id]
          if (!token) token = await issueToken(id, proposal.kind)
          if (!token) return
          const body = proposal.kind === 'create_project'
            ? {
              confirmToken: token,
              title: String(edit.title ?? '').trim(),
              description: String(edit.description ?? '').trim(),
              nodeId: edit.nodeId || undefined,
            }
            : {
              confirmToken: token,
              taskId: edit.taskId,
              brief: String(edit.brief ?? '').trim(),
            }
          const response = await fetch(`/portal/api/confirmations/${encodeURIComponent(id)}/confirm`, {
            method: 'POST', credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body),
          })
          const data = await response.json().catch(() => ({}))
          clearToken(id)
          if (!response.ok) {
            const code = data.error ?? 'E_CONFIRMATION_INVALID'
            const mapped = confirmationErrorText(code, proposal.kind)
            setErrors(prev => ({
              ...prev,
              [id]: mapped === '确认失败，请重试。' && typeof data.message === 'string'
                && data.message !== '' ? data.message : mapped,
            }))
            return
          }
          await refreshConfirmationFeed()
          await actionRefresh(workbench, props)
        } catch {
          clearToken(id)
          setErrors(prev => ({ ...prev, [id]: '确认失败，请重试。' }))
        } finally {
          setBusy(prev => ({ ...prev, [id]: false }))
        }
      }
      const cancel = async (proposal) => {
        const id = proposal.proposalId
        if (busy[id]) return
        setBusy(prev => ({ ...prev, [id]: true }))
        setErrors(prev => ({ ...prev, [id]: null }))
        try {
          const response = await fetch(`/portal/api/confirmations/${encodeURIComponent(id)}/cancel`, {
            method: 'POST', credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ confirmToken: tokensRef.current[id] }),
          })
          const data = await response.json().catch(() => ({}))
          clearToken(id)
          if (!response.ok) {
            setErrors(prev => ({ ...prev, [id]: data.error === 'E_CONFIRMATION_BUSY'
              ? '确认中…' : '确认失败，请重试。' }))
            return
          }
          await refreshConfirmationFeed()
        } catch {
          clearToken(id)
          setErrors(prev => ({ ...prev, [id]: '确认失败，请重试。' }))
        } finally {
          setBusy(prev => ({ ...prev, [id]: false }))
        }
      }
      const serverNodes = nodes.length > 0
        ? nodes
        : [{ nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true }]
      const serverOption = serverNodes.find(node => node.builtin === true || node.nodeId === 'server')
        ?? { nodeId: 'server', name: '服务器（内置）', status: 'online', builtin: true }
      const projectNodeOptions = [serverOption, ...serverNodes.filter(node => node.builtin !== true && node.nodeId !== 'server')]
      const terminalFieldRows = (proposal, create) => {
        const rows = []
        const projectName = create
          ? (proposal.title ?? '')
          : (proposal.taskTitle ?? proposal.title ?? '')
        const nodeName = proposal.nodeName ?? (proposal.nodeId === 'server' ? '服务器（内置）' : proposal.nodeId ?? '')
        if (create) {
          if (String(projectName).trim() !== '') rows.push(['项目名称', projectName])
          if (String(nodeName).trim() !== '') rows.push(['运行节点', nodeName])
          if (typeof proposal.description === 'string' && proposal.description.trim() !== '') {
            rows.push(['项目描述', proposal.description])
          }
        } else {
          if (String(projectName).trim() !== '') rows.push(['项目', projectName])
          if (typeof proposal.label === 'string' && proposal.label.trim() !== '') {
            rows.push(['会话', proposal.label])
          }
          if (String(nodeName).trim() !== '') rows.push(['运行节点', nodeName])
          if (typeof proposal.brief === 'string' && proposal.brief.trim() !== '') {
            rows.push(['本次任务', proposal.brief])
          }
        }
        return rows
      }
      const terminalCard = (proposal, statusClass, eyebrow, resultText) => {
        const create = proposal.kind === 'create_project'
        const kindLabel = create ? '新建项目' : '新建会话'
        const rows = terminalFieldRows(proposal, create)
        const blockId = proposal.proposalId
        const collapsible = mossConfirmBlockNeedsCollapse(resultText, rows)
        const expanded = expandedBlocks[blockId] === true
        const bodyId = `mw-confirm-body-${proposal.proposalId}`
        const body = h('div', {
          key: 'body',
          className: 'mw-confirm-block-wrap' + (collapsible && !expanded ? ' is-collapsed' : ''),
        }, h('div', {
          className: 'mw-confirm-block-body',
          id: bodyId,
          ...(collapsible && !expanded ? { 'aria-hidden': 'true' } : {}),
        }, [
          h('div', { key: 'result', className: 'mw-confirm-result' }, resultText),
          ...rows.map(([label, value], index) => h('div', {
            key: `field-${index}`, className: 'mw-field mw-confirm-field',
          }, [
            h('div', { key: 'label', className: 'mw-field-label' }, label),
            h('div', { key: 'value', className: 'mw-confirm-value' },
              typeof value === 'string' ? value : String(value ?? '')),
          ])),
        ]))
        return h('div', {
          key: proposal.proposalId, className: `mw-confirm-card is-${statusClass}`,
          'data-proposal-id': proposal.proposalId, 'data-kind': proposal.kind,
        }, [
          h('div', { key: 'head', className: 'mw-confirm-head' }, [
            h('span', { key: 'eyebrow', className: `mw-confirm-eyebrow is-${statusClass}` }, eyebrow),
            h('span', { key: 'kind', className: 'mw-confirm-kind' }, kindLabel),
          ]),
          body,
          collapsible
            ? h('button', {
              key: 'toggle',
              type: 'button',
              className: 'mw-confirm-toggle',
              'aria-expanded': expanded,
              'aria-controls': bodyId,
              onClick: () => setExpandedBlocks(prev => ({
                ...prev, [blockId]: !expanded,
              })),
            }, expanded ? '收起' : '展开全文')
            : null,
        ])
      }
      if (activeOnly && proposals.length === 0) return null
      return h('div', {
        className: `mw-confirmations${activeOnly ? ' is-dock' : ''}`,
      }, proposals.map(proposal => {
        const id = proposal.proposalId
        const edit = edits[id] ?? {}
        const status = proposal.status
        const pending = status === 'pending'
        const executing = status === 'executing'
        const create = proposal.kind === 'create_project'
        const kindLabel = create ? '新建项目' : '新建会话'
        const selectedTask = create ? null : tasks.find(task => task.taskId === edit.taskId)
        const selectedInfo = selectedTask ? nodeInfoOf(selectedTask) : null
        const currentOption = create
          ? projectNodeOptions.find(node => node.nodeId === edit.nodeId)
            ?? (edit.nodeId && edit.nodeId !== 'server' && edit.nodeId === proposal.nodeId
              ? { nodeId: proposal.nodeId, name: proposal.nodeName, status: proposal.nodeStatus, reason: proposal.nodeReason }
              : null)
          : null
        const mappedServerError = proposal.errorCode
          ? confirmationErrorText(proposal.errorCode, proposal.kind)
          : null
        const serverError = mappedServerError === '确认失败，请重试。'
          && typeof proposal.errorMessage === 'string' && proposal.errorMessage !== ''
          ? proposal.errorMessage : mappedServerError
        const errorText = errors[id] ?? serverError
        const header = h('div', { key: 'head', className: 'mw-confirm-head' }, [
          h('span', { key: 'eyebrow', className: 'mw-confirm-eyebrow' }, '待你确认'),
          h('span', { key: 'kind', className: 'mw-confirm-kind' }, kindLabel),
        ])
        if (status === 'confirmed') {
          const projectName = create ? (proposal.title ?? '') : (proposal.taskTitle ?? proposal.title ?? '')
          const nodeName = proposal.nodeName ?? '服务器（内置）'
          const text = create
            ? `项目《${projectName}》已创建。`
            : `会话已在《${projectName}》创建并派发到「${nodeName}」。`
          return terminalCard(proposal, 'confirmed', '已确认', text)
        }
        if (status === 'cancelled') {
          return terminalCard(proposal, 'cancelled', '已取消', '没有创建或派发任何内容。')
        }
        if (status === 'expired') {
          return terminalCard(proposal, 'expired', '已过期', '方案已过期，请让主会话重新生成。')
        }
        const titleText = create ? null : `在《${selectedTask?.title ?? proposal.taskTitle ?? proposal.title ?? ''}》新建会话`
        const selectableTasks = tasks.filter(task => {
          const info = nodeInfoOf(task)
          return !task.archived && (info.builtin || info.status === 'online')
        })
        const tasksAvailable = selectableTasks.length > 0
        return h('div', {
          key: id, className: `mw-confirm-card is-${status}`,
          'data-proposal-id': id, 'data-kind': proposal.kind,
        }, [
          header,
          titleText !== null
            ? h('div', { key: 'title', className: 'mw-confirm-card-title' }, titleText)
            : null,
          h('div', { key: 'intro', className: 'mw-confirm-intro' },
            create
              ? '请确认下面的新建项目方案；确认前不会创建项目。'
              : '请确认下面的新建会话方案；确认前不会创建会话或派发任务。'),
          create
            ? h('div', { key: 'fields', className: 'mw-confirm-fields' }, [
              h('div', { key: 'title', className: 'mw-field' }, [
                h('label', { key: 'label', className: 'mw-field-label', htmlFor: `mw-confirm-title-${id}` }, '项目名称'),
                h('input', {
                  key: 'input', id: `mw-confirm-title-${id}`, className: 'mw-field-input',
                  value: edit.title ?? '', disabled: executing || busy[id],
                  onChange: event => updateEdit(id, { title: event.target.value }),
                }),
              ]),
              h('div', { key: 'node', className: 'mw-field' }, [
                h('label', { key: 'label', className: 'mw-field-label', htmlFor: `mw-confirm-node-${id}` }, '运行节点'),
                h('div', { key: 'row', className: 'mw-confirm-node-row' }, [
                  currentOption
                    ? h(ProjectFolderIcon, {
                      key: 'icon',
                      task: { nodeId: currentOption.nodeId, node: currentOption },
                    })
                    : null,
                  h('select', {
                    key: 'select', id: `mw-confirm-node-${id}`, className: 'mw-field-input mw-field-select',
                    value: edit.nodeId ?? '', disabled: executing || busy[id],
                    onChange: event => updateEdit(id, { nodeId: event.target.value }),
                  }, [
                    String(edit.nodeId ?? '') === ''
                      ? h('option', { key: 'placeholder', value: '' }, '请选择运行节点')
                      : null,
                    ...projectNodeOptions.map(node => {
                      const builtin = node.builtin === true || node.nodeId === 'server'
                      const usable = builtin || node.status === 'online'
                      return h('option', {
                        key: node.nodeId, value: node.nodeId, disabled: !usable,
                        title: node.reason ?? undefined,
                      }, builtin
                        ? '服务器'
                        : `${node.name ?? node.nodeId} · ${nodeStatusLabel(node.status)}${usable ? '' : '（不可选）'}`)
                    }),
                  ]),
                ]),
                currentOption && !currentOption.builtin && currentOption.status !== 'online'
                  ? h('div', { key: 'reason', className: 'mw-field-hint mw-prefs-error-text', role: 'alert' },
                    confirmationErrorText(currentOption.status === 'offline' ? 'E_NODE_OFFLINE'
                      : currentOption.status === 'incompatible' ? 'E_NODE_INCOMPATIBLE'
                        : currentOption.status === 'revoked' ? 'E_NODE_REVOKED' : 'E_NODE_UNKNOWN_STATUS',
                    'create_project'))
                  : null,
              ]),
              h('div', { key: 'desc', className: 'mw-field' }, [
                h('label', { key: 'label', className: 'mw-field-label', htmlFor: `mw-confirm-desc-${id}` }, '项目描述'),
                h('textarea', {
                  key: 'input', id: `mw-confirm-desc-${id}`, className: 'mw-field-textarea', rows: 3,
                  value: edit.description ?? '', disabled: executing || busy[id],
                  placeholder: '这个项目要解决什么、做到什么算完成。',
                  onChange: event => updateEdit(id, { description: event.target.value }),
                }),
              ]),
            ])
            : h('div', { key: 'fields', className: 'mw-confirm-fields' }, [
              h('div', { key: 'task', className: 'mw-field' }, [
                h('label', { key: 'label', className: 'mw-field-label', htmlFor: `mw-confirm-task-${id}` }, '项目'),
                tasksAvailable
                  ? h('select', {
                    key: 'select', id: `mw-confirm-task-${id}`, className: 'mw-field-input mw-field-select',
                    value: edit.taskId ?? '', disabled: executing || busy[id],
                    onChange: event => updateEdit(id, { taskId: event.target.value }),
                    title: '运行节点随项目绑定，不可更换',
                    'aria-label': '项目（运行节点随项目绑定，不可更换）',
                  }, [
                    String(edit.taskId ?? '') === ''
                      ? h('option', { key: 'placeholder', value: '' }, '请选择项目')
                      : null,
                    ...tasks.map(task => {
                      const info = nodeInfoOf(task)
                      const usable = !task.archived && (info.builtin || info.status === 'online')
                      return h('option', {
                        key: task.taskId, value: task.taskId, disabled: !usable,
                        title: info.reason ?? undefined,
                      }, `${task.title} · ${info.name} · ${nodeStatusLabel(info.status)}${usable ? '' : '（不可选）'}`)
                    }),
                  ])
                  : h('div', { key: 'no-projects', className: 'mw-hint' }, '还没有项目，请先创建项目。'),
                selectedInfo !== null
                  ? h('div', {
                    key: 'bound-node', className: 'mw-confirm-bound-node',
                    title: '随项目绑定，不可更换', 'aria-label': '运行节点随项目绑定，不可更换',
                  }, [
                    selectedTask
                      ? h(ProjectFolderIcon, { key: 'node-icon', task: selectedTask, active: false })
                      : null,
                    h('span', { key: 'text' }, `${selectedTask?.title ?? ''} · ${selectedInfo.name} · ${nodeStatusLabel(selectedInfo.status)}`),
                  ])
                  : null,
              ]),
              h('div', { key: 'brief', className: 'mw-field' }, [
                h('label', { key: 'label', className: 'mw-field-label', htmlFor: `mw-confirm-brief-${id}` }, '本次任务'),
                h('textarea', {
                  key: 'input', id: `mw-confirm-brief-${id}`, className: 'mw-field-textarea', rows: 4,
                  value: edit.brief ?? '', disabled: executing || busy[id],
                  onChange: event => updateEdit(id, { brief: event.target.value }),
                }),
              ]),
            ]),
          errorText
            ? h('div', { key: 'error', className: 'mw-confirm-error', role: 'alert' }, errorText)
            : null,
          executing
            ? h('div', { key: 'executing', className: 'mw-confirm-executing', role: 'status' }, [
              h('span', { key: 'spinner', className: 'mw-spinner' }), '确认中…',
            ])
            : null,
          pending
            ? h('div', { key: 'actions', className: 'mw-confirm-actions' }, [
              h('button', {
                key: 'cancel', type: 'button', className: 'mw-button mw-button-ghost',
                disabled: busy[id], onClick: () => { void cancel(proposal) },
              }, '取消'),
              h('button', {
                key: 'confirm', type: 'button', className: 'mw-button mw-button-primary',
                disabled: busy[id] || (!create && !tasksAvailable),
                onClick: () => { void confirm(proposal) },
              }, busy[id] ? '确认中…' : (create ? '确认创建项目' : '确认创建会话')),
            ])
            : null,
        ])
      }))
    }

    async function actionRefresh(workbench, props) {
      if (props?.actions?.refresh) await props.actions.refresh()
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
      ctx.slots.inject('settings.section', () => ctx.slots.register({
        name: 'settings.section',
        id: 'moss-nodes',
        order: 30,
        label: () => '节点',
        inject: () => ({}),
      }, NodesSection))
      const store = createStore()
      let refreshPromise = null
      let refreshQueued = false
      let expandedInitialized = false

      function refresh() {
        if (refreshPromise !== null) {
          refreshQueued = true
          return refreshPromise
        }
        refreshPromise = (async () => {
          do {
            refreshQueued = false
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
            }
          } while (refreshQueued)
        })().finally(() => {
          refreshPromise = null
          refreshQueued = false
        })
        return refreshPromise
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
          case 'E_NODE_OFFLINE':
            return '节点离线，暂时无法创建本地项目。请确认 Mac 上的 moss node 正在运行后重试。'
          case 'E_NODE_INCOMPATIBLE':
            return '节点版本不兼容，请先升级 moss node 后重试。'
          case 'E_NODE_REVOKED':
            return '节点已撤销，无法创建本地项目。'
          case 'E_NODE_UNKNOWN_STATUS':
            return '暂时无法确认节点状态，请稍后重试。'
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
          const localService = typeof ctx.get === 'function'
            ? ctx.get('mossLocalSessions')
            : (ctx.reflect && typeof ctx.reflect.get === 'function'
              ? ctx.reflect.get('mossLocalSessions', false) : null)
          if (localService && typeof localService.leaveLocal === 'function') localService.leaveLocal()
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
          store.update({ seenDone: [...seenDone], activeLocalSession: null })
          ctx.layout.selectPanel(null)
          ctx.uiWorkspace.openSession(state.mainSessionId)
        },
        openSession(sessionId) {
          const state = store.getSnapshot()
          const parent = state.tasks.find(task =>
            (task.sessions ?? []).some(session => session.sessionId === sessionId))
          const localService = typeof ctx.get === 'function'
            ? ctx.get('mossLocalSessions')
            : (ctx.reflect && typeof ctx.reflect.get === 'function'
              ? ctx.reflect.get('mossLocalSessions', false) : null)
          if (parent !== undefined && isLocalTask(parent)) {
            if (!state.expanded.includes(parent.taskId)) {
              store.update({ expanded: [...state.expanded, parent.taskId] })
            }
            seenDone.add(sessionId)
            if (localService && typeof localService.openSession === 'function') {
              void localService.openSession(sessionId, parent)
              return
            }
            store.update({
              seenDone: [...seenDone],
              activeLocalSession: {
                sessionId, taskId: parent.taskId,
                taskTitle: parent.title ?? '', nodeId: parent.nodeId,
              },
            })
            ctx.layout.selectPanel(LOCAL_SESSION_PANEL)
            return
          }
          // 与 openMain 同理：DSH catalog 不认识这条会话时 retain 会打崩 slot。
          if (ctx.sessions.list.getSnapshot().byId?.[sessionId] === undefined) return
          if (parent !== undefined && !state.expanded.includes(parent.taskId)) {
            store.update({ expanded: [...state.expanded, parent.taskId] })
          }
          seenDone.add(sessionId)
          if (localService && typeof localService.leaveLocal === 'function') {
            localService.leaveLocal()
          }
          store.update({ seenDone: [...seenDone], activeLocalSession: null })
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
          const state = store.getSnapshot()
          const parent = state.tasks.find(task =>
            (task.sessions ?? []).some(session => session.sessionId === sessionId))
          const localService = typeof ctx.get === 'function'
            ? ctx.get('mossLocalSessions')
            : (ctx.reflect && typeof ctx.reflect.get === 'function'
              ? ctx.reflect.get('mossLocalSessions', false) : null)
          if (parent !== undefined && isLocalTask(parent)
              && localService && typeof localService.archiveSession === 'function') {
            return Promise.resolve(localService.archiveSession(sessionId, true)).then(() => refresh())
          }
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
          store.update({ selectedTaskId: taskId, expanded: [...expanded], activeLocalSession: null })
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
            if (isLocalTask(task)) {
              if (typeof remote.createLocalSession !== 'function') {
                throw new Error('E_CREATE_FAILED')
              }
              const createdLocal = resultValue(await remote.createLocalSession({ taskId }))
              const localSessionId = createdLocal?.sessionId
              if (typeof localSessionId !== 'string' || localSessionId === '') {
                throw new Error('E_CREATE_FAILED')
              }
              const currentLocal = store.getSnapshot()
              const expandedLocal = currentLocal.expanded.includes(taskId)
                ? currentLocal.expanded : [...currentLocal.expanded, taskId]
              seenDone.add(localSessionId)
              store.update({
                creatingTaskId: null,
                createError: null,
                expanded: expandedLocal,
                seenDone: [...seenDone],
              })
              try {
                await refresh()
                actions.openSession(localSessionId)
              } finally {
                bumpInternal(-1)
              }
              return localSessionId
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
        markSessionRead(sessionId) {
          if (typeof remote.markSessionRead !== 'function') return Promise.resolve()
          return Promise.resolve().then(() =>
            remote.markSessionRead({ sessionId })).catch(() => {})
        },
        requestLocalRename(sessionId, currentTitle) {
          store.update({
            localRename: { sessionId, currentTitle: currentTitle ?? '', error: null },
          })
        },
        closeLocalRename() {
          store.update({ localRename: null })
        },
        async renameLocalSession(sessionId, title) {
          if (typeof remote.renameLocalSession !== 'function') {
            throw new Error('E_SESSION_RENAME_FAILED')
          }
          const updated = resultValue(await remote.renameLocalSession({ sessionId, title }))
          const localService = typeof ctx.get === 'function'
            ? ctx.get('mossLocalSessions')
            : (ctx.reflect && typeof ctx.reflect.get === 'function'
              ? ctx.reflect.get('mossLocalSessions', false) : null)
          if (localService && typeof localService.refresh === 'function') {
            try { await localService.refresh() } catch { /* workbench refresh still runs */ }
          }
          await refresh()
          return updated
        },
        async setLocalSessionArchived(sessionId, archived) {
          const localService = typeof ctx.get === 'function'
            ? ctx.get('mossLocalSessions')
            : (ctx.reflect && typeof ctx.reflect.get === 'function'
              ? ctx.reflect.get('mossLocalSessions', false) : null)
          if (!localService || typeof localService.archiveSession !== 'function') {
            throw new Error('E_UNAVAILABLE')
          }
          await localService.archiveSession(sessionId, archived)
          await refresh()
        },
        async deleteLocalSession(sessionId) {
          const localService = typeof ctx.get === 'function'
            ? ctx.get('mossLocalSessions')
            : (ctx.reflect && typeof ctx.reflect.get === 'function'
              ? ctx.reflect.get('mossLocalSessions', false) : null)
          if (!localService || typeof localService.deleteSession !== 'function') {
            throw new Error('E_UNAVAILABLE')
          }
          await localService.deleteSession(sessionId)
          await refresh()
        },
        requestLocalDelete(sessionId, currentTitle) {
          store.update({
            localDelete: { sessionId, title: currentTitle ?? '' },
          })
        },
        closeLocalDelete() {
          store.update({ localDelete: null })
        },
      }

      if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
        const onOpenMain = () => actions.openMain()
        document.addEventListener('moss-open-main', onOpenMain)
        ctx.effect(() => () => document.removeEventListener('moss-open-main', onOpenMain),
          'moss-workbench: local open main')
      }

      if (ctx.contextMenus && typeof ctx.contextMenus.register === 'function') {
        ctx.effect(() => ctx.contextMenus.register({
          id: 'moss.localSession',
          target: 'mossLocalSession',
          order: 90,
          resolve: target => {
            const sessionId = target?.sessionId
            if (typeof sessionId !== 'string' || sessionId === '') return []
            const snapshot = store.getSnapshot()
            const task = snapshot.tasks.find(item =>
              (item.sessions ?? []).some(session => session.sessionId === sessionId))
            if (task === undefined || !isLocalTask(task)) return []
            const session = (task.sessions ?? []).find(item => item.sessionId === sessionId)
            if (session === undefined) return []
            const items = [{
              id: 'moss-local-rename',
              label: '重命名',
              run: () => {
                actions.requestLocalRename(sessionId,
                  sessionLabel(session, task, {}))
              },
            }]
            if (session.completionUnread === true) {
              items.push({
                id: 'moss-local-read',
                label: '标为已读',
                run: () => {
                  void actions.markSessionRead(sessionId).then(() => refresh())
                },
              })
            }
            const archived = session.archived === true
            items.push({
              id: 'moss-local-archive',
              label: archived ? '取消归档' : '归档会话',
              failureLabel: '操作失败，请重试。',
              run: () => actions.setLocalSessionArchived(sessionId, !archived),
            })
            items.push({
              id: 'moss-local-copy-id',
              label: '复制 Session ID',
              run: () => {
                try {
                  if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
                    void navigator.clipboard.writeText(sessionId)
                  }
                } catch { /* clipboard unavailable */ }
              },
            })
            items.push({
              id: 'moss-local-delete',
              label: '删除会话',
              danger: true,
              run: () => {
                actions.requestLocalDelete(sessionId, sessionLabel(session, task, {}))
              },
            })
            return items
          },
        }), 'moss-workbench: local session menu')
      }

      const injected = {
        workbench: store,
        actions,
        contextMenus: ctx.contextMenus,
        focusedSessionId,
        searchSessions: (query, signal) => ctx.sessions.search(query, signal),
        latestTurnOf: (sessionId) => {
          try {
            const binding = ctx.sessions?.binding?.(sessionId)
            if (!binding) return null
            const chat = ctx.uiConversation?.binding?.(binding)?.target?.('chat')
            const snapshot = chat?.getSnapshot?.()
            // 取包含 open turn 的最新 turn：open turn 尚未发布 turn-tail，旧 tail 不得抢认领新提案。
            const order = snapshot?.timeline?.turnOrder
            return Array.isArray(order) && order.length > 0 ? order[order.length - 1] : null
          } catch { return null }
        },
      }
      ctx.effect(() => {
        void refresh()
        const timer = setInterval(() => { void refresh() }, 2500)
        return () => clearInterval(timer)
      }, 'moss-workbench: refresh')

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
        key: LOCAL_SESSION_PANEL,
        inject: () => injected,
      }, LocalSessionPanel))

      ctx.slots.inject('conversation.chat.turnTail', () => ctx.slots.register({
        name: 'conversation.chat.turnTail',
        id: 'moss-confirmations',
        priority: 100,
        inject: () => ({ ...injected, remote }),
      }, ConfirmationCards))

      ctx.slots.inject('conversation.input.dock', () => ctx.slots.register({
        name: 'conversation.input.dock',
        id: 'moss-confirmations-active',
        order: 5,
        inject: () => ({ ...injected, remote, activeOnly: true }),
      }, ConfirmationCards))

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
.mw-status-dot.is-ongoing{background:var(--dsw-alias-state-business-primary);animation:mw-main-light-breathe 2s ease-in-out infinite}
@media (prefers-reduced-motion: reduce){.mw-status-dot.is-ongoing{animation:none}}
.mw-error{display:flex;flex-direction:column;align-items:flex-start;gap:8px}
.mw-actions{display:flex;align-items:center;gap:8px;flex:none}
.mw-task-row{display:flex;align-items:center;gap:2px;min-width:0;border-radius:var(--dsw-radius-md);padding-right:4px}
.mw-task-row:hover,.mw-task-row.selected{background-color:var(--dsw-alias-interactive-bg-hover)}
.mw-task-row .mw-actions{opacity:0;visibility:hidden;gap:1px}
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
/* v38 节点状态图标、节点设置、本地会话面板与确认卡片 */
body{--moss-node-online:#2e7d5e;--moss-node-muted:#75807a;--moss-node-incompatible:#8f641f}
body[data-ds-dark-theme]{--moss-node-online:#79ad91;--moss-node-muted:#7c8580;--moss-node-incompatible:#c09a5e}
.mw-node-folder{display:block}
.mw-node-folder.is-online{color:var(--moss-node-online)}
.mw-node-folder.is-offline,.mw-node-folder.is-unknown{color:var(--moss-node-muted)}
.mw-node-folder.is-incompatible{color:var(--moss-node-incompatible)}
.mw-node-folder.is-revoked{color:var(--moss-node-muted)}
.mw-field-select{height:34px;padding:0 8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-primary);font:inherit;font-size:13px}
.mw-node-list{display:flex;flex-direction:column;gap:10px}
.mw-node-card{display:flex;flex-direction:column;gap:6px;padding:12px 14px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-md);background:var(--dsw-alias-card-fill)}
.mw-node-card-head{display:flex;align-items:center;justify-content:space-between;gap:8px}
.mw-node-card-name{font-weight:500;min-width:0;overflow-wrap:anywhere}
.mw-node-status-text{font-size:12px;line-height:18px;padding:1px 8px;border-radius:999px;background:color-mix(in srgb,var(--moss-node-muted) 14%,transparent);color:var(--moss-node-muted)}
.mw-node-status-text.is-online{background:color-mix(in srgb,var(--moss-node-online) 11%,transparent);color:var(--moss-node-online)}
.mw-node-status-text.is-offline,.mw-node-status-text.is-unknown{background:color-mix(in srgb,var(--moss-node-muted) 14%,transparent);color:var(--moss-node-muted)}
.mw-node-status-text.is-incompatible{background:color-mix(in srgb,var(--moss-node-incompatible) 14%,transparent);color:var(--moss-node-incompatible)}
.mw-node-status-text.is-revoked{background:color-mix(in srgb,var(--moss-node-muted) 14%,transparent);color:var(--moss-node-muted)}
.mw-node-card-meta{display:flex;flex-direction:column;gap:2px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary);overflow-wrap:anywhere}
.mw-node-pair-code{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:10px 12px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);margin-bottom:8px}
.mw-node-pair-code code{font-size:16px;letter-spacing:.06em;font-weight:600;color:var(--dsw-alias-label-primary)}
.mw-node-info-grid{display:flex;flex-direction:column;gap:6px}
.mw-node-info-row{display:flex;gap:12px;font-size:13px;line-height:20px;min-width:0}
.mw-node-info-label{flex:none;width:96px;color:var(--dsw-alias-label-tertiary)}
.mw-node-info-value{min-width:0;overflow-wrap:anywhere;color:var(--dsw-alias-label-primary)}
.mw-node-info-warn{margin-top:2px;font-size:12px;line-height:18px;color:var(--moss-node-muted)}
.mw-node-info-warn.is-incompatible{color:var(--moss-node-incompatible)}
.mw-local-session{display:flex;flex-direction:column;height:100%;min-height:0;background:var(--dsw-alias-bg-base)}
.mw-local-session-bar{display:flex;align-items:center;gap:10px;min-height:44px;padding:6px 12px;border-bottom:1px solid var(--dsw-alias-border-l2);box-sizing:border-box;flex-wrap:wrap}
.mw-local-session-title{font-weight:500;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1}
.mw-local-session-node{display:flex;align-items:center;gap:6px;font-size:12px;color:var(--dsw-alias-label-secondary);flex:none}
.mw-local-session-body{flex:1;min-height:0;display:flex;flex-direction:column}
.mw-local-session-state{display:flex;align-items:center;gap:8px;justify-content:center;padding:48px 20px;color:var(--dsw-alias-label-secondary);font-size:14px;text-align:center;flex-direction:column}
.mw-local-session-actions{display:flex;gap:8px;justify-content:center;flex-wrap:wrap}
.mw-local-session-frame{flex:1;width:100%;min-height:0;border:0;background:var(--dsw-alias-bg-base)}
.mw-confirmations{display:flex;flex-direction:column;gap:10px;margin-top:10px}
.mw-confirmations.is-dock{box-sizing:border-box;width:100%;max-width:calc(var(--dsh-composer-card-max-width,912px) + 2 * var(--dsh-composer-side-clearance,16px));margin:10px auto 0;padding:0 var(--dsh-composer-side-clearance,16px)}
.mw-confirm-card{--mw-confirm-bg:var(--dsw-alias-card-fill);display:flex;flex-direction:column;gap:8px;width:min(620px,96%);padding:12px 14px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-md);background:var(--dsw-alias-card-fill);box-sizing:border-box;text-align:left}
.mw-confirm-card.is-confirmed{--mw-confirm-bg:color-mix(in srgb,var(--dsw-alias-state-success-primary) 5%,var(--dsw-alias-card-fill));border-color:color-mix(in srgb,var(--dsw-alias-state-success-primary) 45%,var(--dsw-alias-border-l2))}
.mw-confirm-card.is-cancelled,.mw-confirm-card.is-expired{opacity:1}
.mw-confirm-head{display:flex;align-items:center;justify-content:space-between;gap:8px}
.mw-confirm-title{font-size:14px;font-weight:600;color:var(--dsw-alias-label-primary)}
.mw-confirm-status{font-size:12px;color:var(--dsw-alias-label-secondary)}
.mw-confirm-fields{display:flex;flex-direction:column;gap:8px}
.mw-confirm-bound-node{display:flex;align-items:center;gap:6px;padding:6px 8px;border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-interactive-bg-hover);font-size:12px;line-height:18px;color:var(--dsw-alias-label-secondary)}
.mw-confirm-meta{font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mw-confirm-error{font-size:12px;line-height:18px;color:var(--dsw-alias-state-error-primary)}
.mw-confirm-result{font-size:12px;line-height:18px;color:var(--dsw-alias-label-secondary);overflow-wrap:anywhere}
.mw-confirm-eyebrow.is-confirmed{color:var(--dsw-alias-state-success-primary)}
.mw-confirm-eyebrow.is-cancelled,.mw-confirm-eyebrow.is-expired{color:var(--dsw-alias-label-secondary)}
.mw-confirm-value{font-size:13px;line-height:20px;color:var(--dsw-alias-label-primary);white-space:pre-wrap;overflow-wrap:anywhere}
.mw-confirm-block-wrap{position:relative;min-width:0}
.mw-confirm-block-body{display:flex;flex-direction:column;gap:8px;min-width:0}
.mw-confirm-block-wrap.is-collapsed .mw-confirm-block-body{max-height:240px;overflow:hidden}
.mw-confirm-block-wrap.is-collapsed::after{content:"";position:absolute;left:0;right:0;bottom:0;height:44px;pointer-events:none;background:linear-gradient(to bottom,transparent,var(--mw-confirm-bg,var(--dsw-alias-card-fill)))}
.mw-confirm-toggle{appearance:none;align-self:flex-start;padding:2px 0;border:0;background:transparent;color:var(--dsw-alias-state-business-primary);cursor:pointer;font:inherit;font-size:12px;line-height:18px;font-weight:500}
.mw-confirm-toggle:hover{text-decoration:underline}
.mw-confirm-toggle:focus-visible{outline:2px solid var(--dsw-alias-state-business-primary);outline-offset:1px}
.mw-confirm-executing{display:flex;align-items:center;gap:6px;font-size:12px;color:var(--dsw-alias-label-secondary)}
.mw-confirm-actions{display:flex;justify-content:flex-end;gap:8px;flex-wrap:wrap}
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
  .mw-task-row .mw-actions{opacity:1;visibility:visible}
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

/* v38 审计修订：状态点、节点设置、本地会话与确认卡片暖色样式 */
.mw-node-folder.is-server{color:var(--moss-node-online)}
.mw-node-folder.is-active{filter:drop-shadow(0 0 2px color-mix(in srgb,currentColor 35%,transparent))}
.mw-node-dot{display:inline-block;width:7px;height:7px;border-radius:50%;background:var(--moss-node-muted);flex:none}
.mw-node-dot.is-online{background:var(--moss-node-online)}
.mw-node-dot.is-incompatible{background:var(--moss-node-incompatible)}
.mw-node-dot.is-revoked{background:var(--moss-node-muted)}
.mw-node-status-text{display:inline-flex;align-items:center;gap:5px}
.mw-node-card-detail{font-size:12px;line-height:18px;color:var(--dsw-alias-label-secondary)}
.mw-node-card-name{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-node-card-line{display:block;min-width:0}
.mw-node-card-note{display:block;font-size:11px;line-height:16px;color:var(--dsw-alias-label-tertiary)}
.mw-ellipsis{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;min-width:0}
.mw-node-revoke-confirm{display:flex;flex-direction:column;gap:8px;padding:10px;border:1px solid color-mix(in srgb,var(--dsw-alias-state-error-primary) 35%,var(--dsw-alias-border-l2));border-radius:var(--dsw-radius-sm);background:color-mix(in srgb,var(--dsw-alias-state-error-primary) 5%,var(--dsw-alias-bg-base))}
.mw-node-revoke-text{margin:0;font-size:12px;line-height:18px;color:var(--dsw-alias-label-secondary)}
.mw-node-pair-card{display:flex;flex-direction:column;gap:8px;padding:10px 12px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-bg-base);margin-bottom:8px}
.mw-node-pair-row{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.mw-node-pair-card .mw-node-pair-code{display:inline-block;margin:0;padding:2px 8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-sm);background:var(--dsw-alias-card-fill);font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:16px;line-height:24px;letter-spacing:.06em;font-weight:600;color:var(--dsw-alias-label-primary)}
.mw-node-pair-steps{margin:0;padding:0;list-style:none;display:flex;flex-direction:column;gap:2px;font-size:12px;line-height:20px;color:var(--dsw-alias-label-secondary)}
.mw-node-pref-card{display:flex;flex-direction:column;gap:8px;padding:12px 14px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-md);background:var(--dsw-alias-card-fill)}
.mw-node-pref-head{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
.mw-node-pref-title{font-size:14px;line-height:20px;font-weight:600;color:var(--dsw-alias-label-primary)}
.mw-node-pref-head .mw-field-select{min-width:220px;max-width:100%}
.mw-nodes-footnote{margin-top:16px}
.mw-button-primary{background:var(--dsw-alias-state-business-primary);border-color:transparent;color:#fff}
.mw-button-primary:hover{background:color-mix(in srgb,var(--dsw-alias-state-business-primary) 88%,#000)}
.mw-button-primary:disabled{opacity:.55;cursor:default}
.mw-button-danger{background:var(--dsw-alias-state-error-primary);border-color:transparent;color:#fff}
.mw-button-danger:disabled{opacity:.55;cursor:default}
.mw-button-danger-ghost{border-color:color-mix(in srgb,var(--dsw-alias-state-error-primary) 45%,var(--dsw-alias-border-l2));background:transparent;color:var(--dsw-alias-state-error-primary)}
.mw-local-session-bar{min-height:36px;height:36px;padding:0 12px;justify-content:space-between;flex-wrap:nowrap}
.mw-local-session-node{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-session-node span:last-child{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.mw-local-session-kind{font-size:12px;color:var(--dsw-alias-label-tertiary);flex:none}
.mw-local-session-state-title{font-size:14px;line-height:22px;font-weight:500;color:var(--dsw-alias-label-primary)}
.mw-local-session-state-detail{font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary)}
.mw-local-session-state.mw-error .mw-local-session-state-title{color:var(--dsw-alias-label-primary)}
.mw-confirm-card{--mw-confirm-bg:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 5%,var(--dsw-alias-card-fill));width:min(620px,100%);border-color:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 38%,var(--dsw-alias-border-l2));background:var(--mw-confirm-bg)}
.mw-confirm-card.is-confirmed{--mw-confirm-bg:color-mix(in srgb,var(--dsw-alias-state-success-primary) 5%,var(--dsw-alias-card-fill));border-color:color-mix(in srgb,var(--dsw-alias-state-success-primary) 40%,var(--dsw-alias-border-l2));background:var(--mw-confirm-bg)}
.mw-confirm-card.is-cancelled,.mw-confirm-card.is-expired{--mw-confirm-bg:color-mix(in srgb,var(--dsw-alias-label-tertiary) 6%,var(--dsw-alias-card-fill));background:var(--mw-confirm-bg);border-color:color-mix(in srgb,var(--dsw-alias-label-tertiary) 42%,var(--dsw-alias-border-l2))}
.mw-confirm-head{justify-content:flex-start;gap:8px;align-items:center}
.mw-confirm-eyebrow{font-size:12px;line-height:18px;font-weight:600;color:var(--dsw-alias-label-primary)}
.mw-confirm-kind{font-size:11px;line-height:18px;padding:1px 8px;border-radius:999px;border:1px solid color-mix(in srgb,var(--dsw-alias-state-warn-primary) 35%,var(--dsw-alias-border-l2));color:var(--dsw-alias-label-secondary)}
.mw-confirm-card-title{font-size:14px;line-height:20px;font-weight:600;color:var(--dsw-alias-label-primary);overflow-wrap:anywhere}
.mw-confirm-intro{font-size:12px;line-height:18px;color:var(--dsw-alias-label-secondary)}
.mw-confirm-node-row{display:flex;align-items:center;gap:6px;min-width:0}
.mw-confirm-node-row .mw-field-select{flex:1;min-width:0}
.mw-confirm-result{font-size:13px;line-height:20px;color:var(--dsw-alias-label-primary)}
@media (max-width:767px){
  .mw-node-pref-head{flex-direction:column;align-items:stretch}
  .mw-node-pref-head .mw-field-select{width:100%;min-width:0}
  .mw-node-card-head{flex-wrap:wrap}
  .mw-node-card .mw-actions .mw-button{flex:1 1 auto}
  .mw-node-pair-row .mw-button{flex:1 1 auto}
  .mw-local-session-actions{flex-direction:column;align-items:stretch;width:min(280px,100%)}
  .mw-local-session-actions .mw-button{width:100%}
  .mw-confirm-card{width:100%;padding:12px}
  .mw-confirm-actions .mw-button{flex:1 1 auto;min-height:44px}
  .mw-confirm-card .mw-field-input,.mw-confirm-card .mw-field-textarea{min-height:44px}
  .mw-field-input,.mw-field-select{min-height:44px}
  .mw-node-pref-head .mw-field-select,.mw-task-dialog .mw-field-select,.mw-task-dialog .mw-field-input{min-height:44px}
}
`,
      },
    },
  }),
})
