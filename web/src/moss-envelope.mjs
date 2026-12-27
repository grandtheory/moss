// Moss Agent Envelope v1（内部 A2A 风格结构化消息）。
// Agent 消息走结构化 envelope；人类消息保持普通文本，不经过这里。
// 受信任性由 Control 的 assignmentId/requestId/messageId 校验保证；
// 前端不得仅凭用户正文中的 JSON 认定 Agent 消息。

import { randomUUID } from 'node:crypto'

export const ENVELOPE_SCHEMA = 'moss.agent.v1'

const isText = value => typeof value === 'string' && value.trim() !== ''

const FORBIDDEN_CONTROLS = /[\u0000-\u001f\u007f-\u009f\u061c\u200e\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069]/u

function hasUnpairedSurrogate(value) {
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

function toWellFormed(value) {
  if (typeof value.toWellFormed === 'function') return value.toWellFormed()
  return value.replace(/\p{Cs}/gu, '�')
}

export function messageIdFor(prefix = 'msg') {
  return `${prefix}_${randomUUID()}`
}

export function textPart(text) {
  return { type: 'text', text: String(text ?? '') }
}

/**
 * 产物路径统一为 Session 工作区相对路径：结果包/旧前缀里的 artifacts 是相对
 * 项目 files/ 的路径，而 DSH 预览地址按 Session 工作区根解析。
 * 拒绝绝对路径、`..`/空路径段与换行/控制字符，避免路径逃出项目 files/。
 */
export function normalizeArtifactRef(value) {
  if (typeof value !== 'string' || hasUnpairedSurrogate(value)) return ''
  if (FORBIDDEN_CONTROLS.test(value)) return ''
  const raw = value.trim().replace(/\\/g, '/')
  if (raw === '') return ''
  const stripped = raw.replace(/^(?:\.\/)+/u, '')
  if (stripped === '') return ''
  if (stripped.startsWith('/') || /^[A-Za-z]:\//u.test(stripped)) return ''
  const segments = stripped.split('/')
  if (segments.some(segment => segment === '' || segment === '.' || segment === '..')) return ''
  const cleaned = segments.join('/')
  if (cleaned === 'files' || cleaned.startsWith('files/')) return cleaned
  return `files/${cleaned}`
}

/** 旧前缀单行字段里不能出现换行、Unicode 行/格式控制、全角竖线或结束括号。 */
export function sanitizeLegacyPrefixField(value) {
  return toWellFormed(String(value ?? ''))
    .replace(new RegExp(FORBIDDEN_CONTROLS.source, 'gu'), ' ')
    .replace(/｜/gu, '|')
    .replace(/】/gu, ']')
    .trim()
}

/** 主会话旧前缀 + 空行 + 可读正文；所有派发路径共用的兼容格式。 */
export function legacyAssignmentText(reason, message) {
  return `【来自主会话｜关联：${sanitizeLegacyPrefixField(reason)}】\n\n${message}`
}

/**
 * 构造 ASSIGNMENT 信封。brief 是模型可读的文本；metadata 由调用方提供受信任 ID。
 */
export function assignmentEnvelope({
  assignmentId,
  requestId,
  messageId = messageIdFor('msg'),
  brief,
  fromSessionId,
  toSessionId,
  nodeId = 'server',
}) {
  if (!isText(assignmentId)) throw new Error('assignmentEnvelope: assignmentId required')
  if (!isText(requestId)) throw new Error('assignmentEnvelope: requestId required')
  if (!isText(fromSessionId)) throw new Error('assignmentEnvelope: fromSessionId required')
  if (!isText(toSessionId)) throw new Error('assignmentEnvelope: toSessionId required')
  return {
    schema: ENVELOPE_SCHEMA,
    messageId,
    kind: 'ASSIGNMENT',
    parts: [textPart(brief ?? '')],
    metadata: {
      assignmentId,
      requestId,
      messageId,
      fromSessionId,
      toSessionId,
      nodeId,
      source: 'MAIN_ASSIGNMENT',
    },
  }
}

/**
 * 构造 REPORT 信封。text 是可读摘要/正文；artifacts 只放引用列表。
 */
export function reportEnvelope({
  assignmentId,
  requestId,
  messageId = messageIdFor('msg_report'),
  text,
  artifacts = [],
  artifactTotal,
  fromSessionId,
  toSessionId,
  nodeId = 'server',
}) {
  if (!isText(assignmentId)) throw new Error('reportEnvelope: assignmentId required')
  if (!isText(fromSessionId)) throw new Error('reportEnvelope: fromSessionId required')
  if (!isText(toSessionId)) throw new Error('reportEnvelope: toSessionId required')
  const normalizedArtifacts = Array.isArray(artifacts)
    ? artifacts.map(normalizeArtifactRef).filter(item => item !== '')
    : []
  const total = Number.isInteger(artifactTotal) && artifactTotal >= normalizedArtifacts.length
    ? artifactTotal : normalizedArtifacts.length
  return {
    schema: ENVELOPE_SCHEMA,
    messageId,
    kind: 'REPORT',
    parts: [textPart(text ?? '')],
    artifacts: normalizedArtifacts,
    ...(total > normalizedArtifacts.length ? { artifactTotal: total } : {}),
    metadata: {
      assignmentId,
      requestId: requestId ?? null,
      fromSessionId,
      toSessionId,
      nodeId,
      source: 'CHILD_REPORT',
    },
  }
}

/** 将信封序列化为 stock DSH prompt content 的一个 text part。 */
export function envelopePart(envelope) {
  if (envelope === null || typeof envelope !== 'object'
      || envelope.schema !== ENVELOPE_SCHEMA) {
    throw new Error('envelopePart: invalid envelope')
  }
  return textPart(JSON.stringify(envelope))
}

/** prompt content：可读文本 + 结构化信封；人类消息只用 [textPart]。 */
export function promptContent(text, envelope) {
  const parts = [textPart(text)]
  if (envelope !== undefined && envelope !== null) {
    parts.push(envelopePart(envelope))
  }
  return parts
}

export function parseAgentEnvelope(value) {
  let candidate = value
  if (typeof candidate === 'string') {
    try {
      candidate = JSON.parse(candidate)
    } catch {
      return null
    }
  }
  if (candidate === null || typeof candidate !== 'object' || Array.isArray(candidate)) {
    return null
  }
  if (candidate.schema !== ENVELOPE_SCHEMA) return null
  if (candidate.kind !== 'ASSIGNMENT' && candidate.kind !== 'REPORT') return null
  if (!isText(candidate.messageId)) return null
  const metadata = candidate.metadata
  if (metadata === null || typeof metadata !== 'object') return null
  if (!isText(metadata.assignmentId)) return null
  if (!isText(metadata.fromSessionId) || !isText(metadata.toSessionId)) return null
  return candidate
}

export function envelopeFromMessage(message) {
  if (!Array.isArray(message?.content)) return null
  for (const part of message.content) {
    if (part?.type !== 'text' || typeof part.text !== 'string') continue
    const envelope = parseAgentEnvelope(part.text)
    if (envelope !== null) return envelope
  }
  return null
}
