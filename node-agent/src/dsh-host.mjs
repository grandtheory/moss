// stock DSH Host 生命周期：127.0.0.1 随机端口、stock profile + Bridge Host 插件、API peer Cookie。
import { spawn, execFileSync } from 'node:child_process';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PLUGINS_SOURCE = path.resolve(HERE, '..', 'plugins');

async function copyIfExists(src, dest) {
  try {
    await fsp.cp(src, dest, { recursive: true });
  } catch (err) {
    if (err.code !== 'ENOENT') throw err;
  }
}

export async function prepareNodeProfile({ runtimeDir, profile = 'moss-node', pluginSource = PLUGINS_SOURCE, logger = () => {} }) {
  const dshHome = path.join(runtimeDir, 'dsh-home');
  const profileDir = path.join(dshHome, 'profiles', profile);
  const pluginsDir = path.join(profileDir, 'plugins');
  await fsp.mkdir(pluginsDir, { recursive: true, mode: 0o700 });
  await fsp.chmod(dshHome, 0o700);
  fs.rmSync(path.join(pluginsDir, 'moss-node-bridge'), { recursive: true, force: true });
  fs.mkdirSync(path.join(pluginsDir, 'moss-node-bridge'), { recursive: true });
  await copyIfExists(path.join(pluginSource, 'moss-node-bridge.mjs'), path.join(pluginsDir, 'moss-node-bridge', 'index.mjs'));
  // v48 不使用任何本地 DSH 前端 embed/iframe 插件；旧目录清理掉。
  fs.rmSync(path.join(pluginsDir, 'moss-node-embed-client'), { recursive: true, force: true });
  fs.writeFileSync(path.join(profileDir, 'package.json'), `${JSON.stringify({
    name: `dsh-profile-${profile}`,
    private: true,
    dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
  }, null, 2)}\n`);
  fs.writeFileSync(path.join(profileDir, 'cordis.yml'), '# Composed from bundle patches and cordis.patch.yml; do not edit.\n[]\n');
  fs.writeFileSync(path.join(profileDir, 'cordis.patch.yml'), [
    '# Moss local node profile: stock DSH + local Bridge Host plugin only.',
    '- insert:',
    '    - id: moss-node-bridge',
    '      name: ./plugins/moss-node-bridge/index.mjs',
    '',
  ].join('\n'));
  logger({ type: 'profile_prepared', profile });
  return { dshHome, profileDir };
}

function apiConnectUrl(launchUrl) {
  const parsed = new URL(launchUrl);
  if (parsed.hostname !== '127.0.0.1') {
    throw new Error('DSH launch URL must be loopback');
  }
  const token = parsed.searchParams.get('token');
  if (!token) throw new Error('DSH launch URL missing token');
  return `http://127.0.0.1:${parsed.port}/connect?token=${encodeURIComponent(token)}&interactions=answer`;
}

/**
 * 用 launch token 换独立 API peer Cookie（`/connect?token=...&interactions=answer`）。
 * 不跟随 302 到 `/api/remote.mux`（那是 WebSocket 端点，由 dsh-rpc 持单条连接）。
 */
export function exchangeApiCookie(launchUrl) {
  return new Promise((resolve, reject) => {
    let url;
    try {
      url = apiConnectUrl(launchUrl);
    } catch (err) {
      reject(err);
      return;
    }
    const parsed = new URL(url);
    const req = http.request({
      host: '127.0.0.1',
      port: Number(parsed.port),
      method: 'GET',
      path: `${parsed.pathname}${parsed.search}`,
      headers: {
        Host: `127.0.0.1:${parsed.port}`,
      },
    }, (res) => {
      const cookies = [];
      const raw = res.headers['set-cookie'] || [];
      for (const value of raw) {
        const pair = String(value).split(';', 2)[0].trim();
        if (pair) cookies.push(pair);
      }
      res.resume();
      if (res.statusCode < 200 || res.statusCode >= 400) {
        reject(new Error(`DSH API connect failed: HTTP ${res.statusCode}`));
        return;
      }
      if (cookies.length === 0) {
        reject(new Error('DSH API connect returned no Cookie'));
        return;
      }
      resolve(cookies.join('; '));
    });
    req.setTimeout(5000, () => req.destroy(new Error('DSH API connect timeout')));
    req.on('error', reject);
    req.end();
  });
}

export class DshHost {
  constructor(options) {
    this.config = options.config;
    this.runtimeDir = options.runtimeDir;
    this.profile = options.profile || options.config.profile || 'moss-node';
    this.bridgeUrl = options.bridgeUrl;
    this.bridgeToken = options.bridgeToken;
    this.logger = options.logger || (() => {});
    this.spawnImpl = options.spawnImpl || spawn;
    this.env = options.env || process.env;
    this.child = null;
    this.hostReady = false;
    this.target = null;
    this.stopping = false;
    this.restartTimer = null;
    this.restartAttempt = 0;
    this.cookieRefresh = null;
    this.onReady = options.onReady || (() => {});
    this.onDown = options.onDown || (() => {});
    this.onVersion = options.onVersion || (() => {});
  }

  binary() {
    return this.config.dshBinary || this.env.DSH_BIN || 'dsh';
  }

  detectVersion() {
    try {
      const out = execFileSync(this.binary(), ['--version'], {
        encoding: 'utf8',
        timeout: 5000,
        env: this.env,
        stdio: ['ignore', 'pipe', 'ignore'],
      });
      const match = String(out || '').match(/\b\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?\b/);
      return match ? match[0] : null;
    } catch {
      return null;
    }
  }

  bridgeConfigPath() {
    return path.join(this.dshHome, 'profiles', this.profile, 'bridge.json');
  }

  async start() {
    this.stopping = false;
    const prepared = await prepareNodeProfile({
      runtimeDir: this.runtimeDir,
      profile: this.profile,
      logger: this.logger,
    });
    this.dshHome = prepared.dshHome;
    const version = this.detectVersion();
    this.onVersion(version);
    await fsp.writeFile(this.bridgeConfigPath(), `${JSON.stringify({
      url: this.bridgeUrl,
      token: this.bridgeToken,
    })}\n`, { mode: 0o600 });
    try {
      await fsp.chmod(this.bridgeConfigPath(), 0o600);
    } catch { /* ignore */ }
    try {
      this.spawnChild();
    } catch (err) {
      this.logger({ type: 'dsh_start_error', message: err?.message });
      this.scheduleRestart();
    }
  }

  spawnChild() {
    const env = {
      ...this.env,
      DSH_HOME: this.dshHome,
      MOSS_NODE_BRIDGE_CONFIG: this.bridgeConfigPath(),
      MOSS_NODE_PROFILE: this.profile,
      MOSS_NODE_MOSS_HOME: this.config.mossHome,
    };
    delete env.MOSS_NODE_BRIDGE_TOKEN;
    delete env.MOSS_NODE_BRIDGE_URL;
    const args = [
      '--profile', this.profile,
      '--no-open',
      '--host', '127.0.0.1',
      '--port', '0',
    ];
    this.logger({ type: 'dsh_spawn', profile: this.profile });
    const child = this.spawnImpl(this.binary(), args, {
      env,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    this.child = child;
    let buffer = '';
    const consume = (chunk) => {
      buffer += chunk.toString('utf8');
      const match = buffer.match(/https?:\/\/127\.0\.0\.1:(\d+)\/[^\s"']*/);
      if (match && !this.target) {
        const launchUrl = match[0];
        let uri;
        try {
          uri = new URL(launchUrl);
        } catch {
          return;
        }
        if (uri.hostname !== '127.0.0.1') {
          this.logger({ type: 'dsh_launch_invalid' });
          return;
        }
        const port = Number(uri.port);
        const target = {
          port,
          baseUrl: `http://127.0.0.1:${port}`,
          launchUrl,
          apiCookie: null,
          generation: (this.generation || 0) + 1,
        };
        this.generation = target.generation;
        this.target = target;
        exchangeApiCookie(launchUrl).then((cookie) => {
          if (this.target && this.target.launchUrl === launchUrl) {
            this.target.apiCookie = cookie;
            this.hostReady = true;
            this.restartAttempt = 0;
            this.logger({ type: 'dsh_ready', port });
            this.onReady(this.target);
          }
        }).catch((err) => {
          this.logger({ type: 'dsh_cookie_failed', message: err?.message });
        });
      }
      if (buffer.length > 64 * 1024) buffer = buffer.slice(-8192);
    };
    child.stdout?.on('data', consume);
    child.stderr?.on('data', consume);
    child.on('exit', (code, signal) => {
      if (this.child !== child) return;
      this.child = null;
      this.hostReady = false;
      this.target = null;
      this.cookieRefresh = null;
      this.onDown({ code, signal });
      this.logger({ type: 'dsh_exit', code, signal });
      if (!this.stopping) this.scheduleRestart();
    });
    child.on('error', (err) => {
      this.logger({ type: 'dsh_error', message: err?.message });
      if (this.child !== child) return;
      this.child = null;
      this.hostReady = false;
      this.target = null;
      this.onDown({ code: -1, signal: null, error: err?.message });
      if (!this.stopping) this.scheduleRestart();
    });
  }

  scheduleRestart() {
    if (this.stopping) return;
    this.restartAttempt += 1;
    const delay = Math.min(30_000, 500 * 2 ** (this.restartAttempt - 1));
    this.restartTimer = setTimeout(() => {
      this.restartTimer = null;
      if (!this.stopping) this.spawnChild();
    }, delay);
    if (typeof this.restartTimer.unref === 'function') this.restartTimer.unref();
  }

  /** 用同一 launch token 重新签发 API peer Cookie；并发调用共享同一个请求。 */
  async refreshApiCookie() {
    const target = this.target;
    if (!target || !this.hostReady) {
      throw Object.assign(new Error('DSH Host 未就绪'), { code: 'E_NODE_HOST_NOT_READY' });
    }
    if (this.cookieRefresh) return this.cookieRefresh;
    this.cookieRefresh = exchangeApiCookie(target.launchUrl).then((cookie) => {
      if (this.target === target) target.apiCookie = cookie;
      return cookie;
    }).finally(() => {
      this.cookieRefresh = null;
    });
    return this.cookieRefresh;
  }

  getTarget() {
    return this.hostReady ? this.target : null;
  }

  async stop() {
    this.stopping = true;
    this.hostReady = false;
    if (this.restartTimer) clearTimeout(this.restartTimer);
    this.restartTimer = null;
    const child = this.child;
    this.child = null;
    if (!child) return;
    await new Promise((resolve) => {
      let settled = false;
      const done = () => { if (!settled) { settled = true; resolve(); } };
      child.once('exit', done);
      try { child.kill('SIGTERM'); } catch { done(); }
      const timer = setTimeout(() => {
        try { child.kill('SIGKILL'); } catch { /* ignore */ }
        done();
      }, 5000);
      if (typeof timer.unref === 'function') timer.unref();
    });
  }
}
