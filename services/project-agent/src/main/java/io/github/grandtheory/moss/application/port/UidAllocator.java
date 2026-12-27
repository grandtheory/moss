package io.github.grandtheory.moss.application.port;

/**
 * Principal 的系统 UID 分配。必须返回非 root、唯一、稳定的正整数；
 * 具体来源（数据库序列 / 配置区间）由适配器决定。
 */
@FunctionalInterface
public interface UidAllocator {

    int allocate();
}
