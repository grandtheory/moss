package io.github.grandtheory.moss.portal.node;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class NodeAssetCacheTest {

    @Test
    void cachesByKeyAndEvictsLeastRecentlyUsedByBytes() {
        NodeAssetCache cache = new NodeAssetCache(20);
        cache.put("a", new NodeAssetCache.Entry(200, Map.of(), new byte[8]));
        cache.put("b", new NodeAssetCache.Entry(200, Map.of(), new byte[8]));
        assertThat(cache.get("a")).isNotNull();
        cache.put("c", new NodeAssetCache.Entry(200, Map.of(), new byte[8]));
        assertThat(cache.get("b")).isNull();
        assertThat(cache.get("a")).isNotNull();
        assertThat(cache.get("c")).isNotNull();
        NodeAssetCache.Stats stats = cache.stats();
        assertThat(stats.entries()).isEqualTo(2);
        assertThat(stats.bytes()).isLessThanOrEqualTo(20);
        assertThat(stats.hits()).isEqualTo(3);
        assertThat(stats.misses()).isEqualTo(1);
    }

    @Test
    void skipsEntryLargerThanBudget() {
        NodeAssetCache cache = new NodeAssetCache(4);
        cache.put("big", new NodeAssetCache.Entry(200, Map.of(), new byte[5]));
        assertThat(cache.get("big")).isNull();
        assertThat(cache.stats().entries()).isZero();
    }
}
