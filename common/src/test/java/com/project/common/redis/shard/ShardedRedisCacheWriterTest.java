package com.project.common.redis.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.cache.CacheStatisticsCollector;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * docs/120 §5 단위 ④ ~ ⑥ · §12-3 — 두 링 기간의 지우기 · clean · 차단기 · 지우기 부분 실패.
 * [JA] 二つのリングの削除 · clean · ブレーカー · 削除の部分失敗。
 */
@DisplayName("ShardedRedisCacheWriter — 주인 하나에 읽기 · 쓰기, 두 링의 주인에 지우기, 차단기, 부분 실패")
class ShardedRedisCacheWriterTest {

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final List<String> evictFailures = new ArrayList<>();
    private final Map<String, RedisCacheWriter> mocks = new HashMap<>();

    private CacheShards shards(String current, String previous) {
        return new CacheShards(new CacheShardRing(CacheShardRing.parse(current)),
                previous == null ? null : new CacheShardRing(CacheShardRing.parse(previous)),
                s -> mock(RedisConnectionFactory.class), now::get, (shard, cache) -> evictFailures.add(shard + "/" + cache));
    }

    private ShardedRedisCacheWriter writer(CacheShards s) {
        return new ShardedRedisCacheWriter(s, id -> mocks.computeIfAbsent(id, x -> {
            RedisCacheWriter w = mock(RedisCacheWriter.class);
            when(w.withStatisticsCollector(any())).thenReturn(w);
            return w;
        }), CacheStatisticsCollector.none());
    }

    private static byte[] k(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 옛 링(a, b)과 지금 링(a, b, c)에서 주인이 바뀐 키 하나. */
    // [JA] 古いリング(a, b)と今のリング(a, b, c)で主が変わったキー一つ。
    private static String movedKey(CacheShards s) {
        for (int i = 0; i < 10_000; i++) {
            if (s.evictTargets(k("products::" + i)).size() == 2) return "products::" + i;
        }
        throw new AssertionError("두 링 기간인데 지우기 대상이 둘인 키가 없다 — 옛 주인을 빼먹었다");
    }

    @Test
    @DisplayName("읽기 · 쓰기는 지금 링의 주인 하나에만")
    void readWriteToOwner() {
        CacheShards s = shards("a@a:1,b@b:1,c@c:1", null);
        ShardedRedisCacheWriter w = writer(s);
        for (int i = 0; i < 50; i++) {
            byte[] key = k("search_cache::q" + i);
            w.put("search_cache", key, k("v"), Duration.ofMinutes(1));
            verify(mocks.get(s.owner(key))).put(eq("search_cache"), eq(key), any(), any());
            for (String other : List.of("a", "b", "c")) {
                if (!other.equals(s.owner(key))) verify(mocks.get(other), never()).put(eq("search_cache"), eq(key), any(), any());
            }
        }
    }

    @Test
    @DisplayName("④ 두 링 기간의 remove 는 옛 주인 · 새 주인 모두에(롤링 중 옛 파드가 옛 주인에만 지우는 일을 막는다)")
    void twoRingRemove() {
        CacheShards s = shards("a@a:1,b@b:1,c@c:1", "a@a:1,b@b:1");
        ShardedRedisCacheWriter w = writer(s);
        String key = movedKey(s);
        List<String> targets = s.evictTargets(k(key));
        w.remove("products", k(key));
        assertThat(targets).hasSize(2).contains("c");
        for (String id : targets) verify(mocks.get(id)).remove("products", k(key));
        // 읽기는 새 링만 / [JA] 読みは新しいリングだけ
        w.get("products", k(key));
        verify(mocks.get(s.owner(k(key)))).get("products", k(key));
    }

    @Test
    @DisplayName("⑤ clean(allEntries)은 두 링의 모든 샤드에")
    void cleanAllShards() {
        CacheShards s = shards("a@a:1,c@c:1", "a@a:1,b@b:1");
        ShardedRedisCacheWriter w = writer(s);
        w.clean("search_cache", k("search_cache::*"));
        for (String id : List.of("a", "b", "c")) verify(mocks.get(id)).clean("search_cache", k("search_cache::*"));
    }

    @Test
    @DisplayName("⑥ 차단기 — 연속 실패 5회 뒤 그 샤드에 묻지 않고 바로 없음 · 30초 뒤 다시 묻는다")
    void breaker() {
        CacheShards s = shards("a@a:1", null);
        ShardedRedisCacheWriter w = writer(s);
        RedisCacheWriter a = mocks.get("a");
        when(a.get(eq("products"), any())).thenThrow(new RedisConnectionFailureException("down"));
        for (int i = 0; i < ShardBreaker.FAILURES; i++) {
            assertThatThrownBy(() -> w.get("products", k("products::1"))).isInstanceOf(RedisConnectionFailureException.class);
        }
        assertThat(w.get("products", k("products::1"))).isNull();
        w.put("products", k("products::1"), k("v"), Duration.ofMinutes(1));
        verify(a, times(ShardBreaker.FAILURES)).get(eq("products"), any());
        verify(a, never()).put(any(), any(), any(), any());

        now.addAndGet(TimeUnit.SECONDS.toNanos(ShardBreaker.OPEN_SECONDS));
        when(a.get(eq("products"), any())).thenReturn(k("v"));
        assertThat(w.get("products", k("products::1"))).isEqualTo(k("v"));
        assertThat(s.breaker("a").isOpen()).isFalse();
    }

    @Test
    @DisplayName("§12-3 지우기가 한 번 실패하면 다시 시도해 지운다 — 계수기는 그대로")
    void evictRetriedOnce() {
        CacheShards s = shards("a@a:1", null);
        ShardedRedisCacheWriter w = writer(s);
        doThrow(new RedisConnectionFailureException("blip")).doNothing().when(mocks.get("a")).remove("products", k("products::1"));
        w.remove("products", k("products::1"));
        verify(mocks.get("a"), times(2)).remove("products", k("products::1"));
        assertThat(evictFailures).isEmpty();
    }

    @Test
    @DisplayName("§12-3 다시 시도도 실패하면 세고 · 다른 샤드는 지우고 · 마지막에 던진다(→ CacheErrorHandler 경고)")
    void evictPartialFailure() {
        CacheShards s = shards("a@a:1,b@b:1", null);
        ShardedRedisCacheWriter w = writer(s);
        doThrow(new RedisConnectionFailureException("down")).when(mocks.get("a")).clean(eq("search_cache"), any());
        assertThatThrownBy(() -> w.clean("search_cache", k("search_cache::*"))).isInstanceOf(RedisConnectionFailureException.class);
        verify(mocks.get("b")).clean(eq("search_cache"), any());
        assertThat(evictFailures).containsExactly("a/search_cache");
    }

    @Test
    @DisplayName("차단기가 열린 샤드의 지우기는 묻지 않고 센다")
    void evictOnOpenShardCounted() {
        CacheShards s = shards("a@a:1", null);
        ShardedRedisCacheWriter w = writer(s);
        for (int i = 0; i < ShardBreaker.FAILURES; i++) s.breaker("a").failure();
        w.remove("products", k("products::1"));
        verify(mocks.get("a"), never()).remove(any(), any());
        assertThat(evictFailures).containsExactly("a/products");
    }
}
