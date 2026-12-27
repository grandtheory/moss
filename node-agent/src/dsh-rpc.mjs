// 本地 stock DSH 的受控 RPC：单条持久 /api/remote.mux + /connect API peer Cookie。
import crypto from 'node:crypto';
import http from 'node:http';

const MAX_WS_MESSAGE_BYTES = 4 * 1024 * 1024;
const STREAM_METHODS = new Set(['follow', 'observeEvent', 'observeProjections', 'observeState']);
const UNARY_METHODS = new Set([
  'prompt', 'cancel', 'rename', 'page', 'events', 'state', 'wait',
  'projections', 'updateQueue', 'selectModel', 'modelCatalog',
]);

function remoteError(code, message, details = {}) {
  return { ok: false, error: { code, message: String(message || code), details } };
}

function normalizeResult(result) {
  if (result && result.ok === true) return { ok: true, value: result.value };
  if (result && result.ok === false) {
    const err = result.error && typeof result.error === 'object' ? result.error : {};
    return {
      ok: false,
      error: {
        code: typeof err.code === 'string' ? err.code : 'local-dsh/error',
        message: typeof err.message === 'string' ? err.message : '本地服务返回失败',
        details: err.details && typeof err.details === 'object' ? err.details : {},
      },
    };
  }
  return { ok: false, error: { code: 'local-dsh/invalid-response', message: '本地服务响应不合法', details: {} } };
}

function encodeWsFrame(opcode, payload) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(String(payload ?? ''), 'utf8');
  const mask = crypto.randomBytes(4);
  let header;
  if (data.length < 126) {
    header = Buffer.alloc(2);
    header[1] = 0x80 | data.length;
  } else if (data.length < 65536) {
    header = Buffer.alloc(4);
    header[1] = 0x80 | 126;
    header.writeUInt16BE(data.length, 2);
  } else {
    header = Buffer.alloc(10);
    header[1] = 0x80 | 127;
    header.writeBigUInt64BE(BigInt(data.length), 2);
  }
  header[0] = 0x80 | (opcode & 0x0f);
  const masked = Buffer.alloc(data.length);
  for (let i = 0; i < data.length; i += 1) masked[i] = data[i] ^ mask[i % 4];
  return Buffer.concat([header, mask, masked]);
}

export function createDshRpc({ getHost, send, logger = () => {} }) {
  let socket = null;
  let connecting = null;
  let stopped = false;
  let buffer = Buffer.alloc(0);
  let fragments = [];
  let fragmentOpcode = 0;
  const active = new Map(); // streamId -> { method }

  function host() {
    return getHost ? getHost() : null;
  }

  function failActive(code, message) {
    for (const streamId of [...active.keys()]) {
      active.delete(streamId);
      send({
        type: 'local.session.stream.error',
        streamId,
        error: { code, message, details: {} },
      });
    }
  }

  function handleServerMessage(message) {
    if (!message || typeof message !== 'object') return;
    const streamId = typeof message.streamId === 'string' ? message.streamId : '';
    if (message.type === 'item') {
      if (!active.has(streamId)) return;
      send({ type: 'local.session.stream.item', streamId, value: message.value });
      return;
    }
    if (message.type === 'error') {
      if (!active.has(streamId)) return;
      active.delete(streamId);
      const err = message.error && typeof message.error === 'object' ? message.error : {};
      send({
        type: 'local.session.stream.error',
        streamId,
        error: {
          code: typeof err.code === 'string' ? err.code : 'local-dsh/error',
          message: typeof err.message === 'string' ? err.message : '本地服务返回失败',
          details: err.details && typeof err.details === 'object' ? err.details : {},
        },
      });
      return;
    }
    if (message.type === 'end') {
      if (!active.has(streamId)) return;
      active.delete(streamId);
      send({ type: 'local.session.stream.end', streamId });
    }
  }

  function parseWsFrames(chunk) {
    buffer = Buffer.concat([buffer, chunk]);
    while (buffer.length >= 2) {
      const first = buffer[0];
      const second = buffer[1];
      const fin = (first & 0x80) !== 0;
      const opcode = first & 0x0f;
      const masked = (second & 0x80) !== 0;
      let len = second & 0x7f;
      let offset = 2;
      if (len === 126) {
        if (buffer.length < 4) return;
        len = buffer.readUInt16BE(2);
        offset = 4;
      } else if (len === 127) {
        if (buffer.length < 10) return;
        const big = buffer.readBigUInt64BE(2);
        if (big > BigInt(MAX_WS_MESSAGE_BYTES)) {
          closeMux('E_LOCAL_DSH_MESSAGE_TOO_LARGE', '本地服务消息过大');
          return;
        }
        len = Number(big);
        offset = 10;
      }
      let maskKey = null;
      if (masked) {
        if (buffer.length < offset + 4) return;
        maskKey = buffer.subarray(offset, offset + 4);
        offset += 4;
      }
      if (buffer.length < offset + len) return;
      let payload = buffer.subarray(offset, offset + len);
      buffer = buffer.subarray(offset + len);
      if (maskKey) {
        payload = Buffer.from(payload);
        for (let i = 0; i < payload.length; i += 1) payload[i] ^= maskKey[i % 4];
      }
      if (opcode === 9) { // ping
        try { socket?.write(encodeWsFrame(10, payload)); } catch { /* ignore */ }
        continue;
      }
      if (opcode === 8) {
        closeMux('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
        try { socket?.end(); } catch { /* ignore */ }
        return;
      }
      if (opcode === 1 || opcode === 2) {
        fragments = [payload];
        fragmentOpcode = opcode;
        if (!fin) continue;
      } else if (opcode === 0) {
        fragments.push(payload);
        if (!fin) continue;
      } else {
        continue;
      }
      const total = fragments.reduce((sum, part) => sum + part.length, 0);
      if (total > MAX_WS_MESSAGE_BYTES) {
        closeMux('E_LOCAL_DSH_MESSAGE_TOO_LARGE', '本地服务消息过大');
        return;
      }
      const data = Buffer.concat(fragments);
      fragments = [];
      if (fragmentOpcode !== 1) continue;
      try {
        handleServerMessage(JSON.parse(data.toString('utf8')));
      } catch {
        logger({ type: 'dsh_mux_bad_frame' });
      }
    }
  }

  function closeMux(code, message) {
    const current = socket;
    socket = null;
    connecting = null;
    buffer = Buffer.alloc(0);
    fragments = [];
    if (current) {
      try { current.destroy(); } catch { /* ignore */ }
    }
    if (active.size > 0) failActive(code, message);
  }

  async function openSocket(target) {
    const key = crypto.randomBytes(16).toString('base64');
    const cookie = target.apiCookie;
    if (!cookie) throw Object.assign(new Error('no API cookie'), { code: 'E_NO_API_COOKIE' });
    return new Promise((resolve, reject) => {
      let settled = false;
      const fail = (err) => {
        if (settled) return;
        settled = true;
        reject(err);
      };
      const req = http.request({
        host: '127.0.0.1',
        port: target.port,
        method: 'GET',
        path: '/api/remote.mux',
        headers: {
          Host: `127.0.0.1:${target.port}`,
          Upgrade: 'websocket',
          Connection: 'Upgrade',
          'Sec-WebSocket-Key': key,
          'Sec-WebSocket-Version': '13',
          Origin: target.baseUrl,
          Cookie: cookie,
        },
      });
      req.on('upgrade', (res, sock, head) => {
        if (res.statusCode !== 101) {
          try { sock.destroy(); } catch { /* ignore */ }
          fail(Object.assign(new Error(`HTTP ${res.statusCode}`), { code: 'E_MUX_UPGRADE' }));
          return;
        }
        if (settled) {
          try { sock.destroy(); } catch { /* ignore */ }
          return;
        }
        settled = true;
        socket = sock;
        buffer = Buffer.alloc(0);
        fragments = [];
        sock.on('data', (chunk) => {
          if (socket === sock) parseWsFrames(chunk);
        });
        sock.on('close', () => {
          if (socket === sock) closeMux('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
        });
        sock.on('error', () => {
          if (socket === sock) closeMux('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
        });
        if (head && head.length > 0) parseWsFrames(head);
        resolve();
      });
      req.on('response', (res) => {
        res.resume();
        fail(Object.assign(new Error(`HTTP ${res.statusCode}`), {
          code: res.statusCode === 409 ? 'E_MUX_CONFLICT' : 'E_MUX_STATUS',
          status: res.statusCode,
        }));
      });
      req.on('error', (err) => fail(Object.assign(new Error(err?.message || 'mux connect failed'), {
        code: 'E_MUX_CONNECT',
      })));
      req.end();
    });
  }

  async function ensureMux() {
    if (socket && !socket.destroyed) return;
    if (connecting) return connecting;
    connecting = (async () => {
      const dsh = host();
      if (!dsh) throw Object.assign(new Error('DSH Host 未就绪'), { code: 'E_NODE_HOST_NOT_READY' });
      let target = dsh.getTarget();
      if (!target) throw Object.assign(new Error('DSH Host 未就绪'), { code: 'E_NODE_HOST_NOT_READY' });
      if (!target.apiCookie) {
        await dsh.refreshApiCookie();
        target = dsh.getTarget();
      }
      try {
        await openSocket(target);
      } catch (first) {
        // 旧 cookie 可能已被撤销（401/409）：重新 /connect 一次。
        if (first?.status === 401 || first?.status === 409 || first?.code === 'E_MUX_STATUS') {
          await dsh.refreshApiCookie();
          const next = dsh.getTarget();
          if (!next || !next.apiCookie) throw first;
          await openSocket(next);
        } else {
          throw first;
        }
      }
    })();
    try {
      await connecting;
    } finally {
      connecting = null;
    }
  }

  function sendMux(message) {
    if (!socket || socket.destroyed) return false;
    try {
      socket.write(encodeWsFrame(1, JSON.stringify(message)));
      return true;
    } catch {
      return false;
    }
  }

  async function unary(method, request, timeoutMs = 15_000) {
    if (!UNARY_METHODS.has(method)) return remoteError('local-session/unsupported', '本地会话不支持该方法');
    const dsh = host();
    if (!dsh) return remoteError('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
    const attempt = async (refresh) => {
      let target = dsh.getTarget();
      if (!target) return remoteError('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
      if (refresh || !target.apiCookie) {
        await dsh.refreshApiCookie();
        target = dsh.getTarget();
        if (!target) return remoteError('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
      }
      const rpcId = `rpc_${crypto.randomUUID()}`;
      const envelope = {
        type: 'client-request',
        rpcId,
        method: `session/${method}`,
        payload: { args: method === 'modelCatalog' ? {} : { request } },
      };
      const body = Buffer.from(JSON.stringify(envelope), 'utf8');
      return new Promise((resolve) => {
        const req = http.request({
          host: '127.0.0.1',
          port: target.port,
          method: 'POST',
          path: `/api/session/${method}`,
          headers: {
            Host: `127.0.0.1:${target.port}`,
            Origin: target.baseUrl,
            Cookie: target.apiCookie,
            'Content-Type': 'application/json',
            'Content-Length': String(body.length),
          },
        }, (res) => {
          const chunks = [];
          let total = 0;
          res.on('data', (chunk) => {
            total += chunk.length;
            if (total > MAX_WS_MESSAGE_BYTES) {
              req.destroy();
              resolve(remoteError('local-dsh/too-large', '本地服务响应过大'));
              return;
            }
            chunks.push(chunk);
          });
          res.on('end', () => {
            if (res.statusCode === 401) {
              resolve({ __retry: true });
              return;
            }
            if (res.statusCode < 200 || res.statusCode >= 300) {
              resolve(remoteError('local-dsh/http', `本地服务返回 HTTP ${res.statusCode}`));
              return;
            }
            try {
              const payload = JSON.parse(Buffer.concat(chunks).toString('utf8'));
              if (payload.type !== 'server-response' || payload.rpcId !== rpcId) {
                resolve(remoteError('local-dsh/invalid-response', '本地服务响应不合法'));
                return;
              }
              resolve(normalizeResult(payload.result));
            } catch {
              resolve(remoteError('local-dsh/invalid-json', '本地服务响应不合法'));
            }
          });
        });
        req.setTimeout(timeoutMs, () => {
          req.destroy(Object.assign(new Error('timeout'), { code: 'ETIMEDOUT' }));
        });
        req.on('error', (err) => {
          if (err?.code === 'ETIMEDOUT') {
            resolve(remoteError('local-dsh/timeout', '本地服务请求超时'));
          } else {
            resolve(remoteError('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。'));
          }
        });
        req.end(body);
      });
    };
    try {
      let result = await attempt(false);
      if (result && result.__retry) result = await attempt(true);
      if (result && result.__retry) return remoteError('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
      return result;
    } catch (err) {
      logger({ type: 'dsh_unary_error', method, code: err?.code });
      return remoteError('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
    }
  }

  async function openStream(streamId, method, request) {
    if (!STREAM_METHODS.has(method)) {
      send({
        type: 'local.session.stream.error',
        streamId,
        error: { code: 'local-session/unsupported', message: '本地会话不支持该方法', details: {} },
      });
      return;
    }
    active.set(streamId, { method });
    try {
      await ensureMux();
    } catch (err) {
      active.delete(streamId);
      send({
        type: 'local.session.stream.error',
        streamId,
        error: {
          code: err?.code === 'E_NODE_HOST_NOT_READY' ? 'E_LOCAL_DSH_DISCONNECTED' : 'E_LOCAL_DSH_DISCONNECTED',
          message: '与本地节点的连接中断。',
          details: {},
        },
      });
      return;
    }
    if (!sendMux({
      type: 'open',
      streamId,
      endpoint: `session/${method}`,
      payload: { args: { request } },
    })) {
      active.delete(streamId);
      send({
        type: 'local.session.stream.error',
        streamId,
        error: { code: 'E_LOCAL_DSH_DISCONNECTED', message: '与本地节点的连接中断。', details: {} },
      });
    }
  }

  function cancelStream(streamId) {
    active.delete(streamId);
    sendMux({ type: 'cancel', streamId });
  }

  function stop() {
    stopped = true;
    closeMux('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。');
  }

  return {
    unary,
    openStream,
    cancelStream,
    stop,
    isConnected: () => Boolean(socket && !socket.destroyed),
    _onHostDown() { closeMux('E_LOCAL_DSH_DISCONNECTED', '与本地节点的连接中断。'); },
  };
}
