package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;

/**
 * Session 绑定信息；正文由存储面（DSH JSONL）保存。
 *
 * <p>实现必须把同一 scope 的首次创建串行化：并发首次进入只能产生一条未结束
 * 会话（例如 PG 部分唯一索引 + 冲突后重读）。否则同一用户的状态会分裂到两条会话。
 */
public interface SessionStore {

    Optional<Session> find(String sessionId);

    /** 该 scope 下最近活跃、且未结束的会话。 */
    Optional<Session> findLatestResumable(SessionScope scope);

    void save(Session session);

    /** 记录一次活动；只更新元数据，不触碰正文。 */
    void touch(String sessionId, Instant at);
}
