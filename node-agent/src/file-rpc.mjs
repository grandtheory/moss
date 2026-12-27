// 只读本地文件 RPC（DSH workspaceFiles 形状）；路径由 realpath + lstat 裁决，无写入面。
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { resolveInsideProject, ProjectDirError, validateRelative, TRAVERSAL } from './project-dirs.mjs';

const MAX_ENTRIES = 1000;
const MAX_LINES = 2000;
const MAX_TEXT_PAGE_BYTES = 512 * 1024;
const MAX_TEXT_FILE_BYTES = 16 * 1024 * 1024;
const MAX_BYTES = 8 * 1024 * 1024;
const CHUNK = 256 * 1024;
const MAX_SEARCH_FILES = 10_000;
const MAX_SEARCH_VISITS = 20_000;
const MAX_SEARCH_RESULTS = 500;

function fsError(code, message, details = {}) {
  return { code, message, details };
}

function mapError(err, relPath = '') {
  if (err instanceof ProjectDirError) {
    switch (err.code) {
      case TRAVERSAL:
      case 'E_PROJECT_DIR_SYMLINK':
      case 'E_PROJECT_DIR_OUTSIDE_HOME':
      case 'E_PROJECT_DIR_ABSOLUTE':
        return fsError('workspace-file/outside-workspace', '路径超出项目目录', { path: relPath });
      case 'E_PROJECT_DIR_NOT_DIRECTORY':
        return fsError('workspace-file/not-directory', '路径不是目录', { path: relPath, kind: 'file' });
      default:
        return fsError('workspace-file/not-found', '路径不存在', { path: relPath });
    }
  }
  if (err?.code === 'E_FILE_NOT_FOUND' || err?.code === 'ENOENT') {
    return fsError('workspace-file/not-found', '文件不存在', { path: relPath });
  }
  if (err?.code === 'E_PERMISSION' || err?.code === 'EACCES' || err?.code === 'EPERM') {
    return fsError('workspace-file/not-found', '无法访问路径', { path: relPath });
  }
  if (err?.code === 'E_NOT_TEXT') {
    return fsError('workspace-file/not-text', '文件不是文本', { path: relPath });
  }
  if (err?.code === 'E_TOO_LARGE') {
    return fsError('workspace-file/too-large', '文件读取超出上限', { path: relPath, limit: err.limit || 0 });
  }
  if (err?.code === 'E_NOT_REGULAR') {
    return fsError('workspace-file/not-regular-file', '路径不是普通文件', {
      path: relPath, kind: err.kind || 'other',
    });
  }
  if (err?.code === 'E_NOT_DIRECTORY') {
    return fsError('workspace-file/not-directory', '路径不是目录', { path: relPath, kind: 'file' });
  }
  return fsError('workspace-file/not-found', '无法读取路径', { path: relPath });
}

function cleanRel(raw) {
  if (raw == null) return '';
  const value = String(raw).trim();
  if (value === '' || value === '.') return '';
  if (value.includes('\0') || value.includes('\\')) {
    throw new ProjectDirError(TRAVERSAL, '路径不合法');
  }
  if (value.startsWith('/') || /^[A-Za-z]:/.test(value)) {
    throw new ProjectDirError('E_PROJECT_DIR_ABSOLUTE', '路径必须是项目内相对路径');
  }
  const segments = value.replace(/\/+$/u, '').split('/');
  for (const segment of segments) {
    if (segment === '' || segment === '.' || segment === '..') {
      throw new ProjectDirError(TRAVERSAL, '路径越界');
    }
  }
  return segments.join('/');
}

function entryType(stat) {
  if (stat.isDirectory()) return 'directory';
  if (stat.isFile()) return 'file';
  return 'other';
}

function versionOf(stat) {
  return `${stat.size}:${Math.trunc(stat.mtimeMs)}`;
}

function statPayload(absolutePath, stat) {
  const out = { absolutePath, version: versionOf(stat) };
  if (stat.isFile()) out.bytes = stat.size;
  return out;
}

async function resolveRoot(getContext) {
  const ctx = getContext();
  if (!ctx || !ctx.mossHome || !ctx.projectDir) {
    throw new ProjectDirError('E_PROJECT_DIR_INVALID', '项目目录不存在');
  }
  const resolved = await resolveInsideProject({
    mossHome: ctx.mossHome,
    projectDir: ctx.projectDir,
    relPath: '',
  });
  return { ...ctx, root: resolved.projectRoot };
}

async function resolveTarget(context, relPath) {
  const cleaned = cleanRel(relPath);
  const resolved = await resolveInsideProject({
    mossHome: context.mossHome,
    projectDir: context.projectDir,
    relPath: cleaned,
  });
  return { ...resolved, relative: cleaned };
}

async function listResult(context, relPath) {
  const target = await resolveTarget(context, relPath);
  let stat;
  try {
    stat = await fsp.lstat(target.target);
  } catch (err) {
    throw mapError(err, target.relative);
  }
  if (stat.isSymbolicLink()) {
    throw fsError('workspace-file/outside-workspace', '路径包含符号链接', { path: target.relative });
  }
  if (!stat.isDirectory()) {
    throw fsError('workspace-file/not-directory', '路径不是目录', {
      path: target.relative, kind: stat.isFile() ? 'file' : 'other',
    });
  }
  const names = await fsp.readdir(target.target);
  names.sort((a, b) => a.localeCompare(b));
  const truncated = names.length > MAX_ENTRIES;
  const entries = [];
  for (const name of names.slice(0, MAX_ENTRIES)) {
    let child;
    try {
      child = await fsp.lstat(path.join(target.target, name));
    } catch {
      continue;
    }
    if (child.isSymbolicLink()) {
      entries.push({ name, type: 'other' });
    } else if (child.isDirectory()) {
      entries.push({ name, type: 'directory' });
    } else if (child.isFile()) {
      entries.push({ name, type: 'file', size: child.size });
    } else {
      entries.push({ name, type: 'other' });
    }
  }
  return { path: target.relative, entries, truncated };
}

async function statFile(context, relPath) {
  const target = await resolveTarget(context, relPath);
  if (target.relative === '') {
    const stat = await fsp.lstat(target.target);
    return statPayload(target.target, stat);
  }
  const stat = await fsp.lstat(target.target);
  if (stat.isSymbolicLink()) {
    throw fsError('workspace-file/outside-workspace', '路径包含符号链接', { path: target.relative });
  }
  return statPayload(target.target, stat);
}

async function readRegularFile(context, relPath) {
  const target = await resolveTarget(context, relPath);
  if (target.relative === '') {
    throw fsError('workspace-file/not-regular-file', '路径不是普通文件', {
      path: '', kind: 'directory',
    });
  }
  const stat = await fsp.lstat(target.target);
  if (stat.isSymbolicLink()) {
    throw fsError('workspace-file/outside-workspace', '路径包含符号链接', { path: target.relative });
  }
  if (!stat.isFile()) {
    throw fsError('workspace-file/not-regular-file', '路径不是普通文件', {
      path: target.relative,
      kind: stat.isDirectory() ? 'directory' : 'other',
    });
  }
  return { target, stat };
}

function decodeUtf8(buffer, relPath) {
  if (buffer.includes(0)) {
    throw fsError('workspace-file/not-text', '文件包含 NUL 字节', { path: relPath });
  }
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(buffer);
  } catch {
    throw fsError('workspace-file/not-text', '文件不是 UTF-8 文本', { path: relPath });
  }
}

async function readText(context, relPath, range = {}) {
  const { target, stat } = await readRegularFile(context, relPath);
  if (stat.size > MAX_TEXT_FILE_BYTES) {
    throw fsError('workspace-file/too-large', '文件超出文本读取上限', {
      path: target.relative, limit: MAX_TEXT_PAGE_BYTES,
    });
  }
  const buf = await fsp.readFile(target.target);
  const text = decodeUtf8(buf, target.relative);
  const allLines = text === '' ? [] : text.split('\n');
  if (text.endsWith('\n') && allLines.length > 0) allLines.pop();
  let offset = Number.isInteger(range.offset) && range.offset >= 1 ? range.offset : 1;
  let limit = Number.isInteger(range.limit) && range.limit > 0 ? Math.min(range.limit, MAX_LINES) : MAX_LINES;
  const start = offset - 1;
  const slice = start >= allLines.length ? [] : allLines.slice(start, start + limit);
  let page = slice.join('\n');
  let lines = slice.length;
  while (Buffer.byteLength(page, 'utf8') > MAX_TEXT_PAGE_BYTES && lines > 0) {
    lines -= 1;
    page = slice.slice(0, lines).join('\n');
  }
  const eof = start + lines >= allLines.length;
  return {
    ...statPayload(target.target, stat),
    offset,
    text: page,
    lines,
    eof,
  };
}

async function search(context, request = {}) {
  const query = typeof request.query === 'string' ? request.query.trim() : '';
  if (query === '') {
    throw fsError('workspace-file/search-failed', '搜索词为空');
  }
  const needle = query.toLowerCase();
  const includeHidden = request.includeHidden === true;
  const excluded = new Set(
    Array.isArray(request.excludedPaths)
      ? request.excludedPaths.filter((v) => typeof v === 'string' && v !== '')
      : [],
  );
  const matchedFiles = new Set();
  let visits = 0;
  let files = 0;
  let incomplete = false;
  let truncated = false;
  const stack = [''];
  while (stack.length > 0) {
    const rel = stack.pop();
    if (visits >= MAX_SEARCH_VISITS) {
      incomplete = true;
      break;
    }
    visits += 1;
    let names;
    try {
      names = await fsp.readdir(path.join(context.root, rel), { withFileTypes: true });
    } catch {
      incomplete = true;
      continue;
    }
    names.sort((a, b) => a.name.localeCompare(b.name));
    for (const item of names) {
      const childRel = rel === '' ? item.name : `${rel}/${item.name}`;
      if (item.name === '.git') continue;
      if (!includeHidden && item.name.startsWith('.')) continue;
      if (excluded.has(item.name) || excluded.has(childRel)) continue;
      let stat;
      try {
        stat = await fsp.lstat(path.join(context.root, childRel));
      } catch {
        continue;
      }
      if (stat.isSymbolicLink()) continue;
      if (stat.isDirectory()) {
        stack.push(childRel);
        continue;
      }
      if (!stat.isFile()) continue;
      files += 1;
      if (files > MAX_SEARCH_FILES) {
        incomplete = true;
        break;
      }
      const target = query.includes('/') ? childRel.toLowerCase() : item.name.toLowerCase();
      if (target.includes(needle)) {
        matchedFiles.add(childRel);
        if (matchedFiles.size > MAX_SEARCH_RESULTS) {
          truncated = true;
          break;
        }
      }
    }
    if (incomplete || truncated) break;
  }
  const paths = new Set(matchedFiles);
  for (const file of matchedFiles) {
    const parts = file.split('/');
    for (let i = 1; i < parts.length; i += 1) {
      paths.add(parts.slice(0, i).join('/'));
    }
  }
  const matches = [...paths]
    .sort((a, b) => {
      const depth = a.split('/').length - b.split('/').length;
      return depth !== 0 ? depth : a.localeCompare(b);
    })
    .slice(0, MAX_SEARCH_RESULTS)
    .map((p) => ({
      path: p,
      type: matchedFiles.has(p) ? 'file' : 'directory',
    }));
  return { matches, truncated, incomplete };
}

export function createFileRpc({ getContext, send, logger = () => {} }) {
  const streams = new Map(); // streamId -> { cancelled, handle? }

  function sendError(requestId, error) {
    send({ type: 'local.file.result', requestId, result: { ok: false, error } });
  }

  async function handleRpc(frame) {
    const { requestId, method } = frame;
    const params = frame.params && typeof frame.params === 'object' ? frame.params : {};
    try {
      const base = await resolveRoot(() => getContext(frame.sessionId, frame.projectDir));
      if (method === 'list') {
        const result = await listResult(base, params.path);
        send({ type: 'local.file.result', requestId, result: { ok: true, value: result } });
        logger({ type: 'file_rpc', method, code: 'ok', entries: result.entries.length });
        return;
      }
      if (method === 'stat') {
        const result = await statFile(base, params.path);
        send({ type: 'local.file.result', requestId, result: { ok: true, value: result } });
        logger({ type: 'file_rpc', method, code: 'ok' });
        return;
      }
      if (method === 'read') {
        const result = await readText(base, params.path, params.range || params);
        send({ type: 'local.file.result', requestId, result: { ok: true, value: result } });
        logger({ type: 'file_rpc', method, code: 'ok', bytes: Buffer.byteLength(result.text, 'utf8') });
        return;
      }
      if (method === 'search') {
        const result = await search(base, params.request || params);
        send({ type: 'local.file.result', requestId, result: { ok: true, value: result } });
        logger({ type: 'file_rpc', method, code: 'ok', matches: result.matches.length });
        return;
      }
      sendError(requestId, fsError('workspace-file/not-found', '不支持的文件操作'));
    } catch (err) {
      const mapped = err && err.code && String(err.code).startsWith('workspace-file/')
        ? err
        : mapError(err, typeof params.path === 'string' ? params.path : '');
      sendError(requestId, mapped);
      logger({ type: 'file_rpc', method, code: mapped.code });
    }
  }

  async function handleReadBytesOpen(frame) {
    const streamId = frame.streamId;
    const params = frame.params && typeof frame.params === 'object' ? frame.params : {};
    const state = { cancelled: false };
    streams.set(streamId, state);
    try {
      const base = await resolveRoot(() => getContext(frame.sessionId, frame.projectDir));
      const relPath = params.path;
      const { target, stat } = await readRegularFile(base, relPath);
      let offset = Number.isInteger(params.range?.offset) && params.range.offset >= 0
        ? params.range.offset : 0;
      let length = Number.isInteger(params.range?.length) && params.range.length >= 0
        ? Math.min(params.range.length, MAX_BYTES) : MAX_BYTES;
      if (params.range?.length > MAX_BYTES) {
        throw fsError('workspace-file/too-large', '读取字节超出上限', {
          path: target.relative, limit: MAX_BYTES,
        });
      }
      if (offset > stat.size) offset = stat.size;
      const remaining = Math.min(length, stat.size - offset);
      const handle = await fsp.open(target.target, 'r');
      try {
        let seq = 0;
        let sent = 0;
        const buf = Buffer.alloc(CHUNK);
        while (sent < remaining) {
          if (state.cancelled) return;
          const want = Math.min(CHUNK, remaining - sent);
          const { bytesRead } = await handle.read(buf, 0, want, offset + sent);
          if (bytesRead <= 0) break;
          if (state.cancelled) return;
          send({
            type: 'local.file.chunk',
            streamId,
            seq: seq++,
            offset: offset + sent,
            dataBase64: buf.subarray(0, bytesRead).toString('base64'),
          });
          sent += bytesRead;
        }
        if (state.cancelled) return;
        send({
          type: 'local.file.end',
          streamId,
          stat: statPayload(target.target, stat),
          offset,
          eof: offset + sent >= stat.size,
        });
        logger({ type: 'file_rpc', method: 'readBytes', code: 'ok', bytes: sent });
      } finally {
        await handle.close().catch(() => {});
      }
    } catch (err) {
      if (state.cancelled) return;
      const mapped = err && err.code && String(err.code).startsWith('workspace-file/')
        ? err
        : mapError(err, typeof params.path === 'string' ? params.path : '');
      send({ type: 'local.file.error', streamId, error: mapped });
      logger({ type: 'file_rpc', method: 'readBytes', code: mapped.code });
    } finally {
      streams.delete(streamId);
    }
  }

  function cancel(streamId) {
    const state = streams.get(streamId);
    if (state) {
      state.cancelled = true;
      streams.delete(streamId);
    }
  }

  return {
    async handle(frame) {
      if (frame.type === 'local.file.rpc') {
        await handleRpc(frame);
        return true;
      }
      if (frame.type === 'local.file.readBytes.open') {
        handleReadBytesOpen(frame).catch((err) => {
          logger({ type: 'file_rpc', method: 'readBytes', code: mapError(err).code });
        });
        return true;
      }
      if (frame.type === 'local.file.cancel') {
        cancel(frame.streamId);
        return true;
      }
      return false;
    },
    cancel,
    stop() {
      for (const state of streams.values()) state.cancelled = true;
      streams.clear();
    },
  };
}
