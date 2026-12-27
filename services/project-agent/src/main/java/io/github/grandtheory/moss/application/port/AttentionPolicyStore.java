package io.github.grandtheory.moss.application.port;

import java.util.List;

import io.github.grandtheory.moss.domain.AttentionPolicy;

/** 每个 Principal 的策略覆盖；未命中时由内置默认策略补齐。 */
public interface AttentionPolicyStore {

    List<AttentionPolicy> list(String tenantId, String principalId);

    /** 只在没有该 producer + kind 时插入；返回是否插入。 */
    boolean insertIfAbsent(String tenantId, String principalId, AttentionPolicy policy);

    /** 显式覆盖；已存在则更新。 */
    void save(String tenantId, String principalId, AttentionPolicy policy);
}
