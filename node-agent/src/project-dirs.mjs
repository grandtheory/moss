// 本地项目相对目录规则与原子创建；与 core ProjectDirRules 共用同一投影，Node 为最终裁决。
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';

export const PROJECTS = 'projects';
export const SLUG_MAX_CODE_POINTS = 40;
export const MAX_PATH_CODE_POINTS = 255;
export const MAX_SEGMENTS = 8;
export const INVALID = 'E_PROJECT_DIR_INVALID';
export const ABSOLUTE = 'E_PROJECT_DIR_ABSOLUTE';
export const TRAVERSAL = 'E_PROJECT_DIR_TRAVERSAL';
export const OUTSIDE_HOME = 'E_PROJECT_DIR_OUTSIDE_HOME';
export const SYMLINK = 'E_PROJECT_DIR_SYMLINK';
export const NOT_DIRECTORY = 'E_PROJECT_DIR_NOT_DIRECTORY';
export const IN_USE = 'E_PROJECT_DIR_IN_USE';
export const CREATE_FAILED = 'E_PROJECT_DIR_CREATE_FAILED';
export const CONFLICT = 'E_PROJECT_DIR_CONFLICT';

export function slug(projectName) {
  const source = (projectName == null ? '' : String(projectName)).trim();
  let out = '';
  let lastDash = false;
  let codePoints = 0;
  for (const ch of source) {
    if (codePoints >= SLUG_MAX_CODE_POINTS) break;
    if (/[\p{L}\p{N}]/u.test(ch)) {
      out += ch;
      lastDash = false;
      codePoints += 1;
    } else if (!lastDash && out.length > 0) {
      out += '-';
      lastDash = true;
      codePoints += 1;
    }
  }
  out = out.replace(/-+$/u, '');
  return out.length === 0 ? 'project' : out;
}

export function autoDir(projectName) {
  return `${PROJECTS}/${slug(projectName)}`;
}

export function validateRelative(raw) {
  if (raw == null) return { valid: false, normalized: null, code: INVALID };
  const value = String(raw).trim();
  if (value.length === 0) return { valid: false, normalized: null, code: INVALID };
  for (const ch of value) {
    const code = ch.codePointAt(0);
    if (code === 0 || code < 0x20 || code === 0x7f) {
      return { valid: false, normalized: null, code: INVALID };
    }
  }
  if (value.startsWith('~')) return { valid: false, normalized: null, code: INVALID };
  const slashed = value.replace(/\\/g, '/');
  if (/^[A-Za-z]:/.test(slashed) || slashed.startsWith('/')) {
    return { valid: false, normalized: null, code: ABSOLUTE };
  }
  const segments = slashed.split('/');
  if (segments.length > MAX_SEGMENTS) {
    return { valid: false, normalized: null, code: INVALID };
  }
  for (const segment of segments) {
    if (segment.length === 0) return { valid: false, normalized: null, code: INVALID };
    if (segment === '.' || segment === '..') {
      return { valid: false, normalized: null, code: TRAVERSAL };
    }
  }
  const normalized = segments.join('/');
  if ([...normalized].length > MAX_PATH_CODE_POINTS) {
    return { valid: false, normalized: null, code: INVALID };
  }
  return { valid: true, normalized, code: null };
}

export class ProjectDirError extends Error {
  constructor(code, message) {
    super(message || code);
    this.code = code;
  }
}

async function realHome(mossHome) {
  if (!mossHome || typeof mossHome !== 'string' || !mossHome.startsWith('/')) {
    throw new ProjectDirError(INVALID, 'Moss 主目录必须是绝对路径');
  }
  try {
    const real = await fsp.realpath(mossHome);
    const stat = await fsp.stat(real);
    if (!stat.isDirectory()) throw new ProjectDirError(INVALID, 'Moss 主目录不是目录');
    return real;
  } catch (err) {
    if (err instanceof ProjectDirError) throw err;
    throw new ProjectDirError(INVALID, 'Moss 主目录不存在');
  }
}

function within(home, target) {
  return target === home || target.startsWith(home + path.sep);
}

// 逐段确认目标路径的父链不含符号链接；不存在段允许创建。
async function assertNoSymlinkChain(home, relative) {
  const segments = relative.split('/');
  let current = home;
  for (let i = 0; i < segments.length; i++) {
    const next = path.join(current, segments[i]);
    let stat;
    try {
      stat = await fsp.lstat(next);
    } catch (err) {
      if (err.code === 'ENOENT') {
        // 剩余段不存在，可以安全创建；继续检查下一段仅用于确保相对路径没有奇怪的竞态。
        return { exists: false, target: path.join(home, ...segments) };
      }
      throw new ProjectDirError(CREATE_FAILED, '无法访问项目目录');
    }
    if (stat.isSymbolicLink()) {
      throw new ProjectDirError(SYMLINK, '项目目录不能包含符号链接');
    }
    if (i < segments.length - 1 && !stat.isDirectory()) {
      throw new ProjectDirError(NOT_DIRECTORY, '项目目录路径不是目录');
    }
    if (i === segments.length - 1 && !stat.isDirectory()) {
      throw new ProjectDirError(NOT_DIRECTORY, '同名文件已存在，不能作为项目目录');
    }
    current = next;
  }
  return { exists: true, target: current };
}

export async function validateProjectDir({ mossHome, projectName, requestedDir, auto } = {}) {
  const home = await realHome(mossHome);
  const isAuto = auto !== false && (requestedDir == null || String(requestedDir).trim() === '');
  if (!projectName || String(projectName).trim() === '') {
    return { ok: false, errorCode: INVALID, message: '项目名称不能为空' };
  }
  let base;
  if (isAuto) {
    base = autoDir(String(projectName).trim());
  } else {
    const syntax = validateRelative(requestedDir);
    if (!syntax.valid) {
      return { ok: false, errorCode: syntax.code, message: '项目目录不合法' };
    }
    base = syntax.normalized;
  }
  try {
    const check = await assertNoSymlinkChain(home, base);
    const real = path.join(home, base);
    if (!within(home, real)) {
      return { ok: false, errorCode: OUTSIDE_HOME, message: '项目目录超出 Moss 主目录' };
    }
    return {
      ok: true,
      normalizedDir: isAuto ? null : base,
      predictedDir: base,
      mossHome: home,
    };
  } catch (err) {
    if (err instanceof ProjectDirError) {
      return { ok: false, errorCode: err.code, message: err.message };
    }
    return { ok: false, errorCode: CREATE_FAILED, message: '项目目录校验失败' };
  }
}

async function ensureProjectsDir(home) {
  const projects = path.join(home, PROJECTS);
  try {
    const stat = await fsp.lstat(projects);
    if (stat.isSymbolicLink()) throw new ProjectDirError(SYMLINK, 'projects 不能是符号链接');
    if (!stat.isDirectory()) throw new ProjectDirError(NOT_DIRECTORY, 'projects 不是目录');
    return projects;
  } catch (err) {
    if (err instanceof ProjectDirError) throw err;
    if (err.code !== 'ENOENT') throw new ProjectDirError(CREATE_FAILED, '无法访问 projects');
  }
  try {
    await fsp.mkdir(projects, { mode: 0o700 });
  } catch (err) {
    if (err.code !== 'EEXIST') throw new ProjectDirError(CREATE_FAILED, '无法创建 projects');
  }
  const real = await fsp.realpath(projects);
  if (!within(home, real)) throw new ProjectDirError(OUTSIDE_HOME, 'projects 超出主目录');
  return projects;
}

async function mkdirAtomic(dir) {
  try {
    await fsp.mkdir(dir, { mode: 0o755 });
    return true;
  } catch (err) {
    if (err.code === 'EEXIST') return false;
    throw new ProjectDirError(CREATE_FAILED, '无法创建项目目录');
  }
}

// 自动目录：projects/<slug> 已存在则依次 -2、-3…；Node 最终裁决。
export async function prepareProjectDir({ mossHome, projectName, requestedDir, auto } = {}) {
  const home = await realHome(mossHome);
  if (!projectName || String(projectName).trim() === '') {
    throw new ProjectDirError(INVALID, '项目名称不能为空');
  }
  const isAuto = auto !== false && (requestedDir == null || String(requestedDir).trim() === '');
  if (isAuto) {
    const projects = await ensureProjectsDir(home);
    const base = slug(String(projectName).trim());
    for (let i = 1; i <= 1000; i += 1) {
      const name = i === 1 ? base : `${base}-${i}`;
      const dir = path.join(projects, name);
      const created = await mkdirAtomic(dir);
      if (created) {
        const real = await fsp.realpath(dir);
        if (!within(home, real)) {
          throw new ProjectDirError(OUTSIDE_HOME, '项目目录超出主目录');
        }
        return { projectDir: `${PROJECTS}/${name}`, created: true, mossHome: home };
      }
      const stat = await fsp.lstat(dir);
      if (stat.isSymbolicLink()) throw new ProjectDirError(SYMLINK, '项目目录是符号链接');
      if (!stat.isDirectory()) {
        throw new ProjectDirError(NOT_DIRECTORY, '目录存在同名文件');
      }
    }
    throw new ProjectDirError(CONFLICT, '无法分配项目目录');
  }
  const syntax = validateRelative(requestedDir);
  if (!syntax.valid) throw new ProjectDirError(syntax.code, '项目目录不合法');
  const base = syntax.normalized;
  const check = await assertNoSymlinkChain(home, base);
  if (check.exists) {
    return { projectDir: base, created: false, mossHome: home };
  }
  // 逐段创建，拒绝符号链接竞态。
  const segments = base.split('/');
  let current = home;
  for (const segment of segments) {
    current = path.join(current, segment);
    try {
      const stat = await fsp.lstat(current);
      if (stat.isSymbolicLink()) throw new ProjectDirError(SYMLINK, '项目目录不能包含符号链接');
      if (!stat.isDirectory()) throw new ProjectDirError(NOT_DIRECTORY, '路径不是目录');
    } catch (err) {
      if (err instanceof ProjectDirError) throw err;
      if (err.code !== 'ENOENT') throw new ProjectDirError(CREATE_FAILED, '无法创建项目目录');
      try {
        await fsp.mkdir(current, { mode: 0o755 });
      } catch (mkdirErr) {
        if (mkdirErr.code !== 'EEXIST') {
          throw new ProjectDirError(CREATE_FAILED, '无法创建项目目录');
        }
      }
    }
  }
  const real = await fsp.realpath(path.join(home, base));
  if (!within(home, real)) throw new ProjectDirError(OUTSIDE_HOME, '项目目录超出主目录');
  const stat = await fsp.stat(real);
  if (!stat.isDirectory()) throw new ProjectDirError(NOT_DIRECTORY, '项目目录不是目录');
  return { projectDir: base, created: true, mossHome: home };
}

// 文件 RPC 用：把项目内相对路径解析为真实路径，拒绝越界与符号链接逃逸。
export async function resolveInsideProject({ mossHome, projectDir, relPath }) {
  const home = await realHome(mossHome);
  const project = validateRelative(projectDir);
  if (!project.valid) throw new ProjectDirError(project.code, '项目目录不合法');
  const projectRoot = path.join(home, project.normalized);
  let projectReal;
  try {
    const stat = await fsp.lstat(projectRoot);
    if (stat.isSymbolicLink()) throw new ProjectDirError(SYMLINK, '项目目录是符号链接');
    if (!stat.isDirectory()) throw new ProjectDirError(NOT_DIRECTORY, '项目目录不是目录');
    projectReal = await fsp.realpath(projectRoot);
  } catch (err) {
    if (err instanceof ProjectDirError) throw err;
    throw new ProjectDirError(CREATE_FAILED, '项目目录不存在');
  }
  if (!within(home, projectReal)) throw new ProjectDirError(OUTSIDE_HOME, '项目目录超出主目录');
  const raw = relPath == null ? '' : String(relPath).trim();
  if (raw === '' || raw === '/' || raw === '.') {
    return { home, projectRoot: projectReal, target: projectReal, relative: '' };
  }
  const cleaned = raw.replace(/^\/+/, '').replace(/\/+$/u, '');
  if (cleaned.includes('\0') || cleaned.includes('\\')) {
    throw new ProjectDirError(TRAVERSAL, '路径不合法');
  }
  const segments = cleaned.split('/');
  for (const segment of segments) {
    if (segment === '' || segment === '.' || segment === '..') {
      throw new ProjectDirError(TRAVERSAL, '路径越界');
    }
  }
  // 逐段 lstat 拒绝任意符号链接组件。
  let current = projectReal;
  for (let i = 0; i < segments.length; i += 1) {
    current = path.join(current, segments[i]);
    let stat;
    try {
      stat = await fsp.lstat(current);
    } catch (err) {
      if (err.code === 'ENOENT') {
        const errNotFound = new Error('文件不存在');
        errNotFound.code = 'E_FILE_NOT_FOUND';
        throw errNotFound;
      }
      const errPerm = new Error('无权限访问');
      errPerm.code = 'E_PERMISSION';
      throw errPerm;
    }
    if (stat.isSymbolicLink()) {
      throw new ProjectDirError(TRAVERSAL, '路径包含符号链接');
    }
  }
  const real = await fsp.realpath(current);
  if (!within(projectReal, real)) throw new ProjectDirError(TRAVERSAL, '路径越界');
  return { home, projectRoot: projectReal, target: real, relative: segments.join('/') };
}

export function ensureDirSync(dir, mode = 0o700) {
  fs.mkdirSync(dir, { recursive: true, mode });
  fs.chmodSync(dir, mode);
}
