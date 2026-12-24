// 本地凭据 credentials.json（0600）；拒绝 group/other 可读；不入日志。
import fsp from 'node:fs/promises';
import fs from 'node:fs';
import path from 'node:path';

export function credentialsPath(runtimeDir) {
  return path.join(runtimeDir, 'credentials.json');
}

export function validatePermissions(filePath, mode) {
  if ((mode & 0o077) !== 0) {
    throw new Error(`凭据文件权限过宽（${(mode & 0o777).toString(8)}），必须为 600`);
  }
}

export async function loadCredentials(runtimeDir) {
  const file = credentialsPath(runtimeDir);
  let stat;
  try {
    stat = await fsp.stat(file);
  } catch (err) {
    if (err.code === 'ENOENT') return null;
    throw err;
  }
  validatePermissions(file, stat.mode);
  const data = JSON.parse(await fsp.readFile(file, 'utf8'));
  if (!data.nodeId || !data.nodeToken || !data.portalUrl) {
    throw new Error('credentials.json 内容不完整');
  }
  return data;
}

export async function saveCredentials(runtimeDir, credentials) {
  const file = credentialsPath(runtimeDir);
  await fsp.writeFile(file, JSON.stringify(credentials, null, 2) + '\n', { mode: 0o600 });
  await fsp.chmod(file, 0o600);
}

export function hasCredentialsSync(runtimeDir) {
  return fs.existsSync(credentialsPath(runtimeDir));
}
