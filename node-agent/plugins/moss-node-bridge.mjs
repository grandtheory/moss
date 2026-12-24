// DSH Host 插件：作为 Node Agent 与本地 DSH 之间的桥（只走回环 Bridge + Bearer）。
import fs from 'node:fs';
import { join } from 'node:path';

export const name = 'moss-node-bridge';
export const inject = ['workspaceRegistry', 'sessionController'];

let loadedConfig = null;
function bridgeConfig() {
  if (loadedConfig !== null) return loadedConfig;
  const configPath = process.env.MOSS_NODE_BRIDGE_CONFIG || '';
  if (configPath !== '') {
    try {
      const parsed = JSON.parse(fs.readFileSync(configPath, 'utf8'));
      loadedConfig = {
        url: typeof parsed?.url === 'string' ? parsed.url : '',
        token: typeof parsed?.token === 'string' ? parsed.token : '',
      };
      return loadedConfig;
    } catch { /* fall through to env */ }
  }
  loadedConfig = {
    url: process.env.MOSS_NODE_BRIDGE_URL || '',
    token: process.env.MOSS_NODE_BRIDGE_TOKEN || '',
  };
  return loadedConfig;
}
const bridgeUrl = () => bridgeConfig().url.replace(/\/+$/u, '');
const bridgeToken = () => bridgeConfig().token;
const mossHome = () => process.env.MOSS_NODE_MOSS_HOME || '';

function headers() {
  return {
    Authorization: `Bearer ${bridgeToken()}`,
    'Content-Type': 'application/json',
  };
}

async function bridgeFetch(path, options = {}) {
  const response = await fetch(`${bridgeUrl()}${path}`, {
    ...options,
    headers: { ...headers(), ...(options.headers || {}) },
    signal: AbortSignal.timeout(options.timeoutMs || 35_000),
  });
  if (response.status === 204) return null;
  return response.json().catch(() => ({}));
}

function readableText(envelope) {
  const parts = Array.isArray(envelope?.parts) ? envelope.parts : [];
  return parts
    .filter((part) => part && part.type === 'text' && typeof part.text === 'string')
    .map((part) => part.text)
    .join('\n\n');
}

function assistantText(message) {
  if (!message) return undefined;
  if (typeof message.text === 'string') return message.text;
  if (typeof message.content === 'string') return message.content;
  if (Array.isArray(message.content)) {
    const text = message.content
      .filter((part) => part && typeof part.text === 'string')
      .map((part) => part.text)
      .join('');
    return text === '' ? undefined : text;
  }
  if (Array.isArray(message.parts)) {
    const text = message.parts
      .filter((part) => part && typeof part.text === 'string')
      .map((part) => part.text)
      .join('');
    return text === '' ? undefined : text;
  }
  return undefined;
}

export function apply(ctx) {
  if (!bridgeUrl() || !bridgeToken()) {
    ctx.logger?.warn?.('moss-node-bridge: MOSS_NODE_BRIDGE_URL/TOKEN missing; bridge disabled');
    return;
  }
  const pending = new Map(); // sessionId -> 排队中的 Assignment binding（FIFO）
  const activeByTurn = new Map(); // `${sessionId}:${turn}` -> binding
  const lastAssistant = new Map();
  const abortByCommand = new Map();
  let stopped = false;

  function enqueueBinding(sessionId, binding) {
    const list = pending.get(sessionId) || [];
    list.push(binding);
    pending.set(sessionId, list);
  }

  function removeBinding(sessionId, commandId) {
    const list = pending.get(sessionId) || [];
    const next = list.filter(item => item.commandId !== commandId);
    if (next.length === 0) pending.delete(sessionId);
    else pending.set(sessionId, next);
  }

  const postEvent = async (event) => {
    try {
      await bridgeFetch('/bridge/events', {
        method: 'POST',
        body: JSON.stringify(event),
        timeoutMs: 5000,
      });
    } catch (error) {
      ctx.logger?.warn?.(`moss-node-bridge: event post failed: ${error?.message}`);
    }
  };

  const postResult = async (commandId, result) => {
    try {
      await bridgeFetch(`/bridge/results/${encodeURIComponent(commandId)}`, {
        method: 'POST',
        body: JSON.stringify(result),
        timeoutMs: 5000,
      });
    } catch (error) {
      ctx.logger?.warn?.(`moss-node-bridge: result post failed: ${error?.message}`);
    }
  };

  const workspaceRegistry = () => (typeof ctx.get === 'function' ? ctx.get('workspaceRegistry') : ctx.workspaceRegistry);
  const controller = () => (typeof ctx.get === 'function' ? ctx.get('sessionController') : ctx.sessionController);

  async function ensureWorkspace(projectDir, title) {
    const registry = workspaceRegistry();
    if (!registry || typeof registry.create !== 'function') {
      throw Object.assign(new Error('workspaceRegistry 不可用'), { code: 'E_SESSION_CREATE_FAILED' });
    }
    const abs = join(mossHome(), projectDir);
    const entity = await registry.create(abs, title || '项目');
    const workspaceId = entity?.id ?? entity?.workspaceId;
    if (typeof workspaceId !== 'string' || workspaceId === '') {
      throw Object.assign(new Error('工作区没有返回 id'), { code: 'E_SESSION_CREATE_FAILED' });
    }
    return workspaceId;
  }

  async function ensureSession(sessionId, workspaceId) {
    const ctrl = controller();
    if (!ctrl || typeof ctrl.create !== 'function') {
      throw Object.assign(new Error('sessionController 不可用'), { code: 'E_SESSION_CREATE_FAILED' });
    }
    try {
      const created = await ctrl.create({ workspaceId, sessionId });
      return { created: true, sessionId: created?.sessionId ?? sessionId };
    } catch (error) {
      const message = error?.message ?? String(error);
      const code = String(error?.code ?? '');
      if (/already exists|already created|already present|已存在|重复创建/u.test(message)
          || /exists|duplicate/iu.test(code)) {
        return { created: false, sessionId };
      }
      throw Object.assign(new Error(message), { code: 'E_SESSION_CREATE_FAILED' });
    }
  }

  async function handleSessionEnsure(payload) {
    const workspaceId = await ensureWorkspace(payload.projectDir, payload.projectTitle);
    const ensured = await ensureSession(payload.sessionId, workspaceId);
    return {
      ok: true,
      sessionId: ensured.sessionId,
      created: ensured.created,
    };
  }

  async function handleAssignmentDispatch(payload) {
    const binding = {
      commandId: payload.commandId,
      assignmentId: payload.assignmentId,
      requestId: payload.requestId,
      messageId: payload.messageId,
      sessionId: payload.sessionId,
    };
    const workspaceId = await ensureWorkspace(payload.projectDir, payload.projectTitle);
    if (payload.createSession === true) {
      await ensureSession(payload.sessionId, workspaceId);
    }
    const ctrl = controller();
    if (!ctrl || typeof ctrl.prompt !== 'function') {
      throw Object.assign(new Error('sessionController.prompt 不可用'), { code: 'E_SESSION_NOT_FOUND' });
    }
    enqueueBinding(payload.sessionId, binding);
    const abort = new AbortController();
    abortByCommand.set(payload.commandId, abort);
    try {
      await ctrl.prompt({
        sessionId: payload.sessionId,
        requestId: payload.requestId,
        mode: 'queue',
        content: readableText(payload.envelope),
      }, abort.signal);
    } catch (error) {
      removeBinding(payload.sessionId, payload.commandId);
      throw error;
    } finally {
      abortByCommand.delete(payload.commandId);
    }
  }

  async function pollLoop() {
    // 首次注册 hostReady；失败时退避重试。
    while (!stopped) {
      try {
        await bridgeFetch('/bridge/ready', {
          method: 'POST',
          body: JSON.stringify({ hostReady: true }),
          timeoutMs: 5000,
        });
        break;
      } catch {
        await new Promise((resolve) => setTimeout(resolve, 1000));
      }
    }
    while (!stopped) {
      try {
        const command = await bridgeFetch('/bridge/commands/next?waitMs=25000', {
          method: 'GET',
          timeoutMs: 35_000,
        });
        if (!command) continue;
        if (command.type === 'session.ensure') {
          try {
            const result = await handleSessionEnsure(command.payload || {});
            await postResult(command.commandId, result);
          } catch (error) {
            await postResult(command.commandId, {
              ok: false,
              code: error?.code || 'E_SESSION_CREATE_FAILED',
              message: error?.message || '本地会话创建失败',
            });
          }
          continue;
        }
        if (command.type === 'assignment.dispatch') {
          try {
            await handleAssignmentDispatch(command.payload || {});
            await postResult(command.commandId, { ok: true });
          } catch (error) {
            await postResult(command.commandId, { ok: false, code: error?.code || 'E_DISPATCH_FAILED' });
            await postEvent({
              type: 'assignment.failed',
              ...pickBinding(command.payload || {}),
              summary: error?.message || '本地执行失败',
              reasonKind: 'error',
            });
          }
          continue;
        }
      } catch (error) {
        if (stopped) break;
        ctx.logger?.warn?.(`moss-node-bridge: poll failed: ${error?.message}`);
        await new Promise((resolve) => setTimeout(resolve, 2000));
      }
    }
  }

  function pickBinding(payload) {
    return {
      commandId: payload.commandId,
      assignmentId: payload.assignmentId,
      requestId: payload.requestId,
      messageId: payload.messageId,
      sessionId: payload.sessionId,
    };
  }

  ctx.on('session/event', async (session, event) => {
    if (!session || !event) return;
    if (event.type === 'assistant/message') {
      const text = assistantText(event.data?.message);
      if (text !== undefined) lastAssistant.set(session.id, text);
      return;
    }
    if (event.type !== 'turn/start' && event.type !== 'turn/end') return;
    const turn = event.data?.turn ?? 1;
    const turnKey = `${session.id}:${turn}`;
    const time = typeof event.time === 'number' ? new Date(event.time).toISOString() : new Date().toISOString();
    if (event.type === 'turn/start') {
      const queue = pending.get(session.id) || [];
      const binding = queue.shift();
      if (queue.length === 0) pending.delete(session.id);
      if (!binding) return; // 人类手动发起的轮次不归属任何 Assignment
      activeByTurn.set(turnKey, binding);
      await postEvent({
        type: 'turn/start',
        ...binding,
        sessionId: session.id,
        turn,
        seq: event.seq ?? event.data?.seq ?? 0,
        time,
      });
      return;
    }
    const binding = activeByTurn.get(turnKey);
    if (!binding) return; // 未知/人类轮次不产生 Assignment 事件
    activeByTurn.delete(turnKey);
    const reasonKind = event.data?.reason?.kind ?? event.data?.reasonKind
      ?? (event.data?.status === 'aborted' ? 'aborted' : 'completed');
    const summary = lastAssistant.get(session.id) ?? '';
    lastAssistant.delete(session.id);
    await postEvent({
      type: 'turn/end',
      ...binding,
      sessionId: session.id,
      turn,
      seq: event.seq ?? event.data?.seq ?? 0,
      time,
      reasonKind,
      summary,
      artifactRefs: [],
    });
  });

  void pollLoop();
  ctx.on?.('dispose', () => {
    stopped = true;
    for (const abort of abortByCommand.values()) {
      try { abort.abort(); } catch { /* ignore */ }
    }
  });
}
