package io.github.grandtheory.moss.harness.support;

import java.util.concurrent.atomic.AtomicInteger;

import io.github.grandtheory.moss.application.port.UidAllocator;

/** 从固定起点递增分配 UID。 */
public final class SequentialUidAllocator implements UidAllocator {

    private final AtomicInteger next;

    public SequentialUidAllocator(int firstUid) {
        this.next = new AtomicInteger(firstUid);
    }

    @Override
    public int allocate() {
        return next.getAndIncrement();
    }
}
