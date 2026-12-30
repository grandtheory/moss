// 出站 WSS `/node-gateway` 客户端：hello/心跳/断线重连/帧分派；不开放入站端口。
export class GatewayClient {
  constructor(options) {
    this.portalUrl = options.portalUrl;
    this.helloProvider = options.helloProvider;
    this.onHelloAck = options.onHelloAck || (() => {});
    this.onReject = options.onReject || (() => {});
    this.onFrame = options.onFrame || (() => {});
    this.onEventAck = options.onEventAck || (() => {});
    this.onConnected = options.onConnected || (() => {});
    this.onDisconnected = options.onDisconnected || (() => {});
    this.WebSocketImpl = options.WebSocketImpl || globalThis.WebSocket;
    this.logger = options.logger || (() => {});
    this.minBackoffMs = options.minBackoffMs ?? 500;
    this.maxBackoffMs = options.maxBackoffMs ?? 30_000;
    this.heartbeatIntervalMs = 10_000;
    this.ws = null;
    this.stopped = false;
    this.attempt = 0;
    this.heartbeatTimer = null;
    this.reconnectTimer = null;
    this.heartbeatSeq = 0;
    this.ready = false;
    this.statsProvider = options.statsProvider || (() => ({}));
    this.metadataProvider = options.metadataProvider || (() => ({}));
    this.lastEventSeqProvider = options.lastEventSeqProvider || (() => 0);
  }

  gatewayUrl() {
    const base = this.portalUrl.replace(/\/+$/u, '');
    const wsBase = base.startsWith('https://')
      ? 'wss://' + base.slice('https://'.length)
      : base.startsWith('http://') ? 'ws://' + base.slice('http://'.length) : base;
    return wsBase + '/node-gateway';
  }

  start() {
    this.stopped = false;
    this.connect();
  }

  connect() {
    if (this.stopped) return;
    let ws;
    try {
      ws = new this.WebSocketImpl(this.gatewayUrl());
    } catch (err) {
      this.logger({ type: 'gateway_connect_error', message: err?.message });
      this.scheduleReconnect();
      return;
    }
    this.ws = ws;
    this.ready = false;
    ws.addEventListener('open', () => {
      this.attempt = 0;
      this.sendHello();
    });
    ws.addEventListener('message', (event) => {
      let frame;
      try {
        frame = JSON.parse(typeof event.data === 'string' ? event.data : String(event.data));
      } catch {
        return;
      }
      this.handleFrame(frame);
    });
    ws.addEventListener('close', (event) => {
      if (this.ws !== ws) return;
      this.ws = null;
      this.ready = false;
      this.clearHeartbeat();
      this.onDisconnected({ code: event?.code, reason: event?.reason });
      if (!this.stopped && event?.code !== 4004 && event?.code !== 4002) {
        this.scheduleReconnect();
      }
    });
    ws.addEventListener('error', () => {
      // close 会随后触发重连。
    });
  }

  sendHello() {
    const hello = this.helloProvider();
    this.sendFrame({ type: 'node.hello', ...hello, lastEventSeq: this.lastEventSeqProvider() });
  }

  handleFrame(frame) {
    const type = frame?.type;
    if (type === 'node.hello.ack') {
      this.ready = true;
      this.heartbeatIntervalMs = Number(frame.heartbeatIntervalMs) || 10_000;
      this.startHeartbeat();
      this.pushHeartbeat();
      this.onHelloAck(frame);
      this.onConnected(frame);
      return;
    }
    if (type === 'node.hello.reject') {
      const permanent = new Set([
        'E_PAIRING_INVALID', 'E_TOKEN_INVALID', 'E_NODE_REVOKED',
        'E_VERSION_INCOMPATIBLE', 'E_PROTOCOL_UNSUPPORTED',
        'E_NODE_BINDING_CONFLICT', 'E_HELLO_INVALID',
      ]);
      const transient = !permanent.has(frame?.code);
      if (!transient) {
        this.stopped = true;
      }
      this.clearHeartbeat();
      this.onReject(frame);
      this.closeSocket(4001, 'hello_rejected');
      if (transient) this.scheduleReconnect();
      return;
    }
    if (type === 'node.heartbeat.ack') {
      if (frame.revoked === true) {
        this.stopped = true;
        this.onReject({ code: 'E_NODE_REVOKED', message: '节点已被撤销' });
        this.closeSocket(4002, 'revoked');
      }
      return;
    }
    if (type === 'node.heartbeat') {
      const now = new Date().toISOString();
      this.sendFrame({
        type: 'node.heartbeat.ack',
        serverTime: now,
        revoked: false,
      });
      return;
    }
    if (type === 'event.ack') {
      if (frame.eventId) this.onEventAck(frame.eventId);
      return;
    }
    try {
      this.onFrame(frame);
    } catch (err) {
      this.logger({ type: 'frame_handler_error', message: err?.message });
    }
  }

  pushHeartbeat() {
    this.heartbeatSeq += 1;
    return this.sendFrame({
      ...this.metadataProvider(),
      type: 'node.heartbeat',
      seq: this.heartbeatSeq,
      sentAt: new Date().toISOString(),
      lastEventSeq: this.lastEventSeqProvider(),
      stats: this.statsProvider(),
    });
  }

  startHeartbeat() {
    this.clearHeartbeat();
    this.heartbeatTimer = setInterval(() => {
      this.pushHeartbeat();
    }, this.heartbeatIntervalMs);
    if (typeof this.heartbeatTimer.unref === 'function') this.heartbeatTimer.unref();
  }

  clearHeartbeat() {
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
    this.heartbeatTimer = null;
  }

  sendFrame(frame) {
    if (!this.ws || this.ws.readyState !== 1) return false;
    try {
      this.ws.send(JSON.stringify(frame));
      return true;
    } catch {
      return false;
    }
  }

  isOpen() {
    return Boolean(this.ws && this.ws.readyState === 1 && this.ready);
  }

  scheduleReconnect() {
    if (this.stopped) return;
    this.attempt += 1;
    const base = Math.min(this.maxBackoffMs, this.minBackoffMs * 2 ** (this.attempt - 1));
    const jitter = Math.floor(Math.random() * Math.max(1, Math.min(1000, base * 0.2)));
    const delay = Math.min(this.maxBackoffMs, base + jitter);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      this.connect();
    }, delay);
    if (typeof this.reconnectTimer.unref === 'function') this.reconnectTimer.unref();
  }

  closeSocket(code = 1000, reason = '') {
    const ws = this.ws;
    this.ws = null;
    if (!ws) return;
    try { ws.close(code, reason); } catch { /* ignore */ }
  }

  stop() {
    this.stopped = true;
    this.clearHeartbeat();
    if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
    this.reconnectTimer = null;
    this.closeSocket(1000, 'shutdown');
  }
}
