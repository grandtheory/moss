#!/usr/bin/env node
// 确定性 DSH 假进程：用于 v44 Project Agent 本地 E2E（JSON-RPC stdio 子集）。
// 用法：node fake-dsh-main.mjs [happy|tool|slow|error]
// 提示文本包含 "[slow]" 时按 slow 场景处理（先回 prompt 受理，再等 release-turn 文件）。
import fs from "node:fs";
import readline from "node:readline";

const scenario = process.argv[2] || "happy";
const write = (frame) => process.stdout.write(JSON.stringify(frame) + "\n");

function reply(id, result = {}) {
  write({ jsonrpc: "2.0", id, result });
}

function event(sessionId, type, data) {
  write({
    jsonrpc: "2.0",
    method: "session.event",
    params: { sessionId, event: { type, data } },
  });
}

function turn(number = 1) {
  return { turn: number, timestamp: new Date().toISOString() };
}

function assistant(text) {
  const data = turn(1);
  data.message = {
    role: "assistant",
    content: [
      { type: "reasoning", text: "thinking" },
      { type: "text", text },
    ],
  };
  data.usage = { inputTokens: 3, outputTokens: 5 };
  return data;
}

function completed() {
  const data = turn(1);
  data.reason = { kind: "completed" };
  data.usage = { inputTokens: 3, outputTokens: 5 };
  return data;
}

function emitHappy(sessionId, text, withTool = false) {
  event(sessionId, "turn/start", turn(1));
  if (withTool) {
    event(sessionId, "tool/call", {
      ...turn(1),
      callId: "call_1",
      name: "bash",
      arguments: { command: "echo ok" },
    });
    event(sessionId, "tool/result", {
      ...turn(1),
      callId: "call_1",
      name: "bash",
      message: { content: [{ type: "text", text: "ok" }] },
    });
  }
  event(sessionId, "assistant/message", assistant(text));
  event(sessionId, "turn/end", completed());
}

async function waitSlow(sessionId, text) {
  const deadline = Date.now() + 15000;
  while (Date.now() < deadline) {
    if (fs.existsSync("release-turn")) {
      event(sessionId, "assistant/message", assistant(`slow: ${text}`));
      event(sessionId, "turn/end", completed());
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
}

const rl = readline.createInterface({ input: process.stdin });
rl.on("line", (line) => {
  if (!line.trim()) return;
  let message;
  try {
    message = JSON.parse(line);
  } catch {
    return;
  }
  const method = message.method;
  const id = message.id;
  if (method === "initialize" || method === "session/resume") {
    reply(id);
    return;
  }
  if (method === "shutdown") {
    reply(id);
    setImmediate(() => process.exit(0));
    return;
  }
  if (method !== "session/prompt") {
    reply(id);
    return;
  }
  const sessionId = message.params?.sessionId || "s_1";
  const text = message.params?.contentBlocks?.[0]?.text || "";
  const slow = scenario === "slow" || text.includes("[slow]");
  if (slow) {
    event(sessionId, "turn/start", turn(1));
    reply(id);
    waitSlow(sessionId, text);
    return;
  }
  if (scenario === "error") {
    event(sessionId, "turn/start", turn(1));
    const data = turn(1);
    data.reason = { kind: "error", error: { message: "fake failure" } };
    event(sessionId, "turn/end", data);
    reply(id);
    return;
  }
  emitHappy(sessionId, text, scenario === "tool");
  reply(id);
});
rl.on("close", () => process.exit(0));
