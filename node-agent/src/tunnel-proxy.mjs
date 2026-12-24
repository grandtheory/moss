// 本地 DSH HTTP/SSE/WS 隧道代理（proxy.* 帧），只连 127.0.0.1 的 DSH。
import http from 'node:http';
import crypto from 'node:crypto';
import zlib from 'node:zlib';

const STATIC_TYPES = /^(text\/(javascript|css)|application\/(javascript|json|font|wasm)|font\/|image\/|text\/x-component|application\/x-component)/i;
const HOP_BY_HOP = new Set([
  'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization',
  'te', 'trailer', 'transfer-encoding', 'upgrade', 'set-cookie',
]);
// 网关帧上限 1 MiB（JSON + base64），原始分片上限取 384 KiB 留足头部余量。
const MAX_CHUNK_BYTES = 384 * 1024;
const MAX_WS_MESSAGE_BYTES = 64 * 1024 * 1024;

function b64(buf) {
  return Buffer.from(buf).toString('base64');
}

function decodeBase64(value) {
  if (!value) return Buffer.alloc(0);
  return Buffer.from(String(value), 'base64');
}

function headerKey(headers, name) {
  const lower = name.toLowerCase();
  return Object.keys(headers || {}).find((key) => key.toLowerCase() === lower) || null;
}

function headerValue(headers, name) {
  const key = headerKey(headers, name);
  return key == null ? '' : String(headers[key] == null ? '' : headers[key]);
}

function splitChunks(data, size = MAX_CHUNK_BYTES) {
  const out = [];
  if (!data || data.length === 0) return out;
  for (let offset = 0; offset < data.length; offset += size) {
    out.push(data.subarray(offset, Math.min(data.length, offset + size)));
  }
  return out;
}

function mergeVary(headers, token) {
  const key = headerKey(headers, 'vary');
  if (!key) {
    headers.Vary = token;
    return;
  }
  const parts = String(headers[key]).split(',').map((part) => part.trim()).filter(Boolean);
  if (!parts.some((part) => part.toLowerCase() === token.toLowerCase())) {
    parts.push(token);
  }
  headers[key] = parts.join(', ');
}

function etagMatches(header, etag) {
  if (!header) return false;
  return String(header).split(',').map((part) => part.trim()).some((part) =>
    part === '*' || part === etag || part === `W/${etag}`);
}

export function createTunnelProxy({ getDshTarget, send, logger = () => {} }) {
  const httpRequests = new Map();
  const pendingHttp = new Map();
  const wsStreams = new Map();

  function target() {
    const t = getDshTarget();
    if (!t || !t.port) {
      throw Object.assign(new Error('DSH Host 未就绪'), { code: 'E_NODE_HOST_NOT_READY' });
    }
    return t;
  }

  function handleHttpRequest(frame) {
    const reqId = frame.reqId;
    let config;
    try {
      config = target();
    } catch (err) {
      send({ type: 'proxy.http.error', reqId, code: err.code || 'E_PROXY_INVALID', message: err.message });
      return;
    }
    const method = (frame.method || 'GET').toUpperCase();
    const path = frame.path || '/';
    const query = frame.query ? `?${frame.query}` : '';
    const headers = {};
    const incoming = frame.headers && typeof frame.headers === 'object' ? frame.headers : {};
    for (const [name, value] of Object.entries(incoming)) {
      const lower = name.toLowerCase();
      if (lower === 'host' || lower === 'cookie' || lower === 'authorization'
          || lower === 'origin' || HOP_BY_HOP.has(lower)) continue;
      headers[name] = String(value);
    }
    headers.Host = `127.0.0.1:${config.port}`;
    if (config.cookieHeader) headers.Cookie = config.cookieHeader;
    headers.Origin = config.baseUrl || `http://127.0.0.1:${config.port}`;
    const body = Buffer.isBuffer(frame.bodyBuffer) ? frame.bodyBuffer : decodeBase64(frame.bodyBase64);
    if (body.length > 0) headers['Content-Length'] = String(body.length);
    let closed = false;
    const controller = { req: null, res: null, abort() { closed = true; try { this.req?.destroy(); this.res?.destroy(); } catch { /* ignore */ } } };
    httpRequests.set(reqId, controller);
    let req;
    try {
      req = http.request({
        host: '127.0.0.1',
        port: config.port,
        method,
        path: path + query,
        headers,
      }, (res) => {
        controller.res = res;
        if (closed) { res.destroy(); return; }
        const status = res.statusCode || 502;
        const rawHeaders = {};
        for (let i = 0; i < res.rawHeaders.length; i += 2) {
          const name = res.rawHeaders[i];
          const value = res.rawHeaders[i + 1];
          const lower = name.toLowerCase();
          if (HOP_BY_HOP.has(lower)) continue;
          const existing = headerKey(rawHeaders, name);
          if (existing) rawHeaders[existing] = `${rawHeaders[existing]}, ${value}`;
          else rawHeaders[name] = value;
        }
        // Location 重写为节点相对地址（去掉本地 DSH origin）。
        const locationKey = headerKey(rawHeaders, 'location');
        if (locationKey && config.baseUrl && rawHeaders[locationKey].startsWith(config.baseUrl)) {
          rawHeaders[locationKey] = rawHeaders[locationKey].slice(config.baseUrl.length) || '/';
        }
        const contentType = headerValue(rawHeaders, 'content-type');
        const acceptEncoding = headerValue(incoming, 'accept-encoding');
        const isStatic = STATIC_TYPES.test(contentType);
        const alreadyEncoded = Boolean(headerValue(rawHeaders, 'content-encoding'));
        const canCompress = isStatic && !alreadyEncoded
          && (acceptEncoding.includes('br') || acceptEncoding.includes('gzip'));
        if (isStatic) {
          const chunks = [];
          res.on('data', (chunk) => { chunks.push(chunk); });
          res.on('end', () => {
            if (closed) return;
            let data = Buffer.concat(chunks);
            const headersOut = { ...rawHeaders };
            if (canCompress && data.length >= 1024) {
              if (acceptEncoding.includes('br')) {
                data = zlib.brotliCompressSync(data);
                headersOut['Content-Encoding'] = 'br';
              } else {
                data = zlib.gzipSync(data);
                headersOut['Content-Encoding'] = 'gzip';
              }
              mergeVary(headersOut, 'Accept-Encoding');
              const lengthKey = headerKey(headersOut, 'content-length');
              if (lengthKey) delete headersOut[lengthKey];
            } else if (canCompress) {
              mergeVary(headersOut, 'Accept-Encoding');
            }
            const etag = `"${crypto.createHash('sha256').update(data).digest('hex').slice(0, 32)}"`;
            const existingEtagKey = headerKey(headersOut, 'etag');
            if (existingEtagKey) headersOut[existingEtagKey] = etag;
            else headersOut.ETag = etag;
            const inm = headerValue(incoming, 'if-none-match');
            if (etagMatches(inm, etag)) {
              const lengthKey = headerKey(headersOut, 'content-length');
              if (lengthKey) delete headersOut[lengthKey];
              send({ type: 'proxy.http.response.start', reqId, status: 304, headers: headersOut });
              send({ type: 'proxy.http.response.end', reqId });
              httpRequests.delete(reqId);
              return;
            }
            send({ type: 'proxy.http.response.start', reqId, status, headers: headersOut });
            if (method !== 'HEAD' && data.length > 0) {
              let seq = 0;
              for (const piece of splitChunks(data)) {
                send({ type: 'proxy.http.response.chunk', reqId, seq: seq++, dataBase64: b64(piece) });
              }
            }
            send({ type: 'proxy.http.response.end', reqId });
            httpRequests.delete(reqId);
          });
          res.on('error', (err) => failHttp(reqId, err));
          return;
        }
        send({ type: 'proxy.http.response.start', reqId, status, headers: rawHeaders });
        let seq = 0;
        res.on('data', (chunk) => {
          if (closed) return;
          for (const piece of splitChunks(chunk)) {
            send({
              type: 'proxy.http.response.chunk',
              reqId,
              seq: seq++,
              dataBase64: b64(piece),
            });
          }
        });
        res.on('end', () => {
          if (!closed) send({ type: 'proxy.http.response.end', reqId });
          httpRequests.delete(reqId);
        });
        res.on('error', (err) => failHttp(reqId, err));
      });
      controller.req = req;
      req.on('error', (err) => failHttp(reqId, err));
      if (body.length > 0) req.write(body);
      req.end();
    } catch (err) {
      failHttp(reqId, err);
    }
  }

  function handleHttpStart(frame) {
    const chunks = Number(frame.bodyChunks) || 0;
    if (chunks <= 0) {
      handleHttpRequest(frame);
      return;
    }
    pendingHttp.set(frame.reqId, { frame, chunks, nextSeq: 0, parts: [], total: 0 });
  }

  function handleHttpRequestChunk(frame) {
    const pending = pendingHttp.get(frame.reqId);
    if (!pending) return;
    const seq = Number(frame.seq);
    if (seq !== pending.nextSeq) {
      pendingHttp.delete(frame.reqId);
      send({ type: 'proxy.http.error', reqId: frame.reqId, code: 'E_PROXY_INVALID', message: '请求体分片乱序' });
      return;
    }
    const piece = decodeBase64(frame.dataBase64);
    pending.total += piece.length;
    if (pending.total > 32 * 1024 * 1024) {
      pendingHttp.delete(frame.reqId);
      send({ type: 'proxy.http.error', reqId: frame.reqId, code: 'E_REQUEST_TOO_LARGE', message: '请求体过大' });
      return;
    }
    pending.parts.push(piece);
    pending.nextSeq += 1;
    const last = Boolean(frame.final);
    if (!last && pending.nextSeq < pending.chunks) return;
    pendingHttp.delete(frame.reqId);
    const body = Buffer.concat(pending.parts);
    handleHttpRequest({ ...pending.frame, bodyChunks: 0, bodyBase64: undefined, bodyBuffer: body });
  }

  function failHttp(reqId, err) {
    pendingHttp.delete(reqId);
    httpRequests.delete(reqId);
    logger({ type: 'proxy_http_error', code: err?.code || 'E_INTERNAL' });
    send({
      type: 'proxy.http.error',
      reqId,
      code: err?.code === 'E_NODE_HOST_NOT_READY' ? err.code : 'E_PROXY_FAILED',
      message: '本地 Host 请求失败',
    });
  }

  // ---- WS ----
  function handleWsOpen(frame) {
    const streamId = frame.streamId;
    let config;
    try {
      config = target();
    } catch (err) {
      send({ type: 'proxy.ws.open.ack', streamId, ok: false, status: 503 });
      return;
    }
    const path = frame.path || '/';
    const query = frame.query ? `?${frame.query}` : '';
    const key = crypto.randomBytes(16).toString('base64');
    const headers = {
      Host: `127.0.0.1:${config.port}`,
      Upgrade: 'websocket',
      Connection: 'Upgrade',
      'Sec-WebSocket-Key': key,
      'Sec-WebSocket-Version': '13',
      Origin: config.baseUrl || `http://127.0.0.1:${config.port}`,
    };
    if (config.cookieHeader) headers.Cookie = config.cookieHeader;
    if (Array.isArray(frame.subprotocols) && frame.subprotocols.length > 0) {
      headers['Sec-WebSocket-Protocol'] = frame.subprotocols.join(', ');
    }
    const req = http.request({
      host: '127.0.0.1',
      port: config.port,
      method: 'GET',
      path: path + query,
      headers,
    });
    const state = { req, socket: null, buffer: Buffer.alloc(0), open: false, streamId, inbound: null };
    wsStreams.set(streamId, state);
    req.on('upgrade', (res, socket, head) => {
      state.socket = socket;
      state.open = true;
      const respHeaders = {};
      for (let i = 0; i < res.rawHeaders.length; i += 2) {
        respHeaders[res.rawHeaders[i]] = res.rawHeaders[i + 1];
      }
      send({ type: 'proxy.ws.open.ack', streamId, ok: true, status: 101, headers: respHeaders });
      if (head && head.length > 0) parseFrames(state, head);
      socket.on('data', (chunk) => parseFrames(state, chunk));
      socket.on('close', () => {
        wsStreams.delete(streamId);
        send({ type: 'proxy.ws.close', streamId, code: 1000, reason: '' });
      });
      socket.on('error', () => {
        wsStreams.delete(streamId);
        send({ type: 'proxy.ws.error', streamId, code: 'E_PROXY_WS', message: '本地 WS 错误' });
      });
    });
    req.on('response', (res) => {
      wsStreams.delete(streamId);
      res.resume();
      send({ type: 'proxy.ws.open.ack', streamId, ok: false, status: res.statusCode || 400 });
    });
    req.on('error', () => {
      wsStreams.delete(streamId);
      send({ type: 'proxy.ws.error', streamId, code: 'E_PROXY_FAILED', message: '本地 WS 连接失败' });
    });
    req.end();
  }

  function encodeWsFrame(opcode, payload) {
    const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload || '');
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

  function sendWsRaw(streamId, opcode, payload) {
    const state = wsStreams.get(streamId);
    if (!state || !state.open || !state.socket) return;
    try { state.socket.write(encodeWsFrame(opcode, payload)); } catch { /* ignore */ }
  }

  function sendWsFrame(streamId, opcode, payload) {
    const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload || '');
    if (data.length <= MAX_CHUNK_BYTES) {
      if (opcode === 1) {
        send({ type: 'proxy.ws.frame', streamId, text: data.toString('utf8') });
      } else {
        send({ type: 'proxy.ws.frame', streamId, dataBase64: b64(data), binary: true });
      }
      return;
    }
    const pieces = splitChunks(data);
    pieces.forEach((piece, index) => {
      send({
        type: 'proxy.ws.frame',
        streamId,
        opcode,
        chunkIndex: index,
        final: index === pieces.length - 1,
        dataBase64: b64(piece),
      });
    });
  }

  function parseFrames(state, chunk) {
    state.buffer = Buffer.concat([state.buffer, chunk]);
    while (state.buffer.length >= 2) {
      const buf = state.buffer;
      const first = buf[0];
      const second = buf[1];
      const opcode = first & 0x0f;
      const masked = (second & 0x80) !== 0;
      let len = second & 0x7f;
      let offset = 2;
      if (len === 126) {
        if (buf.length < 4) return;
        len = buf.readUInt16BE(2);
        offset = 4;
      } else if (len === 127) {
        if (buf.length < 10) return;
        len = Number(buf.readBigUInt64BE(2));
        offset = 10;
      }
      if (!Number.isFinite(len) || len < 0 || len > MAX_WS_MESSAGE_BYTES) {
        try { state.socket?.destroy(); } catch { /* ignore */ }
        wsStreams.delete(state.streamId);
        send({ type: 'proxy.ws.error', streamId: state.streamId, code: 'E_PROXY_WS', message: 'WS 消息过大' });
        return;
      }
      let maskKey = null;
      if (masked) {
        if (buf.length < offset + 4) return;
        maskKey = buf.subarray(offset, offset + 4);
        offset += 4;
      }
      if (buf.length < offset + len) return;
      let payload = buf.subarray(offset, offset + len);
      state.buffer = buf.subarray(offset + len);
      if (maskKey) {
        payload = Buffer.from(payload);
        for (let i = 0; i < payload.length; i += 1) payload[i] ^= maskKey[i % 4];
      }
      if (opcode === 1) {
        sendWsFrame(state.streamId, 1, payload);
      } else if (opcode === 2) {
        sendWsFrame(state.streamId, 2, payload);
      } else if (opcode === 8) {
        let code = 1000;
        let reason = '';
        if (payload.length >= 2) {
          code = payload.readUInt16BE(0);
          reason = payload.subarray(2).toString('utf8');
        }
        send({ type: 'proxy.ws.close', streamId: state.streamId, code, reason });
        try { state.socket.end(); } catch { /* ignore */ }
        wsStreams.delete(state.streamId);
        return;
      } else if (opcode === 9) {
        sendWsRaw(state.streamId, 10, payload);
      }
    }
  }

  function handleWsFrame(frame) {
    const state = wsStreams.get(frame.streamId);
    if (!state || !state.open) return;
    if (frame.opcode != null && (frame.chunkIndex != null || frame.final != null)) {
      const opcode = Number(frame.opcode);
      const chunkIndex = Number(frame.chunkIndex || 0);
      if (chunkIndex === 0 || !state.inbound || state.inbound.opcode !== opcode) {
        state.inbound = { opcode, chunks: [], total: 0 };
      }
      const piece = decodeBase64(frame.dataBase64);
      state.inbound.total += piece.length;
      if (state.inbound.total > MAX_WS_MESSAGE_BYTES) {
        state.inbound = null;
        try { state.socket?.destroy(); } catch { /* ignore */ }
        wsStreams.delete(frame.streamId);
        send({ type: 'proxy.ws.error', streamId: frame.streamId, code: 'E_PROXY_WS', message: 'WS 消息过大' });
        return;
      }
      state.inbound.chunks.push(piece);
      if (frame.final === true) {
        const payload = Buffer.concat(state.inbound.chunks);
        const inbound = state.inbound;
        state.inbound = null;
        sendWsRaw(frame.streamId, inbound.opcode, payload);
      }
      return;
    }
    if (frame.text != null) {
      sendWsRaw(frame.streamId, 1, Buffer.from(String(frame.text), 'utf8'));
    } else if (frame.dataBase64 != null) {
      sendWsRaw(frame.streamId, 2, decodeBase64(frame.dataBase64));
    }
  }

  function closeWs(streamId, code = 1000, reason = '') {
    const state = wsStreams.get(streamId);
    if (!state) return;
    wsStreams.delete(streamId);
    if (state.open) {
      const payload = Buffer.alloc(2 + Buffer.byteLength(reason));
      payload.writeUInt16BE(code, 0);
      payload.write(reason, 2);
      sendWsRaw(streamId, 8, payload);
    }
    try { state.socket?.end(); state.req?.destroy(); } catch { /* ignore */ }
  }

  return {
    handle(frame) {
      switch (frame.type) {
        case 'proxy.http.request': handleHttpStart(frame); return true;
        case 'proxy.http.request.chunk': handleHttpRequestChunk(frame); return true;
        case 'proxy.http.cancel': {
          pendingHttp.delete(frame.reqId);
          const entry = httpRequests.get(frame.reqId);
          if (entry) { entry.abort(); httpRequests.delete(frame.reqId); }
          return true;
        }
        case 'proxy.ws.open': handleWsOpen(frame); return true;
        case 'proxy.ws.frame': handleWsFrame(frame); return true;
        case 'proxy.ws.close': closeWs(frame.streamId, frame.code, frame.reason); return true;
        default: return false;
      }
    },
    stop() {
      pendingHttp.clear();
      for (const entry of httpRequests.values()) entry.abort();
      httpRequests.clear();
      for (const streamId of [...wsStreams.keys()]) closeWs(streamId, 1001, 'shutdown');
    },
  };
}
