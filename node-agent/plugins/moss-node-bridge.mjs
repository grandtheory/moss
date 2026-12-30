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

export function promptContent(envelope) {
  const parts = [{ type: 'text', text: readableText(envelope) }];
  if (envelope && typeof envelope === 'object') {
    parts.push({ type: 'text', text: JSON.stringify(envelope) });
  }
  return parts;
}

export function assistantText(message) {
  if (!message) return undefined;
  if (typeof message.text === 'string') return message.text;
  if (typeof message.content === 'string') return message.content;
  const textParts = (parts) => parts
    .filter((part) => part && part.type === 'text' && typeof part.text === 'string')
    .map((part) => part.text)
    .join('');
  if (Array.isArray(message.content)) {
    const text = textParts(message.content);
    return text === '' ? undefined : text;
  }
  if (Array.isArray(message.parts)) {
    const text = textParts(message.parts);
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
  const humanTurns = new Set(); // 无 Assignment 归属的人类轮次 `${sessionId}:${turn}`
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

  const eventTime = (event) => (
    typeof event?.time === 'number' ? new Date(event.time).toISOString() : new Date().toISOString()
  );

  const postMeta = (sessionId, fields) => postEvent({
    type: 'session.meta',
    sessionId,
    lastActiveAt: new Date().toISOString(),
    ...fields,
  });

  async function syncAllSessions() {
    const ctrl = controller();
    if (!ctrl || typeof ctrl.list !== 'function') return;
    try {
      const raw = await ctrl.list();
      const items = Array.isArray(raw) ? raw : (Array.isArray(raw?.items) ? raw.items : []);
      for (const item of items.slice(0, 200)) {
        if (!item || typeof item.sessionId !== 'string' || item.sessionId === '') continue;
        const title = item.projections?.values?.title ?? item.title;
        const meta = { running: item.running === true };
        if (typeof title === 'string' && title.trim() !== '') meta.title = title;
        if (typeof item.updatedAt === 'number') {
          meta.lastActiveAt = new Date(item.updatedAt).toISOString();
        }
        await postEvent({
          type: 'session.meta',
          sessionId: item.sessionId,
          ...meta,
        });
      }
    } catch (error) {
      ctx.logger?.warn?.(`moss-node-bridge: session snapshot failed: ${error?.message}`);
    }
  }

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
        content: promptContent(payload.envelope),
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
    await syncAllSessions();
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
        if (command.type === 'session.snapshot') {
          await syncAllSessions();
          await postResult(command.commandId, { ok: true });
          continue;
        }
        if (command.type === 'session.rename') {
          const payload = command.payload || {};
          const title = typeof payload.title === 'string' ? payload.title.trim() : '';
          try {
            const ctrl = controller();
            if (!ctrl || typeof ctrl.rename !== 'function') {
              throw Object.assign(new Error('sessionController.rename 不可用'), {
                code: 'E_SESSION_RENAME_FAILED',
              });
            }
            if (title === '') {
              throw Object.assign(new Error('会话标题不能为空'), {
                code: 'E_SESSION_TITLE_INVALID',
              });
            }
            const renamed = await ctrl.rename({ sessionId: payload.sessionId, title });
            const normalized = typeof renamed?.title === 'string' && renamed.title.trim() !== ''
              ? renamed.title.trim() : title;
            await postResult(command.commandId, { ok: true, title: normalized });
            await postEvent({
              type: 'session.meta',
              sessionId: payload.sessionId,
              title: normalized,
              lastActiveAt: new Date().toISOString(),
            });
          } catch (error) {
            await postResult(command.commandId, {
              ok: false,
              code: error?.code || 'E_SESSION_RENAME_FAILED',
              message: error?.message || '会话重命名失败',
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
    if (event.type === 'session/title') {
      const title = typeof event.data?.title === 'string' ? event.data.title.trim() : '';
      if (title !== '') {
        await postEvent({
          type: 'session.meta',
          sessionId: session.id,
          title,
          lastActiveAt: eventTime(event),
        });
      }
      return;
    }
    if (event.type === 'approval/asked' || event.type === 'user-questions/request') {
      await postMeta(session.id, { pendingInteraction: true });
      return;
    }
    if (event.type === 'approval/decided') {
      await postMeta(session.id, { pendingInteraction: false });
      return;
    }
    if (event.type === 'assistant/message') {
      const text = assistantText(event.data?.message);
      if (text !== undefined) lastAssistant.set(session.id, text);
      return;
    }
    if (event.type !== 'turn/start' && event.type !== 'turn/end') return;
    const turn = event.data?.turn ?? 1;
    const turnKey = `${session.id}:${turn}`;
    const time = eventTime(event);
    const turnSeq = event.seq ?? event.data?.seq ?? 0;
    if (event.type === 'turn/start') {
      const queue = pending.get(session.id) || [];
      const binding = queue.shift();
      if (queue.length === 0) pending.delete(session.id);
      await postMeta(session.id, { running: true, lastActiveAt: time });
      if (!binding) {
        // 人类手动发起的轮次不归属任何 Assignment，但仍同步本地轮次与状态。
        humanTurns.add(turnKey);
        await postEvent({
          type: 'session.turn',
          sessionId: session.id,
          phase: 'start',
          turn,
          seq: turnSeq,
          time,
        });
        return;
      }
      activeByTurn.set(turnKey, binding);
      await postEvent({
        type: 'turn/start',
        ...binding,
        sessionId: session.id,
        turn,
        seq: turnSeq,
        time,
      });
      return;
    }
    const binding = activeByTurn.get(turnKey);
    const reasonKind = event.data?.reason?.kind ?? event.data?.reasonKind
      ?? (event.data?.status === 'aborted' ? 'aborted' : 'completed');
    const reasonError = event.data?.reason?.error;
    const errorCode = typeof reasonError?.code === 'string' && reasonError.code.trim() !== ''
      ? reasonError.code.trim() : undefined;
    const errorMessage = typeof reasonError?.message === 'string' && reasonError.message.trim() !== ''
      ? reasonError.message.trim() : undefined;
    if (binding) {
      activeByTurn.delete(turnKey);
      await postMeta(session.id, { running: false, pendingInteraction: false, lastActiveAt: time });
      const summary = lastAssistant.get(session.id) ?? '';
      lastAssistant.delete(session.id);
      await postEvent({
        type: 'turn/end',
        ...binding,
        sessionId: session.id,
        turn,
        seq: turnSeq,
        time,
        reasonKind,
        summary,
        artifactRefs: [],
      });
      return;
    }
    if (!humanTurns.has(turnKey)) {
      await postMeta(session.id, { running: false, pendingInteraction: false, lastActiveAt: time });
      return;
    }
    humanTurns.delete(turnKey);
    const summary = lastAssistant.get(session.id);
    lastAssistant.delete(session.id);
    await postMeta(session.id, { running: false, pendingInteraction: false, lastActiveAt: time });
    await postEvent({
      type: 'session.turn',
      sessionId: session.id,
      phase: 'end',
      turn,
      seq: turnSeq,
      time,
      reasonKind,
      ...(errorCode === undefined ? {} : { errorCode }),
      ...(errorMessage === undefined ? {} : { errorMessage }),
      ...(summary === undefined ? {} : { summary }),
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
