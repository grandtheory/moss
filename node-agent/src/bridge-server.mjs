// 回环 Bridge 服务（127.0.0.1:随机端口 + 每次运行随机 Bearer token）。
import http from 'node:http';
import crypto from 'node:crypto';

function json(res, status, body) {
  const data = JSON.stringify(body);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(data),
  });
  res.end(data);
}

function bearerOk(req, token) {
  const header = req.headers.authorization || '';
  if (!header.startsWith('Bearer ')) return false;
  const provided = Buffer.from(header.slice('Bearer '.length));
  const expected = Buffer.from(token);
  return provided.length === expected.length && crypto.timingSafeEqual(provided, expected);
}

function readJson(req, limit = 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > limit) {
        reject(new Error('body too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (chunks.length === 0) return resolve({});
      try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))); }
      catch { reject(new Error('invalid json')); }
    });
    req.on('error', reject);
  });
}

export function createBridgeServer({ token = crypto.randomBytes(32).toString('hex'), logger = () => {} } = {}) {
  const queue = [];
  const pollers = [];
  const pendingResults = new Map();
  const eventListeners = [];
  let hostReady = false;
  let deliveredListener = () => {};
  let server;
  let url = null;

  const handler = async (req, res) => {
    if (!bearerOk(req, token)) {
      json(res, 401, { error: 'E_UNAUTHORIZED' });
      return;
    }
    const parsed = new URL(req.url, 'http://127.0.0.1');
    const pathname = parsed.pathname;
    try {
      if (req.method === 'POST' && pathname === '/bridge/ready') {
        const body = await readJson(req);
        hostReady = body.hostReady === true;
        json(res, 200, { ok: true, hostReady });
        return;
      }
      if (req.method === 'POST' && pathname === '/bridge/not-ready') {
        hostReady = false;
        json(res, 200, { ok: true });
        return;
      }
      if (req.method === 'GET' && pathname === '/bridge/commands/next') {
        const waitMs = Math.min(30_000, Math.max(0, Number(parsed.searchParams.get('waitMs') || 25_000)));
        if (queue.length > 0) {
          const command = queue.shift();
          deliveredListener(command.commandId);
          json(res, 200, command);
          return;
        }
        let done = false;
        const poller = (command) => {
          if (done) return;
          done = true;
          clearTimeout(timer);
          deliveredListener(command.commandId);
          json(res, 200, command);
        };
        poller.cancel = () => {
          if (done) return;
          done = true;
          clearTimeout(timer);
          const idx = pollers.indexOf(poller);
          if (idx >= 0) pollers.splice(idx, 1);
          try {
            res.writeHead(204);
            res.end();
          } catch { /* ignore */ }
        };
        const timer = setTimeout(() => {
          if (done) return;
          done = true;
          const idx = pollers.indexOf(poller);
          if (idx >= 0) pollers.splice(idx, 1);
          res.writeHead(204);
          res.end();
        }, waitMs);
        pollers.push(poller);
        req.on('close', () => {
          if (done) return;
          done = true;
          clearTimeout(timer);
          const idx = pollers.indexOf(poller);
          if (idx >= 0) pollers.splice(idx, 1);
        });
        return;
      }
      if (req.method === 'POST' && pathname.startsWith('/bridge/results/')) {
        const commandId = decodeURIComponent(pathname.slice('/bridge/results/'.length));
        const body = await readJson(req);
        const waiter = pendingResults.get(commandId);
        if (!waiter) {
          json(res, 200, { ok: true, ignored: true });
          return;
        }
        pendingResults.delete(commandId);
        clearTimeout(waiter.timer);
        waiter.resolve(body);
        json(res, 200, { ok: true });
        return;
      }
      if (req.method === 'POST' && pathname === '/bridge/events') {
        const body = await readJson(req, 4 * 1024 * 1024);
        for (const listener of eventListeners) {
          try { await listener(body); } catch (err) { logger({ type: 'bridge_event_error', message: err?.message }); }
        }
        json(res, 200, { ok: true });
        return;
      }
      if (req.method === 'GET' && pathname === '/bridge/health') {
        json(res, 200, { ok: true, hostReady });
        return;
      }
      json(res, 404, { error: 'E_NOT_FOUND' });
    } catch (err) {
      json(res, 400, { error: 'E_BAD_REQUEST', message: err?.message });
    }
  };

  return {
    get token() { return token; },
    get url() { return url; },
    get hostReady() { return hostReady; },
    isPluginReady() { return hostReady; },
    setHostReady(value) { hostReady = Boolean(value); },
    onEvent(listener) { eventListeners.push(listener); },
    onDelivered(listener) { deliveredListener = listener; },
    submitCommand(command, { timeoutMs = 30_000, waitResult = true } = {}) {
      if (pollers.length > 0) {
        const poller = pollers.shift();
        poller(command);
      } else {
        queue.push(command);
      }
      if (!waitResult) return Promise.resolve({ accepted: true });
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          pendingResults.delete(command.commandId);
          reject(Object.assign(new Error('Bridge 命令超时'), { code: 'E_BRIDGE_TIMEOUT' }));
        }, timeoutMs);
        if (typeof timer.unref === 'function') timer.unref();
        pendingResults.set(command.commandId, { resolve, reject, timer });
      });
    },
    async start() {
      server = http.createServer((req, res) => { handler(req, res); });
      await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(0, '127.0.0.1', () => resolve());
      });
      const addr = server.address();
      url = `http://127.0.0.1:${addr.port}`;
      return { url, token };
    },
    async stop() {
      for (const waiter of pendingResults.values()) {
        clearTimeout(waiter.timer);
        waiter.reject(new Error('bridge stopped'));
      }
      pendingResults.clear();
      for (const poller of pollers.splice(0)) {
        try { poller.cancel?.(); } catch { /* ignore */ }
      }
      if (server) {
        await new Promise((resolve) => server.close(() => resolve()));
        server = null;
      }
      url = null;
    },
  };
}
