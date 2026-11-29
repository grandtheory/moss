package io.github.grandtheory.moss.harness;

import java.util.concurrent.atomic.AtomicInteger;

import io.github.grandtheory.moss.application.port.UidAllocator;

/** 进程内 UID 分配；v2 没有持久化，重启会从起点重来。 */
public final class AtomicUidAllocator implements UidAllocator {

    private final AtomicInteger next;

    public AtomicUidAllocator(int firstUid) {
        this.next = new AtomicInteger(firstUid);
    }

    @Override
    public int allocate() {
        return next.getAndIncrement();
    }
}
