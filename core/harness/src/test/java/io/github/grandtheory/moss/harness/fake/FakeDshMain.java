package io.github.grandtheory.moss.harness.fake;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 脚本化的 DSH 子进程：只实现 v2 用到的线协议，场景由第一个参数决定。
 *
 * <p>场景：happy / error / crash / crashAfterStart / hang / slowInit / ackFirst / requireResume /
 * resumeMissing / resumeBroken / queryError / queryCompletedOnly / recall / record / recordSlow /
 * ignoreShutdown。
 */
public final class FakeDshMain {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private FakeDshMain() {
    }

    public static void main(String[] args) throws Exception {
        String scenario = args.length > 0 ? args[0] : "happy";
        boolean records = "record".equals(scenario) || "recordSlow".equals(scenario);
        boolean ignoreShutdown = "ignoreShutdown".equals(scenario);
        // 让测试能从工作区拿到真实子进程 PID；ProcessHandle 的 commandLine 在 CI 上不一定可读。
        Files.writeString(Path.of("fake-dsh.pid"),
                Long.toString(ProcessHandle.current().pid()));
        String readyFile = System.getenv("MOSS_TOOL_GUARD_READY_FILE");
        if (readyFile != null && !readyFile.isBlank() && !"noReady".equals(scenario)) {
            // 模拟真实插件在 apply() 成功后写就绪标记；DshRuntimeFactory 用它确认插件已加载。
            Files.writeString(Path.of(readyFile),
                    System.getenv().getOrDefault("MOSS_TOOL_GUARD_SESSION_ID", ""),
                    StandardCharsets.UTF_8);
        }
        if (ignoreShutdown) {
            // 模拟卡死的 DSH：收到 SIGTERM 也不退出，逼停机预算走强杀路径。
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }, "fake-ignore-shutdown"));
        }
        boolean[] resumed = {false};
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
                    case "initialize" -> {
                        if ("slowInit".equals(scenario)) {
                            Thread.sleep(2_000);
                        }
                        if (records) {
                            JsonNode params = message.path("params");
                            record("initialize provider=" + params.path("provider").asText()
                                    + " model=" + params.path("model").asText()
                                    + " effort=" + params.path("reasoningEffort").asText("")
                                    + " approvalRequests="
                                    + params.path("approvalRequests").asBoolean(false));
                        }
                        reply(out, id, JsonNodeFactory.instance.objectNode());
                    }
                    case "session/prompt" -> prompt(out, id, scenario, records, message, resumed);
                    case "session/resume" -> {
                        String sessionId = message.path("params").path("sessionId").asText("s_1");
                        if ("resumeMissing".equals(scenario)) {
                            error(out, id, "session \"" + sessionId + "\" not found");
                        } else if ("resumeBroken".equals(scenario)) {
                            error(out, id, "session is owned by another process");
                        } else {
                            if (records) {
                                record("resume " + sessionId);
                            }
                            resumed[0] = true;
                            reply(out, id, JsonNodeFactory.instance.objectNode());
                        }
                    }
                    case "session/query" -> {
                        String sessionId = message.path("params").path("sessionId").asText("s_1");
                        ObjectNode result = JsonNodeFactory.instance.objectNode();
                        result.put("kind", "command");
                        ObjectNode execution = result.putObject("execution");
                        ObjectNode executionResult = execution.putObject("result");
                        if ("queryError".equals(scenario)) {
                            executionResult.put("kind", "error");
                            executionResult.put("text", "compact rejected");
                            reply(out, id, result);
                            break;
                        }
                        executionResult.put("kind", "success");
                        reply(out, id, result);
                        synchronized (out) {
                            if ("queryCompletedOnly".equals(scenario)) {
                                ObjectNode completed = JsonNodeFactory.instance.objectNode();
                                completed.put("jsonrpc", "2.0");
                                completed.put("method", "session.query.completed");
                                completed.putObject("params").put("sessionId", sessionId);
                                out.println(MAPPER.writeValueAsString(completed));
                            } else {
                                event(out, sessionId, "compaction/end",
                                        JsonNodeFactory.instance.objectNode());
                            }
                        }
                    }
                    case "shutdown" -> {
                        if (!ignoreShutdown) {
                            reply(out, id, JsonNodeFactory.instance.objectNode());
                            return;
                        }
                    }
                    default -> reply(out, id, JsonNodeFactory.instance.objectNode());
                }
            }
        }
    }

    private static void prompt(PrintWriter out, long id, String scenario, boolean records,
                               JsonNode message, boolean[] resumed) throws Exception {
        String sessionId = message.path("params").path("sessionId").asText("s_1");
        String text = message.path("params").path("contentBlocks").path(0).path("text").asText("");
        if (records) {
            record("prompt " + text);
        }
        switch (scenario) {
            case "crash" -> System.exit(3);
            case "crashAfterStart" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                }
                reply(out, id, JsonNodeFactory.instance.objectNode());
                System.exit(4);
            }
            case "hang" -> reply(out, id, JsonNodeFactory.instance.objectNode());
            case "ackFirst" -> {
                reply(out, id, JsonNodeFactory.instance.objectNode());
                Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    synchronized (out) {
                        emitHappy(out, sessionId, text);
                    }
                });
            }
            case "requireResume" -> {
                if (!resumed[0]) {
                    synchronized (out) {
                        event(out, sessionId, "turn/start", turn(1));
                        ObjectNode data = turn(1);
                        ObjectNode reason = data.putObject("reason");
                        reason.put("kind", "error");
                        reason.putObject("error").put("message", "no resume");
                        event(out, sessionId, "turn/end", data);
                    }
                    reply(out, id, JsonNodeFactory.instance.objectNode());
                    return;
                }
                synchronized (out) {
                    emitHappy(out, sessionId, text);
                }
                reply(out, id, JsonNodeFactory.instance.objectNode());
            }
            case "recall" -> {
                Path file = Path.of("recall.txt");
                String answer;
                if (text.contains("记住数字")) {
                    answer = digitsAfter(text);
                    Files.writeString(file, answer);
                } else {
                    answer = Files.exists(file) ? Files.readString(file).trim() : "unknown";
                }
                synchronized (out) {
                    emitHappy(out, sessionId, answer);
                }
                reply(out, id, JsonNodeFactory.instance.objectNode());
            }
            case "error" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                    ObjectNode data = turn(1);
                    ObjectNode reason = data.putObject("reason");
                    reason.put("kind", "error");
                    reason.putObject("error").put("message", "fake failure");
                    event(out, sessionId, "turn/end", data);
                }
                reply(out, id, JsonNodeFactory.instance.objectNode());
            }
            case "recordSlow" -> {
                synchronized (out) {
                    event(out, sessionId, "turn/start", turn(1));
                }
                record("turn-start " + text);
                awaitRelease();
                synchronized (out) {
                    event(out, sessionId, "assistant/message", assistant(text));
                    ObjectNode data = turn(1);
                    data.putObject("reason").put("kind", "completed");
                    event(out, sessionId, "turn/end", data);
                }
                reply(out, id, JsonNodeFactory.instance.objectNode());
            }
            default -> {
                synchronized (out) {
                    emitHappy(out, sessionId, text);
                }
                reply(out, id, JsonNodeFactory.instance.objectNode());
            }
        }
    }

    /** recordSlow：测试写 release-turn 文件后才收口，避免用固定 sleep 制造抖动。 */
    private static void awaitRelease() throws InterruptedException {
        Path release = Path.of("release-turn");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(release) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    /** record 场景：把 initialize/resume/prompt 追加到 cwd 下的固定文件，供测试断言。 */
    private static void record(String line) {
        try {
            Files.writeString(Path.of("dsh-invocations.log"), line + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception failure) {
            throw new IllegalStateException("record failed", failure);
        }
    }

    private static String digitsAfter(String text) {
        var matcher = java.util.regex.Pattern.compile("记住数字\\s*([0-9]+)").matcher(text);
        return matcher.find() ? matcher.group(1) : "unknown";
    }

    private static void emitHappy(PrintWriter out, String sessionId, String text) {
        event(out, sessionId, "turn/start", turn(1));
        event(out, sessionId, "assistant/message", assistant(text));
        ObjectNode data = turn(1);
        data.putObject("reason").put("kind", "completed");
        event(out, sessionId, "turn/end", data);
    }

    private static ObjectNode turn(long number) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("turn", number);
        return data;
    }

    private static ObjectNode assistant(String text) {
        ObjectNode data = turn(1);
        ObjectNode message = data.putObject("message");
        ObjectNode block = message.putArray("content").addObject();
        block.put("type", "text");
        block.put("text", text);
        ObjectNode usage = data.putObject("usage");
        usage.put("inputTokens", 3);
        usage.put("outputTokens", 5);
        return data;
    }

    private static void event(PrintWriter out, String sessionId, String type, ObjectNode data) {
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

    private static void error(PrintWriter out, long id, String message) {
        ObjectNode error = JsonNodeFactory.instance.objectNode();
        error.put("code", -32000);
        error.put("message", message);
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.set("error", error);
        synchronized (out) {
            out.println(MAPPER.writeValueAsString(frame));
        }
    }

    private static void reply(PrintWriter out, long id, ObjectNode result) {
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.set("result", result);
        synchronized (out) {
            out.println(MAPPER.writeValueAsString(frame));
        }
    }
}
