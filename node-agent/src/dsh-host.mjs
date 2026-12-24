// stock DSH Host 生命周期：独立 DSH_HOME/moss-node profile、127.0.0.1 随机端口、cookie 交换与重启。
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
  fs.rmSync(path.join(pluginsDir, 'moss-node-embed-client'), { recursive: true, force: true });
  await copyIfExists(path.join(pluginSource, 'moss-node-embed-client'), path.join(pluginsDir, 'moss-node-embed-client'));
  fs.writeFileSync(path.join(profileDir, 'package.json'), `${JSON.stringify({
    name: `dsh-profile-${profile}`,
    private: true,
    dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
  }, null, 2)}\n`);
  fs.writeFileSync(path.join(profileDir, 'cordis.yml'), '# Composed from bundle patches and cordis.patch.yml; do not edit.\n[]\n');
  fs.writeFileSync(path.join(profileDir, 'cordis.patch.yml'), [
    '# Moss local node profile: stock DSH + local bridge/embed client only.',
    '- insert:',
    '    - id: moss-node-bridge',
    '      name: ./plugins/moss-node-bridge/index.mjs',
    '    - id: moss-node-embed-client',
    '      name: ./plugins/moss-node-embed-client/index.mjs',
    '',
  ].join('\n'));
  logger({ type: 'profile_prepared', profile });
  return { dshHome, profileDir };
}

function exchangeCookie(launchUrl) {
  return new Promise((resolve, reject) => {
    const req = http.get(launchUrl, (res) => {
      const cookies = [];
      const raw = res.headers['set-cookie'] || [];
      for (const value of raw) {
        const pair = String(value).split(';', 2)[0].trim();
        if (pair) cookies.push(pair);
      }
      res.resume();
      if (res.statusCode < 200 || res.statusCode >= 400) {
        reject(new Error(`DSH launch token exchange failed: HTTP ${res.statusCode}`));
        return;
      }
      if (cookies.length === 0) {
        reject(new Error('DSH launch token exchange returned no Cookie'));
        return;
      }
      resolve(cookies.join('; '));
    });
    req.setTimeout(5000, () => req.destroy(new Error('DSH launch token exchange timeout')));
    req.on('error', reject);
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
        this.target = { port, baseUrl: `http://127.0.0.1:${port}`, cookieHeader: null, launchUrl };
        exchangeCookie(launchUrl).then((cookie) => {
          if (this.target && this.target.launchUrl === launchUrl) {
            this.target.cookieHeader = cookie;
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
    this.target = null;
    if (!child) return;
    await new Promise((resolve) => {
      let done = false;
      const finish = () => { if (!done) { done = true; resolve(); } };
      child.once('exit', finish);
      try { child.kill('SIGTERM'); } catch { finish(); }
      const timer = setTimeout(() => {
        try { child.kill('SIGKILL'); } catch { /* ignore */ }
        finish();
      }, 5000);
      if (typeof timer.unref === 'function') timer.unref();
    });
  }
}
