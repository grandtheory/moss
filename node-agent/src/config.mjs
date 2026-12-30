// Node Agent 运行时目录、config.json、单实例锁；目录 0700，文件 0600。
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';

export const MOSS_HOME_INVALID = 'E_MOSS_HOME_INVALID';
export const MOSS_HOME_MISSING = 'E_MOSS_HOME_MISSING';
export const MOSS_HOME_FIXED = 'E_MOSS_HOME_FIXED';
export const MOSS_HOME_NOT_EMPTY = 'E_MOSS_HOME_NOT_EMPTY';

const SYSTEM_PATHS = [
  '/System', '/Library', '/Applications', '/usr', '/etc', '/private/etc',
  '/bin', '/sbin', '/dev', '/proc', '/sys', '/boot', '/run',
];
const EXACT_SYSTEM_PATHS = new Set([
  '/', '/tmp', '/private/tmp', '/var', '/private/var', '/private',
]);

export class MossHomeError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

export function defaultRuntimeDir(env = process.env) {
  return env.MOSS_NODE_HOME && env.MOSS_NODE_HOME.trim()
    ? path.resolve(env.MOSS_NODE_HOME)
    : path.join(os.homedir(), '.moss', 'node');
}

export function defaultMossHome(env = process.env, homeDir = os.homedir()) {
  return path.join(homeDir, 'Moss');
}

export async function ensureRuntimeDir(runtimeDir) {
  await fsp.mkdir(runtimeDir, { recursive: true, mode: 0o700 });
  await fsp.chmod(runtimeDir, 0o700);
  return runtimeDir;
}

export function configPath(runtimeDir) {
  return path.join(runtimeDir, 'config.json');
}

function within(parent, child) {
  return child === parent || child.startsWith(parent + path.sep);
}

function expandHome(raw, homeDir) {
  if (typeof raw !== 'string') {
    throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录必须是路径字符串');
  }
  if (/[\u0000-\u001f\u007f]/u.test(raw)) {
    throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录包含非法控制字符');
  }
  const trimmed = raw.trim();
  if (trimmed === '') {
    throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录不能为空');
  }
  if (trimmed === '~') return homeDir;
  if (trimmed.startsWith('~/')) return path.join(homeDir, trimmed.slice(2));
  if (trimmed.startsWith('~')) {
    throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录只支持 ~ 当前用户主目录简写');
  }
  if (!path.isAbsolute(trimmed)) {
    throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录必须是绝对路径');
  }
  return path.resolve(trimmed);
}

// 对不存在的末级路径也给出规范路径：从最近存在的祖先 realpath 推导。
async function canonicalizeTarget(absolute) {
  const tail = [];
  let current = absolute;
  for (;;) {
    try {
      const stat = await fsp.lstat(current);
      if (!stat.isSymbolicLink() && !stat.isDirectory()) {
        throw new MossHomeError(MOSS_HOME_INVALID,
          current === absolute ? 'Moss 主目录不是目录' : 'Moss 主目录的上级路径不是目录');
      }
      const real = await fsp.realpath(current);
      return path.join(real, ...tail.slice().reverse());
    } catch (err) {
      if (err instanceof MossHomeError) throw err;
      if (err.code !== 'ENOENT') {
        throw new MossHomeError(MOSS_HOME_INVALID, '无法访问 Moss 主目录');
      }
      const parent = path.dirname(current);
      if (parent === current) {
        throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录路径无效');
      }
      tail.push(path.basename(current));
      current = parent;
    }
  }
}

async function assertSafeMossHome(canonical, { homeDir, runtimeDir }) {
  const realRuntime = await fsp.realpath(runtimeDir).catch(() => path.resolve(runtimeDir));
  const realHome = await fsp.realpath(homeDir).catch(() => path.resolve(homeDir));
  if (EXACT_SYSTEM_PATHS.has(canonical)) {
    throw new MossHomeError(MOSS_HOME_INVALID, `不能把系统目录作为 Moss 主目录：${canonical}`);
  }
  for (const systemPath of SYSTEM_PATHS) {
    if (within(systemPath, canonical)) {
      throw new MossHomeError(MOSS_HOME_INVALID, `不能把系统目录作为 Moss 主目录：${canonical}`);
    }
  }
  // mossHome 不能是用户 home 本身或其祖先（否则文件面板会以整个 home 为根）。
  if (within(canonical, realHome)) {
    throw new MossHomeError(MOSS_HOME_INVALID,
      `Moss 主目录不能是用户主目录或其上级目录：${canonical}`);
  }
  // runtimeDir 保存凭据和配置，不能与 Moss 主目录互相包含。
  if (within(canonical, realRuntime) || within(realRuntime, canonical)) {
    throw new MossHomeError(MOSS_HOME_INVALID,
      `Moss 主目录不能与节点运行目录重叠：${canonical}`);
  }
}

async function assertUsableDirectory(real) {
  const entries = await fsp.readdir(real, { withFileTypes: true });
  if (entries.every(entry => entry.name === '.DS_Store')) return;
  const projects = entries.find(entry => entry.name === 'projects');
  if (projects && projects.isDirectory() && !projects.isSymbolicLink()) return;
  throw new MossHomeError(MOSS_HOME_NOT_EMPTY,
    'Moss 主目录必须为空，或已是 Moss 主目录（包含 projects/ 目录）');
}

async function resolveMossHome(raw, { homeDir, runtimeDir, allowCreate }) {
  const requested = expandHome(raw, homeDir);
  const canonical = await canonicalizeTarget(requested);
  await assertSafeMossHome(canonical, { homeDir, runtimeDir });
  let exists = true;
  try {
    const stat = await fsp.stat(canonical);
    if (!stat.isDirectory()) {
      throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录不是目录');
    }
  } catch (err) {
    if (err instanceof MossHomeError) throw err;
    if (err.code !== 'ENOENT') {
      throw new MossHomeError(MOSS_HOME_INVALID, '无法访问 Moss 主目录');
    }
    exists = false;
  }
  if (!exists) {
    if (!allowCreate) {
      throw new MossHomeError(MOSS_HOME_MISSING,
        `Moss 主目录不存在：${canonical}。节点已设置过主目录，不会自动重建；如需变更请撤销节点后重新配对`);
    }
    try {
      await fsp.mkdir(requested, { recursive: true, mode: 0o755 });
    } catch (err) {
      throw new MossHomeError(MOSS_HOME_INVALID, `无法创建 Moss 主目录：${err.message}`);
    }
  }
  let real;
  try {
    real = await fsp.realpath(requested);
    const stat = await fsp.stat(real);
    if (!stat.isDirectory()) {
      throw new MossHomeError(MOSS_HOME_INVALID, 'Moss 主目录不是目录');
    }
  } catch (err) {
    if (err instanceof MossHomeError) throw err;
    throw new MossHomeError(MOSS_HOME_INVALID, '无法访问 Moss 主目录');
  }
  await assertSafeMossHome(real, { homeDir, runtimeDir });
  try {
    await fsp.access(real, fs.constants.R_OK | fs.constants.W_OK);
  } catch {
    throw new MossHomeError(MOSS_HOME_INVALID, `Moss 主目录不可读写：${real}`);
  }
  await assertUsableDirectory(real);
  return real;
}

async function requestedCanonical(raw, { homeDir, runtimeDir }) {
  const requested = expandHome(raw, homeDir);
  const canonical = await canonicalizeTarget(requested);
  await assertSafeMossHome(canonical, { homeDir, runtimeDir });
  return canonical;
}

export async function loadConfig(runtimeDir, overrides = {}, options = {}) {
  await ensureRuntimeDir(runtimeDir);
  let existing = {};
  try {
    existing = JSON.parse(await fsp.readFile(configPath(runtimeDir), 'utf8'));
  } catch (err) {
    if (err.code !== 'ENOENT') throw new Error('config.json 无法读取');
  }
  const hasExplicitHome = overrides.mossHome !== undefined && overrides.mossHome !== null;
  if (hasExplicitHome
      && (typeof overrides.mossHome !== 'string' || overrides.mossHome.trim() === '')) {
    throw new MossHomeError(MOSS_HOME_INVALID, '--moss-home 需要一个目录路径');
  }
  const explicitHome = hasExplicitHome ? overrides.mossHome : null;
  const existingHome = typeof existing.mossHome === 'string' && existing.mossHome.trim() !== ''
    ? existing.mossHome : null;
  const homeDir = options.homeDir || os.homedir();
  const paired = options.paired === true;
  let realHome;

  if (paired) {
    if (!existingHome) {
      throw new MossHomeError(MOSS_HOME_FIXED,
        '节点已配对但 config.json 缺少 mossHome；如需重新配置请先撤销节点并重新配对');
    }
    realHome = await resolveMossHome(existingHome, {
      homeDir, runtimeDir, allowCreate: false,
    });
    if (explicitHome) {
      const requested = await requestedCanonical(explicitHome, { homeDir, runtimeDir });
      if (requested !== realHome) {
        throw new MossHomeError(MOSS_HOME_FIXED,
          `节点已配对，Moss 主目录固定为 ${realHome}，不能改为 ${requested}；如需变更请先撤销节点并重新配对`);
      }
    }
  } else {
    let raw = explicitHome || existingHome;
    const allowCreate = Boolean(explicitHome || !existingHome);
    if (!raw) {
      const fallback = defaultMossHome(process.env, homeDir);
      if (typeof options.promptMossHome === 'function') {
        const answer = await options.promptMossHome(fallback);
        raw = typeof answer === 'string' && answer.trim() !== '' ? answer.trim() : fallback;
      } else {
        raw = fallback;
      }
    }
    realHome = await resolveMossHome(raw, { homeDir, runtimeDir, allowCreate });
  }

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
