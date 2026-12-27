package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;

/**
 * Session 绑定信息；正文由存储面（DSH JSONL）保存。
 *
 * <p>实现必须把同一 scope 的首次创建串行化：并发首次进入只能产生一条未结束
 * 会话（例如 PG 部分唯一索引 + 冲突后重读）。否则同一用户的状态会分裂到两条会话。
 */
public interface SessionStore {

    Optional<Session> find(String sessionId);

    /** 该 Principal 当前未结束的 MAIN；没有就是还没有主会话。 */
    Optional<Session> findMain(String tenantId, String principalId);

    /** 该 Task 下的 Worker；一个 Task 可以有 1..N 条。 */
    List<Session> listByTask(String tenantId, String principalId, String taskId);

    /**
     * 采纳 root Session：只用于没有 MAIN 时的首条主会话。
     *
     * <p>同一 id 已被 {@link #adoptWorker} 挂到 Task 时，本方法不得把 task_id/parent
     * 覆盖回 NULL：DSH 的 {@code session/created} 与人工链接可能并发到达。
     */
    void adoptRoot(Session session);

    /** 采纳 session_spawn 创建的 Worker：role=WORKER，带 task_id/parent/label。 */
    void adoptWorker(Session session);

    /** 该 scope 下最近活跃、且未结束的会话。 */
    Optional<Session> findLatestResumable(SessionScope scope);

    /**
     * 该 scope 下最近活跃的 Moss 自建会话。
     *
     * <p>DSH 采纳的 Web 会话不能被飞书/CLI 的“当前会话”解析选中；每个实现都必须
     * 排除 {@code source='DSH'}，不能退化为 {@link #findLatestResumable}。
     */
    Optional<Session> findLatestMossResumable(SessionScope scope);

    /**
     * 取该 scope 的未结束会话；没有就用候选 id 创建一条。
     *
     * <p>并发调用只产生一条会话，且返回的是真正落库的那一条。
     */
    Session findOrCreate(SessionScope scope, String candidateSessionId, Instant at);

    void save(Session session);

    /**
     * 采纳外部 Runtime 已创建的会话；与 {@link #save} 的区别是来源标记。
     *
     * <p>DSH 采纳的会话允许同一 scope 有多个未结束会话；Moss 自己创建的会话仍
     * 保持“一个 scope 一个当前会话”。默认实现按普通 save 处理，PG 实现会写
     * {@code source='DSH'}。
     */
    default void adopt(Session session) {
        save(session);
    }

    /**
     * 把外部 Runtime 重新出现的已结束会话拉回 ACTIVE。
     *
     * <p>默认实现通过 save 覆盖；PG 实现直接更新 source='DSH' 的行。只应在
     * {@link io.github.grandtheory.moss.application.SessionService#adopt} 的路径调用。
     */
    default void revive(String sessionId, Instant at) {
        find(sessionId).ifPresent(session -> save(session.withStatus(SessionStatus.ACTIVE, at)));
    }

    /** 记录一次活动；只更新元数据，不触碰正文。 */
    void touch(String sessionId, Instant at);

    /** 更新会话标题；空白标题归一为 null。 */
    void updateTitle(String sessionId, String title);

    /** 更新已读游标（只增不减由服务层保证）。 */
    void updateLastReadSeq(String sessionId, long lastReadSeq);

    /** 更新本地会话归档时间；null 表示取消归档。 */
    default void updateArchivedAt(String sessionId, Instant archivedAt) {
        throw new UnsupportedOperationException("archive not supported");
    }
}
