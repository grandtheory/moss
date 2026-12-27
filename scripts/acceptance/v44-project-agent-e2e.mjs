#!/usr/bin/env node
// v44 Project Agent 本地真实服务端到端验收（T9）。
// 依赖：已启动的 PostgreSQL + Agent Network 服务（外部）；脚本负责管理面注册/凭据、
// 启动/重启 Project Agent 进程、HTTP 命令、SSE 事件流与全部断言。
// 所有凭据仅从环境变量读取；不打印 token；证据写入 EVIDENCE_DIR。

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";

const env = process.env;
const required = (name) => {
  const value = env[name];
  if (!value) throw new Error(`missing env ${name}`);
  return value;
};

const NETWORK_URL = (env.NETWORK_URL || "http://127.0.0.1:18091").replace(/\/$/, "");
const ADMIN_TOKEN = required("ADMIN_TOKEN");
const CALLER_TOKEN = required("CALLER_TOKEN");
const OTHER_CALLER_TOKEN = required("OTHER_CALLER_TOKEN");
const AGENT_ID = required("AGENT_ID");
const AGENT_DESCRIPTION = required("AGENT_DESCRIPTION");
const AGENT_INSTRUCTIONS = required("AGENT_INSTRUCTIONS");
const PROJECT_AGENT_CMD = required("PROJECT_AGENT_CMD");
const HEALTH_URL = required("PROJECT_AGENT_HEALTH_URL");
const EVIDENCE_DIR = env.EVIDENCE_DIR || "/private/tmp/moss-v44-acceptance";
const CALLER_SOURCE_REF = env.CALLER_SOURCE_REF || "main-agent:e2e";
const prefix = env.E2E_PREFIX || Date.now().toString(36);

const checks = [];
const logs = [];
let child = null;
let rawToken = null;
let failure = null;

function scrub(text) {
  let value = String(text ?? "");
  for (const secret of [rawToken, ADMIN_TOKEN, CALLER_TOKEN, OTHER_CALLER_TOKEN]) {
    if (secret) value = value.split(secret).join("***");
  }
  return value;
}

function logLine(stream, text) {
  for (const line of scrub(text).split("\n")) {
    if (line.trim()) {
      const entry = `[agent:${stream}] ${line}`;
      logs.push(entry);
      if (env.E2E_VERBOSE === "1") console.log(entry);
    }
  }
}

function check(name, condition, detail) {
  const ok = Boolean(condition);
  checks.push({ name, ok, detail: detail === undefined ? undefined : scrub(JSON.stringify(detail)) });
  console.log(JSON.stringify({ check: name, ok }));
  if (!ok) throw new Error(`check failed: ${name}${detail === undefined ? "" : ` (${scrub(JSON.stringify(detail))})`}`);
}

async function http(method, url, { token, admin, body, headers = {} } = {}) {
  const requestHeaders = { ...headers };
  if (body !== undefined) requestHeaders["Content-Type"] = "application/json";
  if (admin) requestHeaders["X-Admin-Token"] = ADMIN_TOKEN;
  else if (token) requestHeaders.Authorization = `Bearer ${token}`;
  const response = await fetch(url, {
    method,
    headers: requestHeaders,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = null;
  }
  return { status: response.status, json, text };
}

async function command(operation, args, options = {}) {
  const body = {
    operation,
    args,
    headers: options.headers || {},
  };
  if (options.correlationId) body.correlationId = options.correlationId;
  if (options.idempotencyKey) body.idempotencyKey = options.idempotencyKey;
  const response = await http("POST",
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/commands`,
    { token: options.token || CALLER_TOKEN, body, headers: options.httpHeaders });
  if (response.status !== 200) {
    throw new Error(`command ${operation} HTTP ${response.status}: ${scrub(response.text)}`);
  }
  return response.json;
}

function okPayload(outcome, operation) {
  check(`${operation} completed`, outcome.status === "SUCCEEDED"
    && outcome.result && outcome.result.accepted === true,
  { status: outcome.status, errorCode: outcome.errorCode, errorMessage: outcome.errorMessage });
  return outcome.result.result;
}

function failedOutcome(outcome, operation, expectedCode) {
  check(`${operation} failed with ${expectedCode}`,
    outcome.status === "FAILED"
      && outcome.errorCode === expectedCode
      && outcome.result && outcome.result.accepted === false
      && outcome.result.error && outcome.result.error.code === expectedCode
      && typeof outcome.result.error.retryable === "boolean",
    { status: outcome.status, errorCode: outcome.errorCode, result: outcome.result });
}

async function waitFor(label, fn, timeoutMs = 15000, intervalMs = 100) {
  const deadline = Date.now() + timeoutMs;
  let last;
  while (Date.now() < deadline) {
    try {
      last = await fn();
      if (last) return last;
    } catch (error) {
      last = error.message;
    }
    await new Promise((resolve) => setTimeout(resolve, intervalMs));
  }
  throw new Error(`timeout waiting for ${label}; last=${scrub(JSON.stringify(last))}`);
}

async function waitHealth(requireConnected = true, timeoutMs = 30000) {
  return waitFor("healthz", async () => {
    const response = await fetch(HEALTH_URL);
    const body = await response.json();
    if (response.status === 200 && body.storesOk
      && (!requireConnected || body.gatewayConnected)) {
      return body;
    }
    return null;
  }, timeoutMs);
}

async function l0List(token = CALLER_TOKEN) {
  const response = await http("GET",
    `${NETWORK_URL}/api/v1/agents?agentType=moss.project-agent&limit=200`, { token });
  check("L0 list HTTP 200", response.status === 200, { status: response.status });
  return response.json?.items || [];
}

async function waitOnline() {
  return waitFor("agent ONLINE", async () => {
    const items = await l0List();
    const item = items.find((entry) => entry.agentId === AGENT_ID);
    return item && item.health === "ONLINE" ? item : null;
  }, 20000);
}

function startAgent() {
  const {
    ADMIN_TOKEN: _adminToken,
    CALLER_TOKEN: _callerToken,
    OTHER_CALLER_TOKEN: _otherCallerToken,
    ...safeEnv
  } = process.env;
  const childEnv = {
    ...safeEnv,
    MOSS_PROJECT_AGENT_TOKEN: rawToken,
    MOSS_PROJECT_AGENT_DESCRIPTION: AGENT_DESCRIPTION,
    MOSS_PROJECT_AGENT_INSTRUCTIONS: AGENT_INSTRUCTIONS,
  };
  child = spawn("sh", ["-c", PROJECT_AGENT_CMD], { env: childEnv, stdio: ["ignore", "pipe", "pipe"] });
  child.stdout.on("data", (chunk) => logLine("out", chunk.toString()));
  child.stderr.on("data", (chunk) => logLine("err", chunk.toString()));
  child.on("exit", (code, signal) => {
    logs.push(`[agent:exit] code=${code} signal=${signal}`);
  });
}

async function stopAgent() {
  if (!child || child.exitCode !== null) return;
  const exiting = new Promise((resolve) => child.once("exit", resolve));
  child.kill("SIGTERM");
  await Promise.race([
    exiting,
    new Promise((resolve) => setTimeout(resolve, 10000)),
  ]);
  if (child.exitCode === null) {
    child.kill("SIGKILL");
    await Promise.race([exiting, new Promise((resolve) => setTimeout(resolve, 3000))]);
  }
  child = null;
}

async function readSseUntil(url, token, predicate, timeoutMs = 12000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  const events = [];
  try {
    const response = await fetch(url, {
      headers: { Authorization: `Bearer ${token}` },
      signal: controller.signal,
    });
    if (!response.ok) throw new Error(`SSE HTTP ${response.status}`);
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let separator;
      while ((separator = buffer.indexOf("\n\n")) >= 0) {
        const block = buffer.slice(0, separator);
        buffer = buffer.slice(separator + 2);
        const dataLines = block.split("\n")
          .filter((line) => line.startsWith("data:"))
          .map((line) => line.slice(5).trim());
        if (dataLines.length === 0) continue;
        try {
          const event = JSON.parse(dataLines.join("\n"));
          events.push(event);
          if (predicate(events)) return events;
        } catch {
          // ignore non-JSON keepalive
        }
      }
    }
    return events;
  } catch (error) {
    if (error.name === "AbortError") return events;
    throw error;
  } finally {
    clearTimeout(timer);
    controller.abort();
  }
}

function sseEnvelope(event) {
  return event?.payload && typeof event.payload === "object" ? event.payload : event;
}

async function main() {
  fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
  check("caller token mapped to expected sourceRef", CALLER_SOURCE_REF === "main-agent:e2e",
    { callerSourceRef: CALLER_SOURCE_REF });

  // 1. 管理面注册实例并签发凭据（token 仅存内存）。
  const registered = await http("POST", `${NETWORK_URL}/api/v1/admin/instances`, {
    admin: true,
    body: {
      agentId: AGENT_ID,
      agentType: "moss.project-agent",
      runtimeRef: `e2e:${prefix}`,
      displayName: `v44 E2E Project Agent ${prefix}`,
      description: AGENT_DESCRIPTION,
      instructions: AGENT_INSTRUCTIONS,
      protocolVersion: "v1",
      catalogVersion: "v1",
      listed: true,
      metadata: { packageVersion: "0.1.0", domains: "project,session,todo" },
    },
  });
  check("admin register instance", registered.status === 200 || registered.status === 201,
    { status: registered.status });
  const credential = await http("POST",
    `${NETWORK_URL}/api/v1/admin/instances/${encodeURIComponent(AGENT_ID)}/credentials`,
    { admin: true, body: {} });
  check("admin issue credential", credential.status === 200 && credential.json?.token,
    { status: credential.status });
  rawToken = credential.json.token;

  startAgent();
  const healthBefore = await waitHealth(true);
  check("project agent health UP & gateway connected",
    healthBefore.status === "UP" && healthBefore.storesOk === true
      && healthBefore.gatewayConnected === true,
    healthBefore);
  const epochBefore = healthBefore.epoch;

  // 2. L0 / L1 发现。
  const l0Item = await waitOnline();
  check("L0 description matches instance profile",
    l0Item.description === AGENT_DESCRIPTION, { description: l0Item.description });
  check("L0 hides instructions", l0Item.instructions === null, { instructions: l0Item.instructions });
  check("L0 listed & ONLINE", l0Item.listed === true && l0Item.health === "ONLINE",
    { listed: l0Item.listed, health: l0Item.health });
  const l1 = await http("GET",
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}`, { token: CALLER_TOKEN });
  check("L1 returns description + instructions",
    l1.status === 200 && l1.json.description === AGENT_DESCRIPTION
      && l1.json.instructions === AGENT_INSTRUCTIONS,
    { status: l1.status });
  check("L1 capabilitySummary has 14 operations",
    Array.isArray(l1.json.capabilitySummary?.operations)
      && l1.json.capabilitySummary.operations.length === 14,
    { operations: l1.json.capabilitySummary?.operations?.length });

  // 3. L2 help。
  const help = await http("GET",
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/help`,
    { token: CALLER_TOKEN });
  const expectedOrder = [
    "project.list", "project.get", "project.create",
    "session.list", "session.get", "session.create",
    "session.message.append", "session.rename", "session.markRead",
    "session.cancel", "session.events.subscribe",
    "todo.list", "todo.create", "todo.update",
  ];
  check("help returns 14 OperationSummary in order",
    help.status === 200 && Array.isArray(help.json)
      && help.json.length === 14
      && help.json.every((item, index) => item.name === expectedOrder[index]),
    { status: help.status, names: Array.isArray(help.json) ? help.json.map((i) => i.name) : help.json });
  check("help summary omits schemas",
    help.json.every((item) => item.inputSchema === undefined && item.outputSchema === undefined),
    { sample: help.json[0] });
  const descriptor = await http("GET",
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/help?operation=session.message.append`,
    { token: CALLER_TOKEN });
  check("help single operation returns full descriptor",
    descriptor.status === 200
      && descriptor.json.inputSchema?.additionalProperties === false
      && descriptor.json.outputSchema?.additionalProperties === false
      && descriptor.json.sideEffect === "EXECUTE"
      && descriptor.json.errors?.includes("E_SESSION_BUSY")
      && descriptor.json.examples?.length > 0,
    { status: descriptor.status, name: descriptor.json?.name });
  const missingOperation = await http("GET",
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/help?operation=does.not.exist`,
    { token: CALLER_TOKEN });
  check("help unknown operation 404 E_NOT_FOUND",
    missingOperation.status === 404 && missingOperation.text.includes("E_NOT_FOUND"),
    { status: missingOperation.status });

  // 4. 同步命令：project/session/todo。
  const project = okPayload(await command("project.create", {
    title: `E2E 项目 ${prefix}`,
    description: "v44 本地验收",
  }), "project.create");
  check("project.create returns ProjectView", project.projectId
    && project.relativePath === `tasks/${project.projectId}` && project.archived === false,
  { projectId: project.projectId, relativePath: project.relativePath });

  const session = okPayload(await command("session.create", {
    projectId: project.projectId,
    title: `E2E 会话 ${prefix}`,
  }), "session.create");
  check("session.create returns WORKER under MAIN", session.sessionId
    && session.role === "WORKER" && session.parentSessionId
    && session.projectId === project.projectId && session.status === "ACTIVE",
  { sessionId: session.sessionId, parentSessionId: session.parentSessionId });

  const todo = okPayload(await command("todo.create", {
    projectId: project.projectId,
    sessionId: session.sessionId,
    title: `E2E 待办 ${prefix}`,
    body: "验收待办",
    payload: { release: "v44" },
    actions: [{ id: "open", label: "打开会话", target: "session" }],
    dedupeKey: `e2e-${prefix}`,
  }), "todo.create");
  check("todo.create returns OPEN TodoView", todo.todoId && todo.state === "OPEN"
    && todo.producer === "moss.project-agent" && todo.kind === "TODO",
  { todoId: todo.todoId });

  // 5. message.append 异步受理 + SSE 事件流。
  const appendOutcome = await command("session.message.append", {
    sessionId: session.sessionId,
    message: `E2E hello ${prefix}`,
    requestId: `req-${prefix}`,
  }, { correlationId: `corr-${prefix}` });
  const append = okPayload(appendOutcome, "session.message.append");
  check("message.append accepted envelope", append.accepted === true
    && typeof append.turnId === "string" && typeof append.messageId === "string"
    && append.requestId === `req-${prefix}`, append);

  const sseEvents = await readSseUntil(
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/streams/${encodeURIComponent(`session:${session.sessionId}`)}/events?sinceSeq=0`,
    CALLER_TOKEN,
    (events) => events.some((event) => sseEnvelope(event).type === "turn.ended"),
    15000);
  const envelopes = sseEvents.map(sseEnvelope);
  const types = envelopes.map((event) => event.type);
  const appendedIndex = types.indexOf("message.appended");
  const startedIndex = types.indexOf("turn.started");
  const endedIndex = types.indexOf("turn.ended");
  check("SSE has message.appended -> turn.started -> turn.ended(FINISHED) in order",
    appendedIndex >= 0 && startedIndex > appendedIndex && endedIndex > startedIndex
      && envelopes[endedIndex]?.payload?.status === "FINISHED",
    { types });
  let previousSequence = 0;
  check("SSE sequence strictly increasing", envelopes.every((event) => {
    const value = Number(event.sequence);
    const ok = value > previousSequence;
    previousSequence = value;
    return ok;
  }), { sequences: envelopes.map((event) => event.sequence) });
  const endedEvent = envelopes.find((event) => event.type === "turn.ended");
  check("turn.ended finalText echoes fake DSH", endedEvent?.payload?.finalText?.includes(`E2E hello ${prefix}`),
    { finalText: endedEvent?.payload?.finalText?.slice(0, 80), turnId: endedEvent?.payload?.turnId });
  const endedSse = sseEvents.find((sse) => sseEnvelope(sse).type === "turn.ended");
  check("turn.ended carries commandId/correlationId",
    endedEvent && endedSse
      && endedSse.commandId === appendOutcome.commandId
      && endedSse.correlationId === `corr-${prefix}`
      && endedEvent.type === "turn.ended",
    { commandId: appendOutcome.commandId, correlationId: `corr-${prefix}` });

  const afterTurn = okPayload(await command("session.get", {
    sessionId: session.sessionId,
  }), "session.get");
  check("session.get shows lastTurn FINISHED and unread",
    afterTurn.lastTurn?.turnId === append.turnId
      && afterTurn.lastTurn?.status === "FINISHED"
      && afterTurn.unread === true && afterTurn.running === false,
  { lastTurn: afterTurn.lastTurn, unread: afterTurn.unread });
  const read = okPayload(await command("session.markRead", {
    sessionId: session.sessionId,
  }), "session.markRead");
  check("markRead clears unread", read.unread === false && read.lastReadSequence > 0, {
    lastReadSequence: read.lastReadSequence,
    lastEventSequence: read.lastEventSequence,
  });

  // 6. rename / cancel idle / slow turn cancel。
  const renamed = okPayload(await command("session.rename", {
    sessionId: session.sessionId,
    title: `E2E 会话已重命名 ${prefix}`,
  }), "session.rename");
  check("session.rename returns new title",
    renamed.title === `E2E 会话已重命名 ${prefix}`, { title: renamed.title });
  const idleCancel = okPayload(await command("session.cancel", {
    sessionId: session.sessionId,
  }), "session.cancel");
  check("cancel idle returns cancelled=false",
    idleCancel.accepted === true && idleCancel.cancelled === false
      && idleCancel.activeTurnId === null, idleCancel);

  const slowAccepted = okPayload(await command("session.message.append", {
    sessionId: session.sessionId,
    message: `E2E slow ${prefix} [slow]`,
    requestId: `req-slow-${prefix}`,
  }), "session.message.append(slow)");
  await waitFor("session running slow turn", async () => {
    const view = okPayload(await command("session.get", { sessionId: session.sessionId }),
      "session.get(slow)");
    return view.running === true ? view : null;
  }, 8000);
  const cancelled = okPayload(await command("session.cancel", {
    sessionId: session.sessionId,
    reason: "用户停止",
  }), "session.cancel(slow)");
  check("cancel running turn returns cancelled=true with activeTurnId",
    cancelled.accepted === true && cancelled.cancelled === true
      && cancelled.activeTurnId === slowAccepted.turnId, cancelled);
  const streamId = `session:${session.sessionId}`;
  const stoppedEvent = await waitFor("turn.ended STOPPED in gateway buffer", async () => {
    const eventsResponse = await http("GET",
      `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/events?streamId=${encodeURIComponent(streamId)}&sinceSeq=0`,
      { token: CALLER_TOKEN });
    if (eventsResponse.status !== 200) return null;
    const events = Array.isArray(eventsResponse.json) ? eventsResponse.json : [];
    return events.find((event) => {
      const envelope = sseEnvelope(event);
      return envelope?.type === "turn.ended" && envelope.payload?.status === "STOPPED";
    }) || null;
  }, 10000);
  check("cancelled turn ends STOPPED with reason", sseEnvelope(stoppedEvent).payload.error === "用户停止",
    { error: sseEnvelope(stoppedEvent).payload.error });
  const afterStop = okPayload(await command("session.get", {
    sessionId: session.sessionId,
  }), "session.get(after cancel)");
  check("session remains resumable after cancel",
    afterStop.status === "ACTIVE" && afterStop.resumable === true
      && afterStop.running === false, {
    status: afterStop.status, resumable: afterStop.resumable, running: afterStop.running,
  });
  const readAfterCancel = okPayload(await command("session.markRead", {
    sessionId: session.sessionId,
  }), "session.markRead(after cancel)");
  check("markRead after cancel clears unread", readAfterCancel.unread === false,
    { lastReadSequence: readAfterCancel.lastReadSequence });
  const readSeqBeforeRestart = readAfterCancel.lastReadSequence;

  // 7. 重启 Project Agent：重新 hello（新 epoch）、数据持久。
  await stopAgent();
  startAgent();
  const healthAfter = await waitHealth(true);
  check("restarted agent gateway connected with higher epoch",
    healthAfter.gatewayConnected === true && healthAfter.epoch > epochBefore,
    { before: epochBefore, after: healthAfter.epoch });
  await waitOnline();
  const persistedProject = okPayload(await command("project.get", {
    projectId: project.projectId,
  }), "project.get(after restart)");
  check("project persisted after restart", persistedProject.title === `E2E 项目 ${prefix}`,
    { title: persistedProject.title });
  const persistedSession = okPayload(await command("session.get", {
    sessionId: session.sessionId,
  }), "session.get(after restart)");
  check("session title/read cursor persisted after restart",
    persistedSession.title === `E2E 会话已重命名 ${prefix}`
      && persistedSession.lastReadSequence === readSeqBeforeRestart
      && persistedSession.unread === false,
    {
      title: persistedSession.title,
      lastReadSequence: persistedSession.lastReadSequence,
      unread: persistedSession.unread,
    });
  const persistedTodos = okPayload(await command("todo.list", {
    projectId: project.projectId,
  }), "todo.list(after restart)");
  check("todo persisted after restart",
    persistedTodos.items?.some((item) => item.todoId === todo.todoId
      && item.title === `E2E 待办 ${prefix}`),
    { items: persistedTodos.items?.map((item) => item.todoId) });
  const replayAppend = await command("session.message.append", {
    sessionId: session.sessionId,
    message: `E2E hello ${prefix}`,
    requestId: `req-${prefix}`,
  });
  const replayPayload = okPayload(replayAppend, "session.message.append(replay)");
  check("message requestId idempotent after restart",
    replayPayload.turnId === append.turnId && replayPayload.messageId === append.messageId,
    { turnId: replayPayload.turnId });

  // 8. 未授权 sourceRef：默认 5 只读，隐藏 operation 返回 E_FORBIDDEN。
  const otherHelp = await http("GET",
    `${NETWORK_URL}/api/v1/agents/${encodeURIComponent(AGENT_ID)}/help`,
    { token: OTHER_CALLER_TOKEN });
  check("unauthorized sourceRef sees default 5 read-only operations",
    otherHelp.status === 200 && Array.isArray(otherHelp.json)
      && otherHelp.json.length === 5
      && ["project.list", "project.get", "session.list", "session.get", "todo.list"]
        .every((name) => otherHelp.json.some((item) => item.name === name)),
    { status: otherHelp.status, names: otherHelp.json?.map((item) => item.name) });
  const forbidden = await command("project.create", {
    title: "越权项目",
  }, {
    token: OTHER_CALLER_TOKEN,
    headers: { sourceRef: CALLER_SOURCE_REF },
    httpHeaders: { "X-Source-Ref": CALLER_SOURCE_REF },
  });
  failedOutcome(forbidden, "project.create(unauthorized)", "E_FORBIDDEN");
  const history = await command("project.list", {}, { token: OTHER_CALLER_TOKEN });
  const historyPayload = okPayload(history, "project.list(other sourceRef)");
  check("unauthorized operation did not create side effect",
    !historyPayload.items?.some((item) => item.title === "越权项目"),
    { count: historyPayload.items?.length });
  const otherTodos = okPayload(await command("todo.list", {
    projectId: project.projectId,
  }, { token: OTHER_CALLER_TOKEN }), "todo.list(other sourceRef)");
  check("unauthorized sourceRef read-only todo.list sees created todo",
    Array.isArray(otherTodos.items) && otherTodos.items.some((item) => item.todoId === todo.todoId),
    { count: otherTodos.items?.length });

  // 9. listed=false 后 L0 不再出现；hello 不修改 listed。
  const listedFalse = await http("POST",
    `${NETWORK_URL}/api/v1/admin/instances/${encodeURIComponent(AGENT_ID)}/listed`,
    { admin: true, body: { listed: false } });
  check("admin listed=false", listedFalse.status === 200 && listedFalse.json?.listed === false,
    { status: listedFalse.status });
  const hidden = await l0List();
  check("listed=false hides instance from L0",
    !hidden.some((item) => item.agentId === AGENT_ID),
    { visible: hidden.map((item) => item.agentId) });
}

try {
  await main();
  console.log(JSON.stringify({ result: "PASS", passed: checks.length, failed: 0 }));
} catch (error) {
  failure = error;
  console.error(JSON.stringify({ result: "FAIL", error: scrub(error.message), passed: checks.filter((c) => c.ok).length }));
} finally {
  await stopAgent().catch(() => {});
  const evidence = {
    timestamp: new Date().toISOString(),
    agentId: AGENT_ID,
    prefix,
    result: failure ? "FAIL" : "PASS",
    passed: checks.filter((check) => check.ok).length,
    failed: failure ? 1 : 0,
    error: failure ? scrub(failure.message) : null,
    checks,
    logs,
    metadata: (() => {
      try {
        const meta = env.E2E_META ? JSON.parse(env.E2E_META) : {};
        return JSON.parse(scrub(JSON.stringify(meta)));
      } catch {
        return {};
      }
    })(),
  };
  const evidenceFile = path.join(EVIDENCE_DIR, `v44-e2e-${prefix}.json`);
  fs.writeFileSync(evidenceFile, JSON.stringify(evidence, null, 2), { mode: 0o600 });
  console.log(`evidence=${evidenceFile}`);
  process.exit(failure ? 1 : 0);
}
