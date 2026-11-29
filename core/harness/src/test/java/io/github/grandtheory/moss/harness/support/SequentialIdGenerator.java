package io.github.grandtheory.moss.harness.support;

import java.util.concurrent.atomic.AtomicInteger;

import io.github.grandtheory.moss.application.port.IdGenerator;

/** 可预测的 id：{@code p_1}、{@code ws_2}、{@code s_3}。 */
public final class SequentialIdGenerator implements IdGenerator {

    private final AtomicInteger counter = new AtomicInteger();

    @Override
    public String next(String prefix) {
        return prefix + counter.incrementAndGet();
    }
}
