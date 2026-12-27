package io.github.grandtheory.moss.portal.node;

import java.util.LinkedHashMap;
import java.util.Map;

/** 节点静态资源字节缓存（按 nodeId+dshVersion+path+encoding 隔离，LRU 按字节淘汰）。 */
public final class NodeAssetCache {

    public record Entry(int status, Map<String, String> headers, byte[] body) {
    }

    public record Stats(long entries, long bytes, long hits, long misses) {
    }

    private final long maxBytes;
    private final LinkedHashMap<String, Entry> entries =
            new LinkedHashMap<>(32, 0.75f, true);
    private long usedBytes;
    private long hits;
    private long misses;

    public NodeAssetCache(long maxBytes) {
        this.maxBytes = Math.max(0, maxBytes);
    }

    public synchronized Entry get(String key) {
        Entry hit = entries.get(key);
        if (hit == null) {
            misses++;
            return null;
        }
        hits++;
        return hit;
    }

    public synchronized void put(String key, Entry entry) {
        if (maxBytes <= 0 || entry == null || entry.body() == null
                || entry.body().length > maxBytes) {
            return;
        }
        Entry previous = entries.remove(key);
        if (previous != null) {
            usedBytes -= sizeOf(previous);
        }
        entries.put(key, entry);
        usedBytes += sizeOf(entry);
        while (usedBytes > maxBytes) {
            var eldest = entries.entrySet().iterator().next();
            entries.remove(eldest.getKey());
            usedBytes -= sizeOf(eldest.getValue());
        }
    }

    public synchronized Stats stats() {
        return new Stats(entries.size(), usedBytes, hits, misses);
    }

    private static long sizeOf(Entry entry) {
        long size = entry.body() == null ? 0 : entry.body().length;
        if (entry.headers() != null) {
            for (Map.Entry<String, String> header : entry.headers().entrySet()) {
                size += (header.getKey() == null ? 0 : header.getKey().length())
                        + (header.getValue() == null ? 0 : header.getValue().length());
            }
        }
        return size;
    }
}
