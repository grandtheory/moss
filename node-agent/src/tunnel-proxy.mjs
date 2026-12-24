// 本地 DSH HTTP/SSE/WS 隧道代理（proxy.* 帧），只连 127.0.0.1 的 DSH。
import http from 'node:http';
import crypto from 'node:crypto';
import zlib from 'node:zlib';

const STATIC_TYPES = /^(text\/(javascript|css)|application\/(javascript|json|font|wasm)|font\/|image\/|text\/x-component|application\/x-component)/i;
const HOP_BY_HOP = new Set([
  'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization',
  'te', 'trailer', 'transfer-encoding', 'upgrade', 'set-cookie',
]);

function b64(buf) {
  return Buffer.from(buf).toString('base64');
}

function decodeBase64(value) {
  if (!value) return Buffer.alloc(0);
  return Buffer.from(String(value), 'base64');
}

export function createTunnelProxy({ getDshTarget, send, logger = () => {} }) {
  const httpRequests = new Map();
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
    const body = decodeBase64(frame.bodyBase64);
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
          rawHeaders[name] = value;
        }
        // Location 重写为节点相对地址（去掉本地 DSH origin）。
        if (rawHeaders.Location && config.baseUrl && rawHeaders.Location.startsWith(config.baseUrl)) {
          rawHeaders.Location = rawHeaders.Location.slice(config.baseUrl.length) || '/';
        }
        const contentType = rawHeaders['Content-Type'] || rawHeaders['content-type'] || '';
        const acceptEncoding = String(incoming['Accept-Encoding'] || incoming['accept-encoding'] || '');
        const canCompress = STATIC_TYPES.test(contentType)
          && !rawHeaders['Content-Encoding'] && !rawHeaders['content-encoding']
          && (acceptEncoding.includes('br') || acceptEncoding.includes('gzip'));
        if (canCompress) {
          const chunks = [];
          let total = 0;
          res.on('data', (chunk) => { chunks.push(chunk); total += chunk.length; });
          res.on('end', () => {
            if (closed) return;
            let data = Buffer.concat(chunks);
            const headersOut = { ...rawHeaders };
            if (data.length >= 1024) {
              if (acceptEncoding.includes('br')) {
                data = zlib.brotliCompressSync(data);
                headersOut['Content-Encoding'] = 'br';
              } else {
                data = zlib.gzipSync(data);
                headersOut['Content-Encoding'] = 'gzip';
              }
              headersOut.Vary = 'Accept-Encoding';
              delete headersOut['Content-Length'];
              delete headersOut['content-length'];
            }
            const etag = `"${crypto.createHash('sha256').update(data).digest('hex').slice(0, 32)}"`;
            headersOut.ETag = etag;
            const inm = incoming['If-None-Match'] || incoming['if-none-match'];
            if (inm && inm === etag) {
              send({ type: 'proxy.http.response.start', reqId, status: 304, headers: headersOut });
              send({ type: 'proxy.http.response.end', reqId });
              httpRequests.delete(reqId);
              return;
            }
            send({ type: 'proxy.http.response.start', reqId, status, headers: headersOut });
            if (method !== 'HEAD' && data.length > 0) {
              send({ type: 'proxy.http.response.chunk', reqId, seq: 0, dataBase64: b64(data) });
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
          send({
            type: 'proxy.http.response.chunk',
            reqId,
            seq: seq++,
            dataBase64: b64(chunk),
          });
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

  function failHttp(reqId, err) {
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
    const state = { req, socket: null, buffer: Buffer.alloc(0), open: false, streamId };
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
        send({ type: 'proxy.ws.frame', streamId: state.streamId, text: payload.toString('utf8') });
      } else if (opcode === 2) {
        send({ type: 'proxy.ws.frame', streamId: state.streamId, dataBase64: b64(payload), binary: true });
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
        case 'proxy.http.request': handleHttpRequest(frame); return true;
        case 'proxy.http.cancel': {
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
      for (const entry of httpRequests.values()) entry.abort();
      httpRequests.clear();
      for (const streamId of [...wsStreams.keys()]) closeWs(streamId, 1001, 'shutdown');
    },
  };
}
