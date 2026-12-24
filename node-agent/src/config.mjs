// Node Agent 运行时目录、config.json、单实例锁；目录 0700，文件 0600。
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';

export function defaultRuntimeDir(env = process.env) {
  return env.MOSS_NODE_HOME && env.MOSS_NODE_HOME.trim()
    ? path.resolve(env.MOSS_NODE_HOME)
    : path.join(os.homedir(), '.moss', 'node');
}

export function defaultMossHome(env = process.env) {
  return path.join(os.homedir(), 'Moss');
}

export async function ensureRuntimeDir(runtimeDir) {
  await fsp.mkdir(runtimeDir, { recursive: true, mode: 0o700 });
  await fsp.chmod(runtimeDir, 0o700);
  return runtimeDir;
}

export function configPath(runtimeDir) {
  return path.join(runtimeDir, 'config.json');
}

export async function loadConfig(runtimeDir, overrides = {}) {
  await ensureRuntimeDir(runtimeDir);
  let existing = {};
  try {
    existing = JSON.parse(await fsp.readFile(configPath(runtimeDir), 'utf8'));
  } catch (err) {
    if (err.code !== 'ENOENT') throw new Error('config.json 无法读取');
  }
  const mossHome = overrides.mossHome || existing.mossHome || defaultMossHome();
  await fsp.mkdir(mossHome, { recursive: true, mode: 0o755 });
  const realHome = await fsp.realpath(mossHome);
  const stat = await fsp.stat(realHome);
  if (!stat.isDirectory()) throw new Error('Moss 主目录不是目录');
  const config = {
    mossHome: realHome,
    ...(overrides.portalUrl || existing.portalUrl
      ? { portalUrl: overrides.portalUrl || existing.portalUrl } : {}),
    ...(overrides.dshBinary || existing.dshBinary || process.env.DSH_BIN
      ? { dshBinary: overrides.dshBinary || existing.dshBinary || process.env.DSH_BIN } : {}),
    ...(overrides.profile || existing.profile
      ? { profile: overrides.profile || existing.profile } : {}),
  };
  await fsp.writeFile(configPath(runtimeDir), JSON.stringify(config, null, 2) + '\n', { mode: 0o600 });
  await fsp.chmod(configPath(runtimeDir), 0o600);
  return config;
}

export async function acquireLock(runtimeDir) {
  const runDir = path.join(runtimeDir, 'run');
  await fsp.mkdir(runDir, { recursive: true, mode: 0o700 });
  const lockPath = path.join(runDir, 'node.lock');
  try {
    const fd = fs.openSync(lockPath, 'wx', 0o600);
    fs.writeFileSync(fd, JSON.stringify({ pid: process.pid, startedAt: new Date().toISOString() }));
    fs.closeSync(fd);
    return {
      path: lockPath,
      release() {
        try { fs.unlinkSync(lockPath); } catch { /* ignore */ }
      },
    };
  } catch (err) {
    if (err.code === 'EEXIST') {
      let pid = null;
      let parsed = false;
      try {
        const data = JSON.parse(fs.readFileSync(lockPath, 'utf8'));
        parsed = true;
        pid = data.pid;
        if (pid && !isAlive(pid)) {
          fs.unlinkSync(lockPath);
          return acquireLock(runtimeDir);
        }
      } catch { /* ignore */ }
      if (!parsed) {
        // 上次进程在写入 PID 前崩溃可能留下空锁；超过 5 秒仍无法解析则视为陈旧锁。
        try {
          const stat = fs.statSync(lockPath);
          if (Date.now() - stat.mtimeMs > 5000) {
            fs.unlinkSync(lockPath);
            return acquireLock(runtimeDir);
          }
        } catch { /* ignore */ }
      }
      const failure = new Error(`已有 moss node 实例在运行${pid ? ` (pid ${pid})` : ''}`);
      failure.code = 'ELOCKED';
      throw failure;
    }
    throw err;
  }
}

function isAlive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}
