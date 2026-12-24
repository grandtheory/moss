// Moss Agent Envelope v1（内部 A2A 风格结构化消息）。
// Agent 消息走结构化 envelope；人类消息保持普通文本，不经过这里。
// 受信任性由 Control 的 assignmentId/requestId/messageId 校验保证；
// 前端不得仅凭用户正文中的 JSON 认定 Agent 消息。

import { randomUUID } from 'node:crypto'

export const ENVELOPE_SCHEMA = 'moss.agent.v1'

const isText = value => typeof value === 'string' && value.trim() !== ''

export function messageIdFor(prefix = 'msg') {
  return `${prefix}_${randomUUID()}`
}

export function textPart(text) {
  return { type: 'text', text: String(text ?? '') }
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
  fromSessionId,
  toSessionId,
  nodeId = 'server',
}) {
  if (!isText(assignmentId)) throw new Error('reportEnvelope: assignmentId required')
  if (!isText(fromSessionId)) throw new Error('reportEnvelope: fromSessionId required')
  if (!isText(toSessionId)) throw new Error('reportEnvelope: toSessionId required')
  return {
    schema: ENVELOPE_SCHEMA,
    messageId,
    kind: 'REPORT',
    parts: [textPart(text ?? '')],
    artifacts: Array.isArray(artifacts) ? artifacts : [],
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
