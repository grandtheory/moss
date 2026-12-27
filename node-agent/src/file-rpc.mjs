// 只读本地文件 RPC（file.list / file.download.open / cancel），路径由 realpath + lstat 裁决。
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import { resolveInsideProject, ProjectDirError } from './project-dirs.mjs';

const MAX_ENTRIES = 1000;
const CHUNK = 64 * 1024;

function errorPayload(frame, code, message, type = 'file.list.result') {
  return {
    type,
    requestId: frame.requestId,
    ok: false,
    errorCode: code,
    code,
    message,
  };
}

function mapError(err) {
  if (err instanceof ProjectDirError) {
    return { code: err.code, message: err.message };
  }
  if (err?.code === 'E_FILE_NOT_FOUND' || err?.code === 'ENOENT') {
    return { code: 'E_FILE_NOT_FOUND', message: '文件不存在' };
  }
  if (err?.code === 'E_PERMISSION' || err?.code === 'EACCES' || err?.code === 'EPERM') {
    return { code: 'E_PERMISSION', message: '无权限访问' };
  }
  return { code: 'E_FILE_FAILED', message: '无法读取文件' };
}

export function createFileRpc({ getMossHome, send, logger = () => {} }) {
  const downloads = new Map();

  async function handleList(frame) {
    try {
      const resolved = await resolveInsideProject({
        mossHome: getMossHome(),
        projectDir: frame.projectDir,
        relPath: frame.path || '',
      });
      let entries;
      if (resolved.relative === '') {
        entries = await fsp.readdir(resolved.target, { withFileTypes: true });
      } else {
        const stat = await fsp.lstat(resolved.target);
        if (!stat.isDirectory()) throw new ProjectDirError('E_NOT_DIRECTORY', '路径不是目录');
        entries = await fsp.readdir(resolved.target, { withFileTypes: true });
      }
      if (entries.length > MAX_ENTRIES) {
        send(errorPayload(frame, 'E_FILE_TOO_MANY', '目录项过多，请进入子目录查看'));
        return true;
      }
      const result = [];
      for (const entry of entries.sort((a, b) => a.name.localeCompare(b.name))) {
        const full = `${resolved.target}/${entry.name}`;
        let stat;
        try {
          stat = await fsp.lstat(full);
        } catch {
          continue;
        }
        if (stat.isSymbolicLink()) continue;
        if (stat.isDirectory()) {
          result.push({ name: entry.name, kind: 'dir' });
        } else if (stat.isFile()) {
          result.push({
            name: entry.name,
            kind: 'file',
            size: stat.size,
            mtime: stat.mtime.toISOString(),
          });
        }
      }
      send({
        type: 'file.list.result',
        requestId: frame.requestId,
        ok: true,
        path: resolved.relative,
        entries: result,
      });
    } catch (err) {
      const mapped = mapError(err);
      send(errorPayload(frame, mapped.code, mapped.message));
    }
    return true;
  }

  function handleDownloadOpen(frame) {
    download(frame).catch((err) => {
      logger({ type: 'file_download_error', code: mapError(err).code });
    });
    return true;
  }

  async function download(frame) {
    const requestId = frame.requestId;
    try {
      const resolved = await resolveInsideProject({
        mossHome: getMossHome(),
        projectDir: frame.projectDir,
        relPath: frame.path || '',
      });
      if (resolved.relative === '') {
        throw new ProjectDirError('E_FILE_NOT_REGULAR', '不能下载项目根目录');
      }
      const stat = await fsp.lstat(resolved.target);
      if (stat.isSymbolicLink()) {
        throw new ProjectDirError('E_FILE_NOT_REGULAR', '不能下载符号链接');
      }
      if (!stat.isFile()) {
        throw new ProjectDirError('E_FILE_NOT_REGULAR', '只能下载普通文件');
      }
      const stream = fs.createReadStream(resolved.target, { highWaterMark: CHUNK });
      let aborted = false;
      downloads.set(requestId, () => { aborted = true; stream.destroy(); });
      let seq = 0;
      let total = 0;
      for await (const chunk of stream) {
        if (aborted) return;
        send({
          type: 'file.download.chunk',
          requestId,
          seq: seq++,
          dataBase64: chunk.toString('base64'),
          last: false,
        });
        total += chunk.length;
      }
      if (aborted) return;
      send({ type: 'file.download.end', requestId, size: total });
    } catch (err) {
      const mapped = mapError(err);
      send({
        type: 'file.download.error',
        requestId,
        code: mapped.code,
        message: mapped.message,
      });
    } finally {
      downloads.delete(requestId);
    }
  }

  function cancel(requestId) {
    const abort = downloads.get(requestId);
    if (abort) {
      abort();
      downloads.delete(requestId);
    }
  }

  return {
    async handle(frame) {
      if (frame.type === 'file.list') return handleList(frame);
      if (frame.type === 'file.download.open') return handleDownloadOpen(frame);
      if (frame.type === 'file.download.cancel') {
        cancel(frame.requestId);
        return true;
      }
      return false;
    },
    cancel,
  };
}
