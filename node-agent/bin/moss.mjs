#!/usr/bin/env node
// Moss CLI：`moss node` 启动本地节点；`moss node status` 查看本地状态（不打印 token）。
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline/promises';
import { defaultRuntimeDir, loadConfig, acquireLock, configPath } from '../src/config.mjs';
import { loadCredentials, credentialsPath } from '../src/credentials.mjs';
import { openNodeAgent } from '../src/node-agent.mjs';

function parseArgs(argv) {
  const args = { _: [] };
  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    if (!token.startsWith('--')) {
      args._.push(token);
      continue;
    }
    const eq = token.indexOf('=');
    if (eq > 2) {
      args[token.slice(2, eq)] = token.slice(eq + 1);
      continue;
    }
    const key = token.slice(2);
    if (['foreground'].includes(key)) {
      args[key] = true;
      continue;
    }
    const next = argv[i + 1];
    if (next === undefined || next.startsWith('--')) {
      args[key] = true;
    } else {
      args[key] = next;
      i += 1;
    }
  }
  return args;
}

function logger(entry) {
  // 只输出非敏感字段；调用方保证不传 token/prompt/文件内容。
  const safe = { time: new Date().toISOString(), ...entry };
  for (const key of Object.keys(safe)) {
    if (/token|cookie|pairing|secret|prompt/iu.test(key)) delete safe[key];
  }
  try { process.stderr.write(JSON.stringify(safe) + '\n'); } catch { /* ignore */ }
}

function promptHidden(question) {
  return new Promise((resolve) => {
    if (!process.stdin.isTTY) {
      let data = '';
      process.stdin.setEncoding('utf8');
      process.stdin.on('data', (chunk) => {
        data += chunk;
        const idx = data.indexOf('\n');
        if (idx >= 0) {
          process.stdin.pause();
          resolve(data.slice(0, idx).trim());
        }
      });
      process.stdin.resume();
      return;
    }
    process.stderr.write(question);
    process.stdin.setRawMode(true);
    process.stdin.resume();
    process.stdin.setEncoding('utf8');
    let value = '';
    const cleanup = () => {
      process.stdin.setRawMode(false);
      process.stdin.pause();
      process.stdin.removeListener('data', onData);
      process.stderr.write('\n');
    };
    const onData = (chunk) => {
      for (const ch of chunk) {
        if (ch === '\u0003') {
          cleanup();
          process.exit(130);
        } else if (ch === '\r' || ch === '\n') {
          cleanup();
          resolve(value.trim());
          return;
        } else if (ch === '\u007f') {
          value = value.slice(0, -1);
        } else {
          value += ch;
        }
      }
    };
    process.stdin.on('data', onData);
  });
}

async function promptVisible(question) {
  const rl = readline.createInterface({
    input: process.stdin,
    output: process.stderr,
    terminal: Boolean(process.stdin.isTTY),
  });
  try {
    return (await rl.question(question)).trim();
  } finally {
    rl.close();
  }
}

async function statusCommand(args) {
  const runtimeDir = args['runtime-dir'] || defaultRuntimeDir();
  let config = null;
  try { config = JSON.parse(fs.readFileSync(configPath(runtimeDir), 'utf8')); } catch { /* ignore */ }
  let pair = null;
  try {
    const creds = await loadCredentials(runtimeDir);
    if (creds) {
      pair = { paired: true, nodeId: creds.nodeId, portalUrl: creds.portalUrl, pairedAt: creds.pairedAt };
    }
  } catch (error) {
    pair = { paired: false, error: error.message };
  }
  const lockPath = path.join(runtimeDir, 'run', 'node.lock');
  let running = false;
  if (fs.existsSync(lockPath)) {
    try {
      const lock = JSON.parse(fs.readFileSync(lockPath, 'utf8'));
      process.kill(lock.pid, 0);
      running = true;
    } catch { /* stale */ }
  }
  process.stdout.write(JSON.stringify({
    runtimeDir,
    config,
    pairing: pair ?? { paired: false },
    credentialsFile: fs.existsSync(credentialsPath(runtimeDir)),
    running,
  }, null, 2) + '\n');
}

async function runNode(args) {
  if (args._[0] === 'status') {
    await statusCommand(args);
    return;
  }
  const runtimeDir = args['runtime-dir'] || defaultRuntimeDir();
  let lock;
  try {
    lock = await acquireLock(runtimeDir);
  } catch (error) {
    logger({ type: 'lock_failed', message: error.message });
    process.exit(1);
  }
  try {
    const credentials = await loadCredentials(runtimeDir);
    let pairingCode = typeof args['pairing-code'] === 'string' ? args['pairing-code'] : null;
    if (!credentials && !pairingCode) {
      if (process.stdin.isTTY) {
        pairingCode = await promptHidden('请输入 Moss 配对码: ');
      }
      if (!pairingCode) {
        logger({ type: 'missing_pairing_code' });
        process.exit(2);
      }
    }
    const homeDir = os.homedir();
    const config = await loadConfig(runtimeDir, {
      mossHome: args['moss-home'],
      portalUrl: args['portal-url'],
      dshBinary: args['dsh-bin'],
      profile: args.profile,
    }, {
      paired: Boolean(credentials),
      promptMossHome: !credentials && process.stdin.isTTY
        ? async (fallback) => {
          const shown = fallback.startsWith(homeDir + path.sep)
            ? `~${fallback.slice(homeDir.length)}` : fallback;
          return promptVisible(`Moss 主目录（默认 ${shown}，回车使用默认）: `);
        }
        : undefined,
    });
    const portalUrl = args['portal-url'] || credentials?.portalUrl || config.portalUrl;
    if (!portalUrl) {
      logger({ type: 'missing_portal_url' });
      process.exit(2);
    }
    const agent = await openNodeAgent({
      runtimeDir,
      config,
      credentials,
      portalUrl,
      pairingCode,
      nodeName: args.name || config.nodeName,
      logger,
    });
    const keepAlive = setInterval(() => {}, 60_000);
    let stopping = false;
    const shutdown = async (signal) => {
      if (stopping) return;
      stopping = true;
      logger({ type: 'shutdown', signal });
      clearInterval(keepAlive);
      try { await agent.stop(); } catch { /* ignore */ }
      lock.release();
      process.exit(0);
    };
    process.on('SIGINT', () => { void shutdown('SIGINT'); });
    process.on('SIGTERM', () => { void shutdown('SIGTERM'); });
  } catch (error) {
    logger({ type: 'node_start_failed', code: error?.code, message: error?.message });
    lock.release();
    process.exit(1);
  }
}

const argv = process.argv.slice(2);
if (argv[0] !== 'node') {
  process.stderr.write('usage: moss node [--portal-url <url>] [--moss-home <path>]（首次运行默认 ~/Moss，可在终端提示中配置） [--runtime-dir <path>] [--dsh-bin <path>] [--profile <name>] [--pairing-code <code>] [--foreground]\n');
  process.exit(2);
}
void runNode(parseArgs(argv.slice(1)));
