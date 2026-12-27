package io.github.grandtheory.moss.projectagent.turns;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 测试用确定性 DSH 子进程（JSON-RPC stdio 子集）。
 * 场景：happy / tool / slow / long / error / crashAfterStart。
 */
public final class ProjectAgentFakeDshMain {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Path INVOCATION_LOG = Path.of("v44-dsh-invocations.log");

    private ProjectAgentFakeDshMain() {
    }

    public static void main(String[] args) throws Exception {
        String scenario = args.length > 0 ? args[0] : "happy";
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(
                     new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode message = MAPPER.readTree(line);
                String method = message.path("method").asText();
                long id = message.path("id").asLong();
                switch (method) {
                    case "initialize", "session/resume" -> reply(out, id);
                    case "session/prompt" -> {
                        String sessionId = message.path("params").path("sessionId").asText("s_1");
                        String text = message.path("params").path("contentBlocks")
                                .path(0).path("text").asText("");
                        record("prompt " + text);
                        prompt(out, id, scenario, sessionId, text);
                    }
                    case "shutdown" -> {
                        reply(out, id);
                        return;
                    }
                    default -> reply(out, id);
                }
            }
        }
    }

    private static void prompt(PrintWriter out, long id, String scenario,
                               String sessionId, String text) throws Exception {
        switch (scenario) {
            case "tool" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                    ObjectNode call = turn(1);
                    call.put("callId", "call_1");
                    call.put("name", "bash");
                    call.putObject("arguments").put("command", "secret-argument");
                    event(out, sessionId, "tool/call", call);
                    ObjectNode result = turn(1);
                    result.put("callId", "call_1");
                    result.put("name", "bash");
                    result.putObject("message").putArray("content").addObject()
                            .put("type", "text").put("text", "tool output preview");
                    event(out, sessionId, "tool/result", result);
                    event(out, sessionId, "assistant/message", assistant("done: " + text));
                    event(out, sessionId, "turn/end", completed());
                }
                reply(out, id);
            }
            case "slow" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                }
                reply(out, id);
                Path release = Path.of("release-turn");
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
                while (!Files.exists(release) && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                if (Files.exists(release)) {
                    synchronized (out) {
                        event(out, sessionId, "assistant/message", assistant("slow: " + text));
                        event(out, sessionId, "turn/end", completed());
                    }
                } else {
                    Thread.sleep(5_000);
                }
            }
            case "long" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                    event(out, sessionId, "assistant/message", assistant("x".repeat(40_000)));
                    event(out, sessionId, "turn/end", completed());
                }
                reply(out, id);
            }
            case "error" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                    ObjectNode end = turn(1);
                    ObjectNode reason = end.putObject("reason");
                    reason.put("kind", "error");
                    reason.putObject("error").put("message", "fake failure");
                    event(out, sessionId, "turn/end", end);
                }
                reply(out, id);
            }
            case "crashAfterStart" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                }
                reply(out, id);
                System.exit(4);
            }
            default -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                    event(out, sessionId, "assistant/message", assistant(text));
                    event(out, sessionId, "turn/end", completed());
                }
                reply(out, id);
            }
        }
    }

    private static ObjectNode completed() {
        ObjectNode end = turn(1);
        end.putObject("reason").put("kind", "completed");
        end.putObject("usage").put("inputTokens", 3).put("outputTokens", 5);
        return end;
    }

    private static ObjectNode turn(long number) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("turn", number);
        node.put("timestamp", Instant.now().toString());
        return node;
    }

    private static ObjectNode assistant(String text) {
        ObjectNode data = turn(1);
        ObjectNode message = data.putObject("message");
        message.put("role", "assistant");
        ArrayNode content = message.putArray("content");
        content.addObject().put("type", "reasoning").put("text", "thinking");
        content.addObject().put("type", "text").put("text", text);
        ObjectNode usage = data.putObject("usage");
        usage.put("inputTokens", 3);
        usage.put("outputTokens", 5);
        return data;
    }

    private static void event(PrintWriter out, String sessionId, String type,
                              ObjectNode data) {
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("type", type);
        event.set("data", data);
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("sessionId", sessionId);
        params.set("event", event);
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("method", "session.event");
        frame.set("params", params);
        out.println(MAPPER.writeValueAsString(frame));
    }

    private static void reply(PrintWriter out, long id) {
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.putObject("result");
        out.println(MAPPER.writeValueAsString(response));
    }

    private static void record(String line) {
        try {
            Files.writeString(INVOCATION_LOG, line + "\n",
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // best effort
        }
    }
}
