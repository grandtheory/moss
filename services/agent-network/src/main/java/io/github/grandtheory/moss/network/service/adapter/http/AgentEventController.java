package io.github.grandtheory.moss.network.service.adapter.http;

import io.github.grandtheory.moss.network.service.application.DirectoryService;
import io.github.grandtheory.moss.network.service.application.EventService;
import io.github.grandtheory.moss.network.service.application.port.CallerAuthenticator;
import io.github.grandtheory.moss.network.service.application.port.LiveSessionControl;
import io.github.grandtheory.moss.network.service.domain.AgentEvent;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/agents/{agentId}")
public class AgentEventController {
    private final EventService events;
    private final DirectoryService directory;
    private final CallerAuthenticator callers;
    private final LiveSessionControl liveSessions;

    public AgentEventController(EventService events, DirectoryService directory,
                                CallerAuthenticator callers, LiveSessionControl liveSessions) {
        this.events = events;
        this.directory = directory;
        this.callers = callers;
        this.liveSessions = liveSessions;
    }

    @GetMapping("/events")
    public List<AgentEvent> events(
            @PathVariable String agentId,
            @RequestParam String streamId,
            @RequestParam(required = false) Long sinceSeq,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        directory.getActive(agentId);
        return events.events(agentId, streamId, sinceSeq == null ? 0L : sinceSeq);
    }

    @GetMapping("/snapshot")
    public EventService.Snapshot snapshot(
            @PathVariable String agentId,
            @RequestParam String streamId,
            @RequestParam(required = false) Long sinceSeq,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        directory.getActive(agentId);
        return events.snapshot(agentId, streamId, sinceSeq == null ? 0L : sinceSeq);
    }

    @GetMapping(path = "/streams/{streamId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @PathVariable String agentId,
            @PathVariable String streamId,
            @RequestParam(required = false) Long sinceSeq,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        directory.getActive(agentId);
        long queryCursor = sinceSeq != null ? sinceSeq : 0L;
        long headerCursor = parseSeq(lastEventId);
        // EventSource reconnects reuse the original URL query; Last-Event-ID must never move
        // the cursor backwards behind an explicitly remembered position.
        long cursor = Math.max(queryCursor, headerCursor);
        SseEmitter emitter = new SseEmitter(30 * 60 * 1000L);
        String subscriptionId = "sub-" + UUID.randomUUID();
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean liveSubscribed = new AtomicBoolean();
        AtomicLong deliveredSeq = new AtomicLong(cursor);
        AtomicReference<AutoCloseable> subscription = new AtomicReference<>();
        Object lifecycle = new Object();
        Runnable cleanup = () -> {
            if (closed.compareAndSet(false, true)) {
                AutoCloseable current;
                boolean unsubscribe;
                synchronized (lifecycle) {
                    current = subscription.getAndSet(null);
                    unsubscribe = liveSubscribed.getAndSet(false);
                }
                if (current != null) {
                    try {
                        current.close();
                    } catch (Exception ignored) {
                        // best effort
                    }
                }
                if (unsubscribe) {
                    liveSessions.unsubscribe(agentId, subscriptionId);
                }
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());
        try {
            AutoCloseable sub = events.subscribe(agentId, streamId, cursor, event -> {
                if (closed.get()) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event()
                            .id(String.valueOf(event.sequence()))
                            .name("event")
                            .data(event));
                    deliveredSeq.accumulateAndGet(event.sequence(), Math::max);
                    liveSessions.updateSubscriptionCursor(agentId, subscriptionId, event.sequence());
                } catch (Exception exception) {
                    cleanup.run();
                    emitter.completeWithError(exception);
                }
            });
            subscription.set(sub);
            boolean closeSub = false;
            boolean doSubscribe = false;
            synchronized (lifecycle) {
                if (closed.get()) {
                    closeSub = true;
                } else {
                    doSubscribe = true;
                }
            }
            if (closeSub) {
                // Close outside the lifecycle lock: listeners invoked under the stream monitor may
                // be waiting for lifecycle in cleanup(), and sub.close() acquires the stream monitor.
                closeQuietly(sub);
                return emitter;
            }
            if (doSubscribe) {
                // Never hold lifecycle while writing to the target WebSocket; a slow target must
                // not block SSE cleanup/stream locks.
                try {
                    liveSessions.subscribe(agentId, subscriptionId, streamId, deliveredSeq.get());
                } catch (RuntimeException exception) {
                    liveSessions.unsubscribe(agentId, subscriptionId);
                    throw exception;
                }
                boolean unsubscribeNow = false;
                synchronized (lifecycle) {
                    if (closed.get()) {
                        unsubscribeNow = true;
                    } else {
                        liveSubscribed.set(true);
                    }
                }
                if (unsubscribeNow) {
                    liveSessions.unsubscribe(agentId, subscriptionId);
                    return emitter;
                }
                // Re-read after subscribe registration so a live event delivered in the meantime
                // cannot leave the hub cursor behind deliveredSeq.
                liveSessions.updateSubscriptionCursor(agentId, subscriptionId, deliveredSeq.get());
            }
        } catch (Exception exception) {
            cleanup.run();
            if (exception instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            emitter.completeWithError(exception);
        }
        return emitter;
    }

    private static long parseSeq(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException exception) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "invalid Last-Event-ID");
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // best effort
        }
    }
}
