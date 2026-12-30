// Node Agent 主装配：账本、回环 Bridge、只读文件 RPC、stock DSH RPC、DSH Host 与 Gateway 客户端。
import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { randomUUID } from 'node:crypto';
import { Ledger } from './ledger.mjs';
import { createBridgeServer } from './bridge-server.mjs';
import { createFileRpc } from './file-rpc.mjs';
import { createDshRpc } from './dsh-rpc.mjs';
import { DshHost } from './dsh-host.mjs';
import { GatewayClient } from './gateway-client.mjs';
import {
  prepareProjectDir, validateProjectDir, validateRelative, ProjectDirError,
} from './project-dirs.mjs';
import { loadCredentials, saveCredentials } from './credentials.mjs';

export const AGENT_VERSION = '0.1.0';
export const DEFAULT_DSH_VERSION = '0.2.3-alpha.3';
const NODE_PROTOCOL = 'moss.node.v1';
const TERMINAL_KINDS = new Set(['ready', 'blocked', 'failed', 'dropped']);

function truncateCodePoints(value, max) {
  const text = value == null ? '' : String(value);
  const cps = [...text];
  if (cps.length <= max) return text;
  return cps.slice(0, max - 1).join('') + '…';
}

function requestedSessionId(request) {
  if (!request || typeof request !== 'object') return null;
  if (request.sessionId != null) return String(request.sessionId);
  const address = request.address;
  if (address && typeof address === 'object' && address.sessionId != null) {
    return String(address.sessionId);
  }
  return null;
}

export class NodeAgent {
  constructor(options = {}) {
    this.options = options;
    this.runtimeDir = options.runtimeDir;
    this.config = options.config;
    this.credentials = options.credentials || null;
    this.portalUrl = options.portalUrl || this.config.portalUrl || this.credentials?.portalUrl;
    this.pairingCode = options.pairingCode || null;
    this.nodeName = options.nodeName || options.config.nodeName || 'Moss 本地节点';
    this.agentVersion = options.agentVersion || AGENT_VERSION;
    this.dshVersion = options.dshVersion || this.config.dshVersion || DEFAULT_DSH_VERSION;
    this.dshVersionExplicit = Boolean(options.dshVersion || this.config.dshVersion);
    this.logger = options.logger || (() => {});
    this.WebSocketImpl = options.WebSocketImpl;
    this.spawnImpl = options.spawnImpl;
    this.startDshProcess = options.startDshProcess !== false;
    this.ledger = options.ledger || new Ledger(path.join(this.runtimeDir, 'ledger.sqlite'));
    this.bridgeToken = options.bridgeToken || crypto.randomBytes(32).toString('hex');
    this.bridge = options.bridge || createBridgeServer({ token: this.bridgeToken, logger: this.logger });
    this.ensureCalls = new Map();
    this.sendImpl = null;
    this.dshHost = options.dshHost || null;
    this.dshRpc = options.dshRpc || null;
    this.connected = false;
    this.dshVersionValue = this.dshVersion;
    this.nodeId = this.credentials?.nodeId || null;
  }

  /** 解析会话项目目录；旧会话账本缺 sessionDir 时用 Portal 已授权的 projectDir 自愈并落账。 */
  resolveSessionDir(sessionId, projectDir) {
    if (typeof sessionId !== 'string' || sessionId === '') return null;
    const mapped = this.ledger.getMeta(`sessionDir:${sessionId}`);
    if (mapped) {
      if (projectDir && String(projectDir) !== mapped) return null;
      return mapped;
    }
    if (typeof projectDir !== 'string' || projectDir === '') return null;
    const check = validateRelative(projectDir);
    if (!check.valid) return null;
    if (typeof this.ledger.setMeta === 'function') {
      try { this.ledger.setMeta(`sessionDir:${sessionId}`, check.normalized); } catch { /* ignore */ }
    }
    return check.normalized;
  }

  async start() {
    const runDir = path.join(this.runtimeDir, 'run');
    await fsp.mkdir(runDir, { recursive: true, mode: 0o700 });
    await fsp.writeFile(path.join(runDir, 'bridge.token'), this.bridgeToken, { mode: 0o600 });
    await fsp.chmod(path.join(runDir, 'bridge.token'), 0o600);
    await this.bridge.start();
    this.bridge.onEvent((event) => this.handleBridgeEvent(event));
    this.bridge.onDelivered((commandId) => {
      try { this.ledger.markDelivered(commandId); } catch { /* ignore */ }
    });
    this.fileRpc = createFileRpc({
      getContext: (sessionId, projectDir) => {
        const sessionDir = this.resolveSessionDir(sessionId, projectDir);
        return sessionDir ? { mossHome: this.config.mossHome, projectDir: sessionDir } : null;
      },
      send: (frame) => this.send(frame),
      logger: this.logger,
    });
    if (this.startDshProcess && !this.options?.skipDsh && !this.dshHost) {
      this.dshHost = new DshHost({
        config: this.config,
        runtimeDir: this.runtimeDir,
        profile: this.config.profile || 'moss-node',
        bridgeUrl: this.bridge.url,
        bridgeToken: this.bridgeToken,
        logger: this.logger,
        spawnImpl: this.spawnImpl,
        onVersion: (version) => {
          if (typeof version === 'string' && version !== '') {
            this.dshVersionValue = version;
          } else if (!this.dshVersionExplicit) {
            // 无法探测真实 DSH 版本时 fail closed，不冒充兼容版本。
            this.dshVersionValue = '0.0.0';
          }
        },
        onReady: () => { try { this.gateway?.pushHeartbeat?.(); } catch { /* ignore */ } },
        onDown: () => {
          try { this.dshRpc?.onHostDown(); } catch { /* ignore */ }
          try { this.gateway?.pushHeartbeat?.(); } catch { /* ignore */ }
        },
      });
      await this.dshHost.start();
    }
    if (!this.dshRpc) {
      this.dshRpc = createDshRpc({
        getHost: () => this.dshHost || this.options.fakeDshHost || null,
        send: (frame) => this.send(frame),
        logger: this.logger,
      });
    }
    this.gateway = new GatewayClient({
      portalUrl: this.portalUrl,
      helloProvider: () => this.helloFrame(),
      onHelloAck: (frame) => this.onHelloAck(frame),
      onReject: (frame) => {
        this.logger({ type: 'node_rejected', code: frame.code });
        this.lastReject = frame;
      },
      onFrame: (frame) => this.handleFrame(frame),
      onEventAck: (eventId) => this.ledger.ackEvent(eventId),
      onConnected: () => this.onConnected(),
      onDisconnected: () => { this.connected = false; },
      WebSocketImpl: this.WebSocketImpl,
      logger: this.logger,
      statsProvider: () => ({
        hostReady: this.hostReady(),
        ledger: this.ledger.stats(),
        bufferedAmount: 0,
      }),
      metadataProvider: () => ({
        agentVersion: this.agentVersion,
        dshVersion: this.dshVersionValue,
        mossHome: this.config.mossHome,
        capabilities: { maxSlots: 1 },
      }),
      lastEventSeqProvider: () => this.ledger.lastEventSeq(),
    });
    this.gateway.start();
    return this;
  }

  hostReady() {
    if (!this.startDshProcess || this.options?.skipDsh) return true;
    return Boolean(this.dshHost && this.dshHost.hostReady && this.bridge.isPluginReady());
  }

  async stop() {
    try { this.gateway?.stop(); } catch { /* ignore */ }
    try { this.dshRpc?.stop(); } catch { /* ignore */ }
    try { this.fileRpc?.stop?.(); } catch { /* ignore */ }
    try { await this.bridge.stop(); } catch { /* ignore */ }
    try { await this.dshHost?.stop(); } catch { /* ignore */ }
    try { this.ledger.close(); } catch { /* ignore */ }
  }

  helloFrame() {
    const base = {
      protocol: NODE_PROTOCOL,
      nodeName: this.nodeName,
      agentVersion: this.agentVersion,
      dshVersion: this.dshVersionValue,
      os: process.platform,
      mossHome: this.config.mossHome,
      capabilities: { maxSlots: 1 },
      hostReady: this.hostReady(),
    };
    if (this.pairingCode) {
      return { ...base, pairingCode: this.pairingCode };
    }
    if (this.credentials?.nodeId && this.credentials?.nodeToken) {
      return {
        ...base,
        nodeId: this.credentials.nodeId,
        nodeToken: this.credentials.nodeToken,
      };
    }
    return base;
  }

  async onHelloAck(frame) {
    if (frame.minDshVersion) this.minDshVersion = frame.minDshVersion;
    if (frame.nodeId && frame.nodeToken) {
      this.credentials = {
        nodeId: frame.nodeId,
        nodeToken: frame.nodeToken,
        portalUrl: this.portalUrl,
        pairedAt: new Date().toISOString(),
      };
      await saveCredentials(this.runtimeDir, this.credentials);
      this.pairingCode = null;
      this.logger({ type: 'node_paired', nodeId: frame.nodeId });
    } else if (this.credentials && frame.nodeId && !this.credentials.nodeId) {
      this.credentials.nodeId = frame.nodeId;
    }
    this.nodeId = frame.nodeId || this.credentials?.nodeId;
    this.logger({ type: 'node_connected', nodeId: this.nodeId, reconnected: frame.reconnected });
  }

  onConnected() {
    this.connected = true;
    this.flushOutbox();
    if (this.bridge && this.hostReady()) {
      void this.bridge.submitCommand({
        commandId: `snapshot_${randomUUID()}`,
        type: 'session.snapshot',
        payload: {},
      }, { waitResult: false }).catch(() => {});
    }
  }

  flushOutbox() {
    if (!this.gateway?.isOpen()) return;
    for (const frame of this.ledger.pendingEvents(100_000)) {
      if (this.gateway.sendFrame(frame)) {
        this.ledger.markEventSent(frame.eventId);
      }
    }
  }

  send(frame) {
    if (this.gateway?.sendFrame(frame)) return true;
    if (this.sendImpl) return this.sendImpl(frame);
    return false;
  }

  emitEvent(frame) {
    const eventId = frame.eventId || `evt_node_${randomUUID()}`;
    const withId = { ...frame, eventId };
    this.ledger.addEvent(withId);
    this.ledger.bumpEventSeq();
    if (this.gateway?.isOpen() && this.gateway.sendFrame(withId)) {
      this.ledger.markEventSent(eventId);
    }
    return eventId;
  }

  async handleBridgeEvent(event) {
    if (!event || typeof event !== 'object') return;
    const type = event.type;
    const command = event.commandId ? this.ledger.command(event.commandId) : null;
    const assignmentId = event.assignmentId || command?.assignmentId;
    const requestId = event.requestId || command?.requestId;
    const messageId = event.messageId || command?.messageId;
    const sessionId = event.sessionId || command?.sessionId;
    const nodeId = this.nodeId || this.credentials?.nodeId;
    if (type === 'session.meta') {
      if (typeof sessionId !== 'string' || sessionId === '') return;
      const frame = { type: 'session.meta', nodeId, sessionId };
      if (typeof event.title === 'string') frame.title = event.title;
      if (typeof event.running === 'boolean') frame.running = event.running;
      if (typeof event.pendingInteraction === 'boolean') {
        frame.pendingInteraction = event.pendingInteraction;
      }
      if (typeof event.lastActiveAt === 'string') frame.lastActiveAt = event.lastActiveAt;
      this.emitEvent(frame);
      return;
    }
    if (type === 'session.turn') {
      if (typeof sessionId !== 'string' || sessionId === '') return;
      const frame = {
        type: 'session.turn',
        nodeId,
        sessionId,
        phase: event.phase === 'end' ? 'end' : 'start',
        turn: event.turn ?? 1,
        seq: event.seq ?? 0,
        time: event.time || new Date().toISOString(),
      };
      if (typeof event.reasonKind === 'string') frame.reasonKind = event.reasonKind;
      if (typeof event.errorCode === 'string') frame.errorCode = event.errorCode;
      if (typeof event.errorMessage === 'string') {
        frame.errorMessage = truncateCodePoints(event.errorMessage, 1000);
      }
      if (typeof event.summary === 'string') {
        frame.summary = truncateCodePoints(event.summary, 4000);
      }
      this.emitEvent(frame);
      return;
    }
    if (type === 'turn/start' || type === 'assignment.started') {
      if (command) this.ledger.markStarted(command.commandId);
      this.emitEvent({
        type: 'assignment.started',
        commandId: event.commandId,
        assignmentId,
        requestId,
        messageId,
        nodeId,
        sessionId,
        turn: event.turn ?? 1,
      });
      this.emitEvent({
        type: 'turn.event',
        commandId: event.commandId,
        assignmentId,
        requestId,
        messageId,
        nodeId,
        sessionId,
        event: {
          type: 'turn/start',
          turn: event.turn ?? 1,
          seq: event.seq ?? 0,
          time: event.time || new Date().toISOString(),
        },
      });
      return;
    }
    if (type === 'turn/end' || type === 'assignment.report' || type === 'assignment.failed') {
      const reasonKind = event.reasonKind || (type === 'assignment.failed' ? 'failed' : 'completed');
      let kind = event.kind;
      if (!kind) {
        if (reasonKind === 'completed') kind = 'ready';
        else if (reasonKind === 'aborted' || reasonKind === 'user') kind = 'dropped';
        else kind = 'failed';
      }
      if (type !== 'assignment.failed') {
        this.emitEvent({
          type: 'turn.event',
          commandId: event.commandId,
          assignmentId,
          requestId,
          messageId,
          nodeId,
          sessionId,
          event: {
            type: 'turn/end',
            turn: event.turn ?? 1,
            seq: event.seq ?? 0,
            time: event.time || new Date().toISOString(),
            reasonKind,
          },
        });
      }
      const reportTurn = event.turn ?? 1;
      const reportEventId = `evt_report_${sessionId}_${reportTurn}`;
      const refs = Array.isArray(event.artifactRefs)
        ? event.artifactRefs.filter((ref) => typeof ref === 'string' && validateRelative(ref).valid)
        : [];
      this.emitEvent({
        type: 'assignment.report',
        commandId: event.commandId,
        assignmentId,
        requestId,
        nodeId,
        sessionId,
        turn: reportTurn,
        reportMessageId: `msg_report_${sessionId}_${reportTurn}`,
        kind,
        summary: truncateCodePoints(event.summary || '', 2000),
        artifactRefs: refs,
        reasonKind,
        eventId: reportEventId,
      });
      if (command) {
        this.ledger.markFinished(command.commandId, kind === 'failed' ? 'FAILED' : 'REPORTED');
      }
    }
  }

  async handleFrame(frame) {
    switch (frame.type) {
      case 'assignment.dispatch':
        await this.handleDispatch(frame);
        return;
      case 'session.ensure':
        await this.handleSessionEnsure(frame);
        return;
      case 'session.rename':
        await this.handleSessionRename(frame);
        return;
      case 'project.validate':
        await this.handleProjectValidate(frame);
        return;
      case 'project.prepare':
        await this.handleProjectPrepare(frame);
        return;
      case 'file.list':
      case 'file.download.open':
      case 'file.download.cancel':
      case 'local.file.rpc':
      case 'local.file.readBytes.open':
      case 'local.file.cancel':
        await this.fileRpc.handle(frame);
        return;
      case 'local.session.rpc':
        await this.handleLocalSessionRpc(frame);
        return;
      case 'local.session.stream.open':
        await this.dshRpc.openStream(frame.streamId, frame.method, frame.params?.request ?? null);
        return;
      case 'local.session.stream.cancel':
        this.dshRpc.cancelStream(frame.streamId);
        return;
      case 'probe': {
        this.ledger.recordProbe(frame.probeId, frame);
        const result = this.ledger.buildProbeResult(frame, this.nodeId);
        this.ledger.recordProbeResult(frame.probeId, result);
        this.send(result);
        return;
      }
      default:
        this.logger({ type: 'node_frame_rejected', frameType: typeof frame.type === 'string' ? frame.type : 'unknown' });
    }
  }

  async handleLocalSessionRpc(frame) {
    const requestId = frame.requestId;
    const method = typeof frame.method === 'string' ? frame.method : '';
    const sessionId = typeof frame.sessionId === 'string' ? frame.sessionId : '';
    const params = frame.params && typeof frame.params === 'object' ? frame.params : {};
    const request = params.request && typeof params.request === 'object' ? params.request : null;
    const fail = (code, message) => this.send({
      type: 'local.session.rpc.result',
      requestId,
      result: { ok: false, error: { code, message, details: {} } },
    });
    if (!this.resolveSessionDir(sessionId, typeof frame.projectDir === 'string' ? frame.projectDir : null)) {
      fail('local-session/not-found', '这个会话不可用，可能已被归档或无权访问。');
      return;
    }
    if (method !== 'modelCatalog') {
      if (!request || requestedSessionId(request) !== sessionId) {
        fail('local-session/invalid-request', '会话标识不一致');
        return;
      }
    }
    if (method === 'prompt') {
      const parts = request.content;
      if (!Array.isArray(parts) || parts.some((part) => !part || part.type !== 'text' || typeof part.text !== 'string')) {
        fail('local-session/unsupported', '本地会话只支持文本消息');
        return;
      }
    }
    if (!this.hostReady() && !this.options.fakeDshHost) {
      fail('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
      return;
    }
    const result = await this.dshRpc.unary(method, request, method === 'wait' ? 45_000 : 20_000);
    this.send({ type: 'local.session.rpc.result', requestId, result });
  }

  rejectDispatch(frame, code, message) {
    this.send({
      type: 'assignment.rejected',
      commandId: frame.commandId,
      assignmentId: frame.assignmentId,
      nodeId: this.nodeId,
      code,
      message,
    });
  }

  async handleDispatch(frame) {
    if (frame.protocol !== NODE_PROTOCOL) {
      this.rejectDispatch(frame, 'E_COMMAND_INVALID', '协议版本不匹配');
      return;
    }
    const existing = frame.commandId ? this.ledger.command(frame.commandId) : null;
    if (existing) {
      this.send({
        type: 'assignment.accepted',
        commandId: existing.commandId,
        assignmentId: existing.assignmentId,
        requestId: existing.requestId,
        messageId: existing.messageId,
        nodeId: this.nodeId,
        duplicate: true,
        persistedAt: existing.persistedAt,
      });
      return;
    }
    if (!this.nodeId || frame.nodeId !== this.nodeId) {
      this.rejectDispatch(frame, 'E_NODE_ID_MISMATCH', '节点标识不一致');
      return;
    }
    if (!frame.commandId || !frame.assignmentId || !frame.requestId || !frame.messageId) {
      this.rejectDispatch(frame, 'E_COMMAND_INVALID', '缺少命令标识');
      return;
    }
    const envelope = frame.envelope;
    if (!envelope || envelope.schema !== 'moss.agent.v1' || envelope.kind !== 'ASSIGNMENT'
        || !Array.isArray(envelope.parts)
        || !envelope.parts.some((part) => part && part.type === 'text'
          && typeof part.text === 'string' && part.text.trim() !== '')) {
      this.rejectDispatch(frame, 'E_ENVELOPE_INVALID', 'Envelope 不合法');
      return;
    }
    const meta = envelope.metadata || {};
    if (meta.assignmentId !== frame.assignmentId || meta.requestId !== frame.requestId
        || meta.messageId !== frame.messageId || meta.nodeId !== frame.nodeId) {
      this.rejectDispatch(frame, 'E_ENVELOPE_INVALID', 'Envelope 标识与命令不一致');
      return;
    }
    const dirCheck = validateRelative(frame.projectDir);
    if (!dirCheck.valid) {
      this.rejectDispatch(frame, dirCheck.code, '项目目录不合法');
      return;
    }
    if (!frame.sessionId) {
      this.rejectDispatch(frame, 'E_COMMAND_INVALID', '缺少 sessionId');
      return;
    }
    if (!this.hostReady()) {
      this.rejectDispatch(frame, 'E_NODE_HOST_NOT_READY', '本地 Host 尚未就绪');
      return;
    }
    if (frame.createSession === false && !this.hasSession(frame.sessionId)) {
      this.rejectDispatch(frame, 'E_SESSION_NOT_FOUND', '本地会话不存在');
      return;
    }
    try {
      const prepared = await prepareProjectDir({
        mossHome: this.config.mossHome,
        projectName: frame.projectTitle || '',
        requestedDir: dirCheck.normalized,
        auto: false,
      });
      frame.projectDir = prepared.projectDir;
    } catch (err) {
      if (err instanceof ProjectDirError) {
        this.rejectDispatch(frame, err.code, err.message);
      } else {
        this.rejectDispatch(frame, 'E_PROJECT_DIR_CREATE_FAILED', '项目目录创建失败');
      }
      return;
    }
    const persisted = this.ledger.insertCommand(frame);
    if (persisted.duplicate) {
      const stored = this.ledger.command(frame.commandId);
      this.send({
        type: 'assignment.accepted',
        commandId: stored.commandId,
        assignmentId: stored.assignmentId,
        requestId: stored.requestId,
        messageId: stored.messageId,
        nodeId: this.nodeId,
        duplicate: true,
        persistedAt: stored.persistedAt,
      });
      return;
    }
    this.send({
      type: 'assignment.accepted',
      commandId: frame.commandId,
      assignmentId: frame.assignmentId,
      requestId: frame.requestId,
      messageId: frame.messageId,
      nodeId: this.nodeId,
      duplicate: false,
      persistedAt: persisted.persistedAt,
    });
    if (frame.sessionId) {
      this.ledger.setMeta(`session:${frame.sessionId}`, '1');
      this.ledger.setMeta(`sessionDir:${frame.sessionId}`, frame.projectDir);
    }
    try {
      await this.bridge.submitCommand({
        commandId: frame.commandId,
        type: 'assignment.dispatch',
        payload: frame,
      }, { waitResult: false });
    } catch (err) {
      this.logger({ type: 'bridge_dispatch_error', message: err?.message });
    }
  }

  hasSession(sessionId) {
    return this.ledger.getMeta(`session:${sessionId}`) === '1';
  }

  async handleSessionEnsure(frame) {
    const requestId = frame.requestId;
    try {
      const dirCheck = validateRelative(frame.projectDir);
      if (!dirCheck.valid) {
        this.send({
          type: 'session.ensure.result', requestId, ok: false,
          errorCode: dirCheck.code, code: dirCheck.code, message: '项目目录不合法',
        });
        return;
      }
      if (!this.hostReady()) {
        this.send({
          type: 'session.ensure.result', requestId, ok: false,
          errorCode: 'E_NODE_HOST_NOT_READY', code: 'E_NODE_HOST_NOT_READY',
          message: '本地 Host 尚未就绪',
        });
        return;
      }
      const prepared = await prepareProjectDir({
        mossHome: this.config.mossHome,
        projectName: frame.projectTitle || '',
        requestedDir: dirCheck.normalized,
        auto: false,
      });
      const commandId = `ensure_${requestId}`;
      const result = await this.bridge.submitCommand({
        commandId,
        type: 'session.ensure',
        payload: { ...frame, projectDir: prepared.projectDir },
      }, { timeoutMs: 30_000, waitResult: true });
      if (result && result.ok) {
        const sessionId = result.sessionId || frame.sessionId;
        this.ledger.setMeta(`session:${sessionId}`, '1');
        this.ledger.setMeta(`sessionDir:${sessionId}`, prepared.projectDir);
        this.send({
          type: 'session.ensure.result',
          requestId,
          ok: true,
          sessionId,
          created: Boolean(result.created),
          projectDir: prepared.projectDir,
        });
      } else {
        const code = result?.code || result?.errorCode || 'E_SESSION_CREATE_FAILED';
        this.send({
          type: 'session.ensure.result', requestId, ok: false,
          errorCode: code, code, message: result?.message || '本地会话创建失败',
        });
      }
    } catch (err) {
      const code = err?.code === 'E_BRIDGE_TIMEOUT' ? 'E_SESSION_CREATE_FAILED'
        : (err instanceof ProjectDirError ? err.code : 'E_SESSION_CREATE_FAILED');
      this.send({
        type: 'session.ensure.result', requestId, ok: false,
        errorCode: code, code, message: err?.message || '本地会话创建失败',
      });
    }
  }

  async handleSessionRename(frame) {
    const requestId = frame.requestId;
    const sessionId = typeof frame.sessionId === 'string' ? frame.sessionId : '';
    const title = typeof frame.title === 'string' ? frame.title.trim() : '';
    if (sessionId === '' || title === '') {
      this.send({
        type: 'session.rename.result',
        requestId,
        ok: false,
        errorCode: 'E_SESSION_TITLE_INVALID',
        code: 'E_SESSION_TITLE_INVALID',
        message: '会话标题不能为空',
      });
      return;
    }
    try {
      if (!this.hostReady()) {
        this.send({
          type: 'session.rename.result',
          requestId,
          ok: false,
          errorCode: 'E_NODE_HOST_NOT_READY',
          code: 'E_NODE_HOST_NOT_READY',
          message: '本地 Host 尚未就绪',
        });
        return;
      }
      const result = await this.bridge.submitCommand({
        commandId: `rename_${requestId}`,
        type: 'session.rename',
        payload: { sessionId, title },
      }, { timeoutMs: 15_000, waitResult: true });
      if (result && result.ok) {
        this.send({
          type: 'session.rename.result',
          requestId,
          ok: true,
          title: typeof result.title === 'string' && result.title !== '' ? result.title : title,
        });
      } else {
        const code = result?.code || result?.errorCode || 'E_SESSION_RENAME_FAILED';
        this.send({
          type: 'session.rename.result',
          requestId,
          ok: false,
          errorCode: code,
          code,
          message: result?.message || '会话重命名失败',
        });
      }
    } catch (err) {
      const code = err?.code === 'E_BRIDGE_TIMEOUT'
        ? 'E_SESSION_RENAME_TIMEOUT' : 'E_SESSION_RENAME_FAILED';
      this.send({
        type: 'session.rename.result',
        requestId,
        ok: false,
        errorCode: code,
        code,
        message: err?.message || '会话重命名失败',
      });
    }
  }

  async handleProjectValidate(frame) {
    const result = await validateProjectDir({
      mossHome: this.config.mossHome,
      projectName: frame.projectName,
      requestedDir: frame.projectDir,
      auto: frame.auto !== false,
    });
    this.send({
      type: 'project.validate.result',
      requestId: frame.requestId,
      ok: Boolean(result.ok),
      ...(result.normalizedDir ? { normalizedDir: result.normalizedDir } : {}),
      ...(result.predictedDir ? { predictedDir: result.predictedDir } : {}),
      ...(result.ok ? {} : { errorCode: result.errorCode, code: result.errorCode, message: result.message }),
    });
  }

  async handleProjectPrepare(frame) {
    try {
      const projectKey = frame.projectId ? `projectDir:${frame.projectId}` : null
      const mappedDir = projectKey ? this.ledger.getMeta(projectKey) : null
      const prepared = await prepareProjectDir({
        mossHome: this.config.mossHome,
        projectName: frame.projectName,
        requestedDir: mappedDir || frame.projectDir,
        auto: !mappedDir && frame.auto !== false,
      });
      if (projectKey) this.ledger.setMeta(projectKey, prepared.projectDir)
      this.send({
        type: 'project.prepare.result',
        requestId: frame.requestId,
        ok: true,
        projectDir: prepared.projectDir,
        created: prepared.created && !mappedDir,
      });
    } catch (err) {
      const code = err instanceof ProjectDirError ? err.code : 'E_PROJECT_DIR_CREATE_FAILED';
      this.send({
        type: 'project.prepare.result',
        requestId: frame.requestId,
        ok: false,
        errorCode: code,
        code,
        message: err?.message || '项目目录创建失败',
      });
    }
  }
}

export async function openNodeAgent(options) {
  if (options.startDshProcess !== false && !options.credentials) {
    options.credentials = await loadCredentials(options.runtimeDir);
  }
  const agent = new NodeAgent(options);
  await agent.start();
  return agent;
}
