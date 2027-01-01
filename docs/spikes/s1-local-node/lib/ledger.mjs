// Local Node delivery ledger and outbox backed by SQLite (node:sqlite).
//
// The ledger is NOT a second control plane: it only makes local command
// handling idempotent and keeps events until Portal acknowledges them. Commands
// are keyed by (assignment_id, command_id); outbox frames are keyed by
// event_id so reconnects can safely re-send them.

import { mkdirSync } from 'node:fs'
import { dirname } from 'node:path'
import { DatabaseSync } from 'node:sqlite'

const SCHEMA = `
CREATE TABLE IF NOT EXISTS meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS commands (
  command_id TEXT PRIMARY KEY,
  assignment_id TEXT NOT NULL,
  request_id TEXT NOT NULL,
  message_id TEXT NOT NULL,
  lease_id TEXT NOT NULL,
  node_id TEXT NOT NULL,
  session_id TEXT,
  project_root TEXT,
  envelope_json TEXT NOT NULL,
  state TEXT NOT NULL,
  duplicate INTEGER NOT NULL DEFAULT 0,
  received_at TEXT NOT NULL,
  delivered_at TEXT,
  executed_at TEXT,
  started_at TEXT,
  finished_at TEXT,
  result_json TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_commands_assignment_command
  ON commands(assignment_id, command_id);
CREATE INDEX IF NOT EXISTS idx_commands_assignment
  ON commands(assignment_id);
CREATE TABLE IF NOT EXISTS events (
  event_id TEXT PRIMARY KEY,
  command_id TEXT,
  assignment_id TEXT,
  request_id TEXT,
  message_id TEXT,
  session_id TEXT,
  node_id TEXT NOT NULL,
  wire_type TEXT NOT NULL,
  frame_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  sent_at TEXT,
  acked_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_events_pending
  ON events(acked_at, created_at);
CREATE TABLE IF NOT EXISTS probes (
  probe_id TEXT PRIMARY KEY,
  request_json TEXT NOT NULL,
  result_json TEXT,
  created_at TEXT NOT NULL,
  answered_at TEXT
);
`

export class NodeLedger {
  constructor(filePath) {
    if (!filePath) throw new Error('ledger path required')
    mkdirSync(dirname(filePath), { recursive: true })
    this.path = filePath
    this.db = new DatabaseSync(filePath)
    this.db.exec('PRAGMA journal_mode = WAL')
    this.db.exec('PRAGMA busy_timeout = 3000')
    this.db.exec(SCHEMA)
  }

  close() {
    this.db.close()
  }

  setMeta(key, value) {
    this.db.prepare(
      'INSERT INTO meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value'
    ).run(key, String(value))
  }

  getMeta(key) {
    const row = this.db.prepare('SELECT value FROM meta WHERE key = ?').get(key)
    return row?.value
  }

  /**
   * Persist a dispatch command. Returns { duplicate, command }.
   * A duplicate by (assignmentId, commandId) is recorded nowhere new and must
   * not be delivered to DSH again.
   */
  recordCommand(frame, sessionId = null) {
    const existing = this.db.prepare(
      'SELECT * FROM commands WHERE assignment_id = ? AND command_id = ?'
    ).get(frame.assignmentId, frame.commandId)
    if (existing) return { duplicate: true, command: decodeCommand(existing) }

    const now = new Date().toISOString()
    this.db.prepare(`
      INSERT INTO commands (
        command_id, assignment_id, request_id, message_id, lease_id, node_id,
        session_id, project_root, envelope_json, state, received_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      frame.commandId, frame.assignmentId, frame.requestId, frame.messageId,
      frame.leaseId, frame.nodeId, sessionId, frame.projectRoot ?? null,
      JSON.stringify(frame.envelope), 'persisted', now,
    )
    const row = this.db.prepare('SELECT * FROM commands WHERE command_id = ?')
      .get(frame.commandId)
    return { duplicate: false, command: decodeCommand(row) }
  }

  rejectCommand(frame, code, message) {
    const now = new Date().toISOString()
    this.db.prepare(`
      INSERT OR IGNORE INTO commands (
        command_id, assignment_id, request_id, message_id, lease_id, node_id,
        project_root, envelope_json, state, received_at, finished_at, result_json
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'rejected', ?, ?, ?)
    `).run(
      frame.commandId ?? 'unknown', frame.assignmentId ?? 'unknown',
      frame.requestId ?? 'unknown', frame.messageId ?? 'unknown',
      frame.leaseId ?? 'unknown', frame.nodeId ?? 'unknown',
      frame.projectRoot ?? null, JSON.stringify(frame.envelope ?? null),
      now, now, JSON.stringify({ code, message }),
    )
  }

  nextUndelivered() {
    const row = this.db.prepare(
      "SELECT * FROM commands WHERE state = 'persisted' ORDER BY received_at, command_id LIMIT 1"
    ).get()
    return row ? decodeCommand(row) : undefined
  }

  markDelivered(commandId) {
    const now = new Date().toISOString()
    this.db.prepare(
      "UPDATE commands SET state = 'delivered', delivered_at = ? WHERE command_id = ? AND state = 'persisted'"
    ).run(now, commandId)
  }

  markCommandResult(commandId, result) {
    const now = new Date().toISOString()
    const state = result.ok ? 'dispatched' : 'failed'
    this.db.prepare(`
      UPDATE commands
      SET state = ?, session_id = COALESCE(?, session_id), executed_at = ?,
          finished_at = CASE WHEN ? = 'failed' THEN ? ELSE finished_at END,
          result_json = ?
      WHERE command_id = ?
    `).run(
      state, result.sessionId ?? null, now, state, now,
      JSON.stringify(result), commandId,
    )
  }

  markStarted(commandId, sessionId) {
    const now = new Date().toISOString()
    this.db.prepare(`
      UPDATE commands
      SET state = 'started', started_at = ?, session_id = COALESCE(?, session_id)
      WHERE command_id = ? AND state NOT IN ('reported', 'failed')
    `).run(now, sessionId ?? null, commandId)
  }

  markReported(commandId, report) {
    const now = new Date().toISOString()
    this.db.prepare(`
      UPDATE commands
      SET state = 'reported', session_id = COALESCE(?, session_id),
          finished_at = ?, result_json = ?
      WHERE command_id = ?
    `).run(report.sessionId ?? null, now, JSON.stringify(report), commandId)
  }

  /** Insert one outbox frame. Existing eventIds are ignored idempotently. */
  enqueueEvent(frame, eventId) {
    const now = new Date().toISOString()
    this.db.prepare(`
      INSERT OR IGNORE INTO events (
        event_id, command_id, assignment_id, request_id, message_id,
        session_id, node_id, wire_type, frame_json, created_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      eventId, frame.commandId ?? null, frame.assignmentId ?? null,
      frame.requestId ?? null, frame.messageId ?? null,
      frame.sessionId ?? null, frame.nodeId ?? 'unknown',
      frame.type, JSON.stringify({ ...frame, eventId }), now,
    )
    return eventId
  }

  pendingEvents(limit = 100) {
    return this.db.prepare(
      'SELECT * FROM events WHERE acked_at IS NULL ORDER BY created_at, event_id LIMIT ?'
    ).all(limit).map(decodeEvent)
  }

  markEventSent(eventId) {
    this.db.prepare(
      'UPDATE events SET sent_at = ? WHERE event_id = ? AND sent_at IS NULL'
    ).run(new Date().toISOString(), eventId)
  }

  ackEvent(eventId) {
    this.db.prepare(
      'UPDATE events SET acked_at = COALESCE(acked_at, ?) WHERE event_id = ?'
    ).run(new Date().toISOString(), eventId)
  }

  recordProbe(probe) {
    const now = new Date().toISOString()
    this.db.prepare(`
      INSERT OR REPLACE INTO probes (probe_id, request_json, result_json, created_at, answered_at)
      VALUES (?, ?, ?, COALESCE((SELECT created_at FROM probes WHERE probe_id = ?), ?), ?)
    `).run(
      probe.probeId, JSON.stringify(probe.request), JSON.stringify(probe.result),
      probe.probeId, now, now,
    )
  }

  probeEntries(assignmentIds) {
    const ids = [...new Set(assignmentIds.filter(x => typeof x === 'string' && x !== ''))]
    if (ids.length === 0) return []
    return ids.map(assignmentId => {
      const rows = this.db.prepare(
        'SELECT * FROM commands WHERE assignment_id = ? ORDER BY received_at, command_id'
      ).all(assignmentId)
      if (rows.length === 0) {
        return { assignmentId, known: false, state: 'UNKNOWN', eventCount: 0 }
      }
      const command = decodeCommand(rows[rows.length - 1])
      const eventCount = this.db.prepare(
        'SELECT COUNT(*) AS count FROM events WHERE assignment_id = ?'
      ).get(assignmentId).count
      let report
      if (command.resultJson) {
        try { report = JSON.parse(command.resultJson) } catch { report = undefined }
      }
      return {
        assignmentId,
        known: true,
        commandId: command.commandId,
        requestId: command.requestId,
        sessionId: command.sessionId ?? null,
        state: command.state,
        executed: command.state !== 'persisted' && command.state !== 'delivered',
        deliveredAt: command.deliveredAt ?? null,
        startedAt: command.startedAt ?? null,
        finishedAt: command.finishedAt ?? null,
        eventCount,
        reportKind: report?.kind,
      }
    })
  }

  commandByAssignment(assignmentId) {
    const row = this.db.prepare(
      'SELECT * FROM commands WHERE assignment_id = ? ORDER BY received_at LIMIT 1'
    ).get(assignmentId)
    return row ? decodeCommand(row) : undefined
  }

  stats() {
    const count = table => this.db.prepare(`SELECT COUNT(*) AS count FROM ${table}`).get().count
    return {
      commands: count('commands'),
      events: count('events'),
      pendingEvents: this.db.prepare(
        'SELECT COUNT(*) AS count FROM events WHERE acked_at IS NULL'
      ).get().count,
      probes: count('probes'),
    }
  }

  /** Sanitized export for evidence (never contains tokens or full prompts). */
  exportForEvidence() {
    const commands = this.db.prepare('SELECT * FROM commands ORDER BY received_at').all()
      .map(row => {
        const command = decodeCommand(row)
        return {
          commandId: command.commandId,
          assignmentId: command.assignmentId,
          requestId: command.requestId,
          messageId: command.messageId,
          leaseId: command.leaseId,
          nodeId: command.nodeId,
          sessionId: command.sessionId,
          projectRoot: command.projectRoot,
          state: command.state,
          receivedAt: command.receivedAt,
          deliveredAt: command.deliveredAt,
          executedAt: command.executedAt,
          startedAt: command.startedAt,
          finishedAt: command.finishedAt,
          envelopeSchema: command.envelope?.schema,
          envelopeKind: command.envelope?.kind,
          envelopeMetadata: command.envelope?.metadata,
          result: command.resultJson ? JSON.parse(command.resultJson) : undefined,
        }
      })
    const events = this.db.prepare('SELECT * FROM events ORDER BY created_at, event_id').all()
      .map(row => ({
        eventId: row.event_id,
        commandId: row.command_id,
        assignmentId: row.assignment_id,
        requestId: row.request_id,
        sessionId: row.session_id,
        nodeId: row.node_id,
        wireType: row.wire_type,
        createdAt: row.created_at,
        sentAt: row.sent_at,
        ackedAt: row.acked_at,
        frame: sanitizeFrame(JSON.parse(row.frame_json)),
      }))
    const probes = this.db.prepare('SELECT * FROM probes ORDER BY created_at').all()
      .map(row => ({
        probeId: row.probe_id,
        createdAt: row.created_at,
        answeredAt: row.answered_at,
        result: row.result_json ? JSON.parse(row.result_json) : undefined,
      }))
    return { stats: this.stats(), commands, events, probes }
  }
}

function decodeCommand(row) {
  return {
    commandId: row.command_id,
    assignmentId: row.assignment_id,
    requestId: row.request_id,
    messageId: row.message_id,
    leaseId: row.lease_id,
    nodeId: row.node_id,
    sessionId: row.session_id,
    projectRoot: row.project_root,
    envelope: JSON.parse(row.envelope_json),
    state: row.state,
    duplicate: row.duplicate === 1,
    receivedAt: row.received_at,
    deliveredAt: row.delivered_at,
    executedAt: row.executed_at,
    startedAt: row.started_at,
    finishedAt: row.finished_at,
    resultJson: row.result_json,
  }
}

function decodeEvent(row) {
  return {
    eventId: row.event_id,
    wireType: row.wire_type,
    frame: JSON.parse(row.frame_json),
    createdAt: row.created_at,
    sentAt: row.sent_at,
    ackedAt: row.acked_at,
  }
}

function sanitizeFrame(frame) {
  if (frame === null || typeof frame !== 'object') return frame
  const copy = { ...frame }
  if (copy.summary && typeof copy.summary === 'string' && copy.summary.length > 300) {
    copy.summary = `${copy.summary.slice(0, 300)}…`
  }
  return copy
}
