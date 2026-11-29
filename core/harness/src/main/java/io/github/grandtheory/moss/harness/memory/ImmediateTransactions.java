package io.github.grandtheory.moss.harness.memory;

import java.util.function.Supplier;

import io.github.grandtheory.moss.application.port.TransactionRunner;

/** 内存模式的事务：直接执行，不做提交/回滚。 */
public final class ImmediateTransactions implements TransactionRunner {

    @Override
    public <T> T run(Supplier<T> work) {
        return work.get();
    }
}
