package io.github.grandtheory.moss.adapter.dsh;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.Usage;

import tools.jackson.databind.JsonNode;

/** 把一个 DSH runtime 的事件收成一轮的正文、用量与终态。 */
public final class TurnBridge {

    private static final Logger log = LoggerFactory.getLogger(TurnBridge.class);

    private String runId;
    private TurnObserver observer;
    private final StringBuilder text = new StringBuilder();
    private long inputTokens;
    private long outputTokens;
    private boolean started;
    private long currentTurn = -1;
    private boolean finished;

    /** 有一轮已 begin 且尚未收口时为 true。 */
    public synchronized boolean isBusy() {
        return observer != null;
    }

    public synchronized void begin(String runId, TurnObserver observer) {
        if (this.observer != null) {
            throw new IllegalStateException("a turn is already in progress");
        }
        this.runId = runId;
        this.observer = observer;
        this.text.setLength(0);
        this.inputTokens = 0;
        this.outputTokens = 0;
        this.started = false;
        this.currentTurn = -1;
        this.finished = false;
    }

    public synchronized void reset() {
        clear();
    }

    /** 连接断开时把在途轮次收口为失败，调用方不必等满自己的超时。 */
    public synchronized void fail(String reason) {
        TurnObserver current = observer;
        if (current == null) {
            return;
        }
        clear();
        try {
            current.onFinished(TurnResult.failed(reason));
        } catch (RuntimeException failure) {
            // 回调失败不能阻止 Runtime 的清理
            log.warn("turn observer failed on close: {}", failure.getMessage());
        }
    }

    /** 用户显式停止：把在途轮次收口为 STOPPED；之后的迟到事件被忽略。 */
    public synchronized void stop(String reason) {
        TurnObserver current = observer;
        if (current == null) {
            return;
        }
        TurnResult result = new TurnResult(
                TurnResult.Status.STOPPED, text.toString(), reason, usage());
        clear();
        try {
            current.onFinished(result);
        } catch (RuntimeException failure) {
            log.warn("turn observer failed on stop: {}", failure.getMessage());
        }
    }

    /** 原始 {@code session.event}；本轮事件原样交给观察者，同时收成终态。 */
    public synchronized void onEvent(JsonNode event) {
        if (observer == null) {
            return;
        }
        String type = event.path("type").asText("");
        JsonNode data = event.path("data");
        long turn = data.path("turn").asLong(-1);
        if ("turn/start".equals(type)) {
            started = true;
            currentTurn = turn;
        }
        // 整条会话日志都要给 UI：工具、思考、步骤和上下文注入都在里面。
        // resume 重放的事件由渠道按 seq 去重，不能在这里裁剪成稀疏日志。
        observer.onEvent(new TurnEvent(type, event.toString()));
        switch (type) {
            case "turn/start" -> {
                started = true;
                currentTurn = turn;
            }
            case "assistant/message" -> {
                if (started && belongsToCurrentTurn(turn)) {
                    assistantMessage(data);
                }
            }
            case "turn/end" -> {
                if (started && belongsToCurrentTurn(turn)) {
                    turnEnded(data);
                }
            }
            default -> {
                // tool/* 等 v2 不进入正文
            }
        }
    }

    public synchronized boolean active() {
        return observer != null;
    }

    /**
     * 只认本轮显式带轮次号的事件。
     *
     * <p>resume 重放或旧进程的迟到事件可能缺 {@code data.turn}；把它当成当前轮
     * 会把新轮错误收口，所以缺轮次号一律丢弃。
     */
    private boolean belongsToCurrentTurn(long turn) {
        return turn >= 0 && currentTurn >= 0 && turn == currentTurn;
    }

    private void assistantMessage(JsonNode data) {
        StringBuilder messageText = new StringBuilder();
        for (JsonNode block : data.path("message").path("content")) {
            if ("text".equals(block.path("type").asText())) {
                messageText.append(block.path("text").asText(""));
            }
        }
        if (!messageText.isEmpty()) {
            if (!text.isEmpty()) {
                text.append("\n\n");
            }
            text.append(messageText);
        }
        JsonNode usage = data.path("usage");
        if (usage.isObject()) {
            inputTokens += usage.path("inputTokens").asLong(0);
            outputTokens += usage.path("outputTokens").asLong(0);
        }
    }

    private void turnEnded(JsonNode data) {
        if (finished) {
            return;
        }
        TurnObserver current = observer;
        if (current == null) {
            return;
        }
        String kind = data.path("reason").path("kind").asText("");
        String message = errorMessage(data);
        TurnResult.Status status = switch (kind) {
            case "completed" -> TurnResult.Status.FINISHED;
            case "interrupted" -> TurnResult.Status.INTERRUPTED;
            case "aborted", "blocked", "max-tokens", "forked" -> TurnResult.Status.ABORTED;
            default -> TurnResult.Status.FAILED;
        };
        String error = null;
        if (status == TurnResult.Status.FAILED) {
            error = message.isBlank()
                    ? "DSH turn ended: " + (kind.isBlank() ? "unknown" : kind) : message;
        }
        TurnResult result = new TurnResult(
                status, text.toString(), error, usage());
        clear();
        current.onFinished(result);
    }

    private Usage usage() {
        return new Usage(inputTokens, outputTokens);
    }

    /** 真实 DSH 0.2.3 把原因放在 {@code reason.error.message}；兼容旧的 {@code reason.message}。 */
    private static String errorMessage(JsonNode data) {
        JsonNode reason = data.path("reason");
        String nested = reason.path("error").path("message").asText("");
        return nested.isBlank() ? reason.path("message").asText("") : nested;
    }

    private void clear() {
        runId = null;
        observer = null;
        text.setLength(0);
        inputTokens = 0;
        outputTokens = 0;
        started = false;
        currentTurn = -1;
        finished = false;
    }
}
