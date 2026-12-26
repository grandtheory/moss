package io.github.grandtheory.moss.application;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.TenancyAccessException;

/**
 * 渠道/CLI 共用的入口：身份进入、跑一轮、停止或结束会话。
 *
 * <p>只做用例编排，不认识 DSH 进程、事件或传输。v6 的 {@link #submit} 是阻塞实现；
 * v7 的 turnId/事件流在它外面加适配器，stop 语义直接复用。
 */
public final class TurnGateway {

    private static final Logger log = LoggerFactory.getLogger(TurnGateway.class);

    private final TenancyService tenancy;
    private final TurnService turns;
    private final SessionService sessions;
    private final KernelPort kernel;

    public TurnGateway(TenancyService tenancy, TurnService turns,
                       SessionService sessions, KernelPort kernel) {
        this.tenancy = tenancy;
        this.turns = turns;
        this.sessions = sessions;
        this.kernel = kernel;
    }

    /** 渠道身份进入：首次自动建档，然后跑一轮。 */
    public TurnResult submit(String tenantId, String provider,
                             String externalId, String displayName, String text) {
        return submit(tenancy.enter(tenantId, provider, externalId, displayName), text);
    }

    /** 已解析 context 的一轮；供渠道在多次 turn 之间复用同一个 Session。 */
    public TurnResult submit(TenancyContext context, String text) {
        TenancyContext live = requireLiveContext(context);
        return turns.run(live, text);
    }

    /** 同 {@link #submit(TenancyContext, String)}，并把本轮事件交给渠道。 */
    public TurnResult submit(TenancyContext context, String text, Consumer<TurnEvent> events) {
        TenancyContext live = requireLiveContext(context);
        return turns.run(live, text, events);
    }

    /**
     * 按 sessionId 定向提交一轮（Project Agent 会话级入口），不切到当前默认会话。
     *
     * <p>每次进入都重新校验身份与会话归属/可续跑；{@code onAccepted} 在内核受理后回调。
     */
    public TurnResult submitSession(String tenantId, String principalId, String sessionId,
                                    String text, Consumer<TurnEvent> events,
                                    Runnable onAccepted) {
        return submitSession(tenantId, principalId, sessionId, text, events, onAccepted, null);
    }

    public TurnResult submitSession(String tenantId, String principalId, String sessionId,
                                    String text, Consumer<TurnEvent> events,
                                    Runnable onAccepted, BooleanSupplier cancelled) {
        TenancyContext live = tenancy.enterSession(tenantId, principalId, sessionId);
        return turns.run(live, text, events, onAccepted, cancelled);
    }

    /** 关闭该 Session 的 Runtime，不结束 Session；在途轮次收口为 STOPPED。 */
    public void stop(TenancyContext context) {
        TenancyContext live = requireLiveContext(context);
        kernel.stop(live.session().sessionId());
    }

    /** 先标记 Session ENDED，再关闭 Runtime；之后不能续跑。 */
    public void endSession(TenancyContext context) {
        TenancyContext live = requireLiveContext(context);
        String sessionId = live.session().sessionId();
        sessions.end(sessionId);
        kernel.stop(sessionId);
        log.info("session ended session={}", sessionId);
    }

    /**
     * 每次调用都重新进入归属链并确认 Session 仍可续跑。
     *
     * <p>渠道可能持有上一次的 context；end 之后旧快照仍显示 ACTIVE，
     * Principal/Workspace/Agent 也可能在期间被停用，不能拿旧快照直接开 Runtime。
     */
    private TenancyContext requireLiveContext(TenancyContext context) {
        if (context == null) {
            throw new IllegalArgumentException("context 不能为空");
        }
        Session current = sessions.requireResumable(context.session().sessionId());
        TenancyContext fresh = tenancy.enterAs(
                context.tenant().tenantId(), context.principal().principalId());
        if (!fresh.session().sessionId().equals(current.sessionId())) {
            // requireResumable 之后 session 被结束/替换：enterAs 可能开了新会话，不能静默续跑旧上下文。
            throw new TenancyAccessException(
                    "Session 已结束或被替换: " + current.sessionId());
        }
        return fresh;
    }
}
