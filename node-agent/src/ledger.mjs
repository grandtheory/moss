// Node 本地交付账本与 outbox：assignment 先落账再 accepted；事件收到 event.ack 才 ack。
import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';

export class Ledger {
  constructor(dbPath) {
    this.dbPath = dbPath;
    fs.mkdirSync(path.dirname(dbPath), { recursive: true, mode: 0o700 });
    const existed = fs.existsSync(dbPath);
    this.db = new DatabaseSync(dbPath);
    if (!existed) {
      try { fs.chmodSync(dbPath, 0o600); } catch { /* ignore */ }
    }
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      CREATE TABLE IF NOT EXISTS commands (
        command_id TEXT PRIMARY KEY,
        assignment_id TEXT NOT NULL,
        request_id TEXT,
        message_id TEXT,
        session_id TEXT,
        frame_json TEXT NOT NULL,
        state TEXT NOT NULL,
        persisted_at TEXT NOT NULL,
        delivered_at TEXT,
        started_at TEXT,
        finished_at TEXT,
        error_code TEXT,
        UNIQUE(assignment_id, command_id)
      );
      CREATE TABLE IF NOT EXISTS events (
        event_id TEXT PRIMARY KEY,
        frame_json TEXT NOT NULL,
        created_at TEXT NOT NULL,
        sent_at TEXT,
        acked_at TEXT
      );
      CREATE TABLE IF NOT EXISTS probes (
        probe_id TEXT PRIMARY KEY,
        frame_json TEXT NOT NULL,
        result_json TEXT,
        created_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT);
    `);
  }

  close() {
    try { this.db.close(); } catch { /* ignore */ }
  }

  insertCommand(frame) {
    const now = new Date().toISOString();
    const commandId = frame.commandId;
    const frameJson = JSON.stringify(frame);
    const result = this.db.prepare(`
      INSERT OR IGNORE INTO commands
        (command_id, assignment_id, request_id, message_id, session_id, frame_json, state, persisted_at)
      VALUES (?, ?, ?, ?, ?, ?, 'PERSISTED', ?)
    `).run(
      commandId,
      frame.assignmentId,
      frame.requestId ?? null,
      frame.messageId ?? null,
      frame.sessionId ?? null,
      frameJson,
      now,
    );
    const duplicate = result.changes === 0;
    return { duplicate, commandId, persistedAt: now, frame };
  }

  command(commandId) {
    const row = this.db.prepare('SELECT * FROM commands WHERE command_id = ?').get(commandId);
    return row ? rowToCommand(row) : null;
  }

  commandByAssignment(assignmentId) {
    const row = this.db.prepare(
      'SELECT * FROM commands WHERE assignment_id = ? ORDER BY persisted_at DESC LIMIT 1',
    ).get(assignmentId);
    return row ? rowToCommand(row) : null;
  }

  markDelivered(commandId, at = new Date().toISOString()) {
    this.db.prepare(
      "UPDATE commands SET state = CASE WHEN state = 'PERSISTED' THEN 'DELIVERED' ELSE state END, delivered_at = COALESCE(delivered_at, ?) WHERE command_id = ?",
    ).run(at, commandId);
  }

  markStarted(commandId, at = new Date().toISOString()) {
    this.db.prepare(
      "UPDATE commands SET state = 'STARTED', started_at = COALESCE(started_at, ?) WHERE command_id = ?",
    ).run(at, commandId);
  }

  markFinished(commandId, state, errorCode = null, at = new Date().toISOString()) {
    this.db.prepare(
      'UPDATE commands SET state = ?, finished_at = ?, error_code = ? WHERE command_id = ?',
    ).run(state, at, errorCode, commandId);
  }

  addEvent(frame) {
    const now = new Date().toISOString();
    const eventId = frame.eventId;
    if (!eventId) throw new Error('eventId required');
    const result = this.db.prepare(`
      INSERT OR IGNORE INTO events (event_id, frame_json, created_at) VALUES (?, ?, ?)
    `).run(eventId, JSON.stringify(frame), now);
    return { duplicate: result.changes === 0, eventId, createdAt: now, frame };
  }

  pendingEvents(limit = 100) {
    const rows = this.db.prepare(
      'SELECT * FROM events WHERE acked_at IS NULL ORDER BY created_at ASC, rowid ASC LIMIT ?',
    ).all(limit);
    return rows.map((row) => JSON.parse(row.frame_json));
  }

  markEventSent(eventId, at = new Date().toISOString()) {
    this.db.prepare('UPDATE events SET sent_at = COALESCE(sent_at, ?) WHERE event_id = ?')
      .run(at, eventId);
  }

  ackEvent(eventId, at = new Date().toISOString()) {
    this.db.prepare('UPDATE events SET acked_at = COALESCE(acked_at, ?) WHERE event_id = ?')
      .run(at, eventId);
  }

  recordProbe(probeId, frame) {
    const now = new Date().toISOString();
    this.db.prepare(`
      INSERT INTO probes (probe_id, frame_json, created_at) VALUES (?, ?, ?)
      ON CONFLICT(probe_id) DO UPDATE SET frame_json = excluded.frame_json
    `).run(probeId, JSON.stringify(frame), now);
  }

  recordProbeResult(probeId, result) {
    this.db.prepare('UPDATE probes SET result_json = ? WHERE probe_id = ?')
      .run(JSON.stringify(result), probeId);
  }

  buildProbeResult(frame, nodeId) {
    const entries = [];
    const assignments = Array.isArray(frame.assignments) ? frame.assignments : [];
    for (const item of assignments) {
      const command = this.commandByAssignment(item.assignmentId);
      if (!command) {
        entries.push({
          assignmentId: item.assignmentId,
          known: false,
          state: 'UNKNOWN',
          executed: false,
          eventCount: 0,
        });
        continue;
      }
      const events = this.db.prepare(
        'SELECT * FROM events WHERE json_extract(frame_json, \'$.assignmentId\') = ?',
      ).all(item.assignmentId);
      let reportKind = null;
      for (const row of events) {
        const event = JSON.parse(row.frame_json);
        if (event.type === 'assignment.report' && event.kind) reportKind = event.kind;
      }
      const executed = Boolean(command.startedAt || command.deliveredAt || reportKind);
      entries.push({
        assignmentId: item.assignmentId,
        known: true,
        commandId: command.commandId,
        requestId: command.requestId,
        sessionId: command.sessionId,
        state: command.state,
        executed,
        deliveredAt: command.deliveredAt,
        startedAt: command.startedAt,
        finishedAt: command.finishedAt,
        eventCount: events.length,
        ...(reportKind ? { reportKind } : {}),
      });
    }
    return {
      type: 'probe.result',
      probeId: frame.probeId,
      nodeId,
      entries,
    };
  }

  stats() {
    const commands = this.db.prepare('SELECT COUNT(*) AS n FROM commands').get().n;
    const pendingEvents = this.db.prepare(
      'SELECT COUNT(*) AS n FROM events WHERE acked_at IS NULL',
    ).get().n;
    return { commands, pendingEvents };
  }

  getMeta(key) {
    const row = this.db.prepare('SELECT value FROM meta WHERE key = ?').get(key);
    return row ? row.value : null;
  }

  setMeta(key, value) {
    this.db.prepare(`
      INSERT INTO meta (key, value) VALUES (?, ?)
      ON CONFLICT(key) DO UPDATE SET value = excluded.value
    `).run(key, String(value));
  }

  lastEventSeq() {
    const row = this.db.prepare('SELECT value FROM meta WHERE key = ?').get('last_event_seq');
    return row ? Number(row.value) : 0;
  }

  bumpEventSeq() {
    const next = this.lastEventSeq() + 1;
    this.db.prepare(`
      INSERT INTO meta (key, value) VALUES ('last_event_seq', ?)
      ON CONFLICT(key) DO UPDATE SET value = excluded.value
    `).run(String(next));
    return next;
  }
}

function rowToCommand(row) {
  return {
    commandId: row.command_id,
    assignmentId: row.assignment_id,
    requestId: row.request_id,
    messageId: row.message_id,
    sessionId: row.session_id,
    frame: JSON.parse(row.frame_json),
    state: row.state,
    persistedAt: row.persisted_at,
    deliveredAt: row.delivered_at,
    startedAt: row.started_at,
    finishedAt: row.finished_at,
    errorCode: row.error_code,
  };
}
