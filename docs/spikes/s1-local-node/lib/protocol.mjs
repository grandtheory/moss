// Minimal S1 node protocol helpers.
//
// This is intentionally a smaller wire contract than the planned v37 A2A
// Assignment ledger: it only proves pairing/auth/heartbeat/command ack,
// assignment dispatch/start/report, turn events and reconnect probe. Field
// names are aligned with the architecture deep-dive where practical.

import path from 'node:path'

export const PROTOCOL = 'moss.node.v1'
export const ENVELOPE_SCHEMA = 'moss.agent.v1'

const ID_PATTERN = /^[A-Za-z0-9_.:@/-]{1,200}$/

export function isSafeId(value) {
  return typeof value === 'string' && ID_PATTERN.test(value)
}

export function requireId(value, name) {
  if (!isSafeId(value)) throw new Error(`${name} must match ${ID_PATTERN}`)
  return value
}

export function makeEnvelope({
  messageId,
  assignmentId,
  requestId,
  fromSessionId = 'main',
  toSessionId = 'local-worker',
  nodeId,
  text,
}) {
  return {
    schema: ENVELOPE_SCHEMA,
    messageId,
    kind: 'ASSIGNMENT',
    parts: [{ type: 'text', text }],
    artifacts: [],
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

/** Validate the minimal Envelope v1 shape and return the prompt text. */
export function validateEnvelope(envelope) {
  if (envelope === null || typeof envelope !== 'object' || Array.isArray(envelope)) {
    throw new Error('envelope must be an object')
  }
  if (envelope.schema !== ENVELOPE_SCHEMA) {
    throw new Error(`envelope.schema must be ${ENVELOPE_SCHEMA}`)
  }
  if (envelope.kind !== 'ASSIGNMENT') {
    throw new Error('envelope.kind must be ASSIGNMENT for S1 dispatch')
  }
  requireId(envelope.messageId, 'envelope.messageId')
  const metadata = envelope.metadata
  if (metadata === null || typeof metadata !== 'object' || Array.isArray(metadata)) {
    throw new Error('envelope.metadata must be an object')
  }
  requireId(metadata.assignmentId, 'envelope.metadata.assignmentId')
  requireId(metadata.requestId, 'envelope.metadata.requestId')
  requireId(metadata.nodeId, 'envelope.metadata.nodeId')
  requireId(metadata.fromSessionId, 'envelope.metadata.fromSessionId')
  requireId(metadata.toSessionId, 'envelope.metadata.toSessionId')
  if (metadata.source !== 'MAIN_ASSIGNMENT') {
    throw new Error('envelope.metadata.source must be MAIN_ASSIGNMENT')
  }
  if (!Array.isArray(envelope.parts) || envelope.parts.length === 0) {
    throw new Error('envelope.parts must be a non-empty array')
  }
  const text = envelope.parts
    .filter(part => part?.type === 'text' && typeof part.text === 'string')
    .map(part => part.text)
    .join('\n')
    .trim()
  if (text.length === 0) throw new Error('envelope has no text part')
  if (envelope.artifacts !== undefined && !Array.isArray(envelope.artifacts)) {
    throw new Error('envelope.artifacts must be an array when present')
  }
  return text
}

export function validateDispatch(frame) {
  if (frame?.type !== 'assignment.dispatch') {
    throw new Error('frame.type must be assignment.dispatch')
  }
  if (frame.protocol !== PROTOCOL) {
    throw new Error(`protocol must be ${PROTOCOL}`)
  }
  requireId(frame.commandId, 'commandId')
  requireId(frame.assignmentId, 'assignmentId')
  requireId(frame.requestId, 'requestId')
  requireId(frame.messageId, 'messageId')
  requireId(frame.leaseId, 'leaseId')
  requireId(frame.nodeId, 'nodeId')
  if (frame.projectRoot !== undefined && typeof frame.projectRoot !== 'string') {
    throw new Error('projectRoot must be a string')
  }
  if (frame.sessionId !== undefined && frame.sessionId !== null) {
    requireId(frame.sessionId, 'sessionId')
  }
  const text = validateEnvelope(frame.envelope)
  if (frame.envelope.messageId !== frame.messageId
      || frame.envelope.metadata.assignmentId !== frame.assignmentId
      || frame.envelope.metadata.requestId !== frame.requestId
      || frame.envelope.metadata.nodeId !== frame.nodeId) {
    throw new Error('dispatch top-level ids do not match envelope metadata')
  }
  return text
}

/** True when `candidate` resolves to a path equal to or inside a declared root. */
export function isWithinAnyRoot(candidate, roots) {
  if (typeof candidate !== 'string' || candidate === '' || !path.isAbsolute(candidate)) return false
  const normalized = path.resolve(candidate)
  return roots.some(root => {
    if (typeof root !== 'string' || !path.isAbsolute(root)) return false
    const base = path.resolve(root)
    return normalized === base || normalized.startsWith(`${base}${path.sep}`)
  })
}

export function redactSecrets(value) {
  if (Array.isArray(value)) return value.map(redactSecrets)
  if (value !== null && typeof value === 'object') {
    const out = {}
    for (const [key, item] of Object.entries(value)) {
      if (/token|secret|password|cookie|authorization|apiKey/i.test(key)) {
        out[key] = '[redacted]'
      } else {
        out[key] = redactSecrets(item)
      }
    }
    return out
  }
  return value
}
