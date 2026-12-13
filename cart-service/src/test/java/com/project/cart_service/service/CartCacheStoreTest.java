package com.project.cart_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.project.common.redis.shard.CacheShardRing;
import com.project.common.redis.shard.CacheShards;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * docs/120 §4-3 — 장바구니 캐시 입구: 스위치 빈 값이면 공용 redisTemplate 그대로, 샤드가 있으면 공용 Redis 에 손대지 않고 샤드에만 ·
 * 읽기 실패는 '없음'(→ DB) · 지우기는 두 링의 주인 모두.
 * [JA] カートキャッシュの入口 — 空なら共用のまま、シャードがあれば共用に触れずシャードだけ。
 */
@DisplayName("CartCacheStore — 꺼짐이면 공용 그대로 · 켜짐이면 샤드에만, 읽기 실패는 없음, 지우기는 두 링")
class CartCacheStoreTest {

    @SuppressWarnings("unchecked")
    private static RedisTemplate<String, Object> shared() {
        RedisTemplate<String, Object> t = mock(RedisTemplate.class);
        when(t.getKeySerializer()).thenReturn((org.springframework.data.redis.serializer.RedisSerializer) new StringRedisSerializer());
        when(t.getValueSerializer()).thenReturn((org.springframework.data.redis.serializer.RedisSerializer) new StringRedisSerializer());
        when(t.opsForValue()).thenReturn(mock(ValueOperations.class));
        return t;
    }

    private final Map<String, RedisConnection> conns = new HashMap<>();

    private final java.util.Set<String> dead = new java.util.HashSet<>();

    private CacheShards shards(String current, String also) {
        return new CacheShards(new CacheShardRing(CacheShardRing.parse(current)),
                also == null ? null : new CacheShardRing(CacheShardRing.parse(also)),
                s -> {
                    RedisConnectionFactory f = mock(RedisConnectionFactory.class);
                    RedisConnection c = mock(RedisConnection.class, org.mockito.Answers.RETURNS_DEEP_STUBS);
                    when(f.getConnection()).thenAnswer(inv -> {
                        if (dead.contains(s.id())) throw new RedisConnectionFailureException("down");
                        return c;
                    });
                    conns.put(s.id(), c);
                    return f;
                }, System::nanoTime, (a, b) -> { });
    }

    @Test
    @DisplayName("스위치 빈 값 — 공용 redisTemplate 그대로(예전과 같은 동작)")
    void offUsesShared() {
        RedisTemplate<String, Object> t = shared();
        CartCacheStore store = new CartCacheStore(t, null);
        store.set("carts::1", "v", Duration.ofMinutes(30));
        store.delete("carts::1");
        verify(t.opsForValue()).set("carts::1", "v", Duration.ofMinutes(30));
        verify(t).delete("carts::1");
    }

    @Test
    @DisplayName("켜짐 — 공용 Redis 에 손대지 않는다 · 샤드가 죽으면 읽기는 없음(→ DB)")
    void onNeverTouchesShared() {
        RedisTemplate<String, Object> t = shared();
        CacheShards s = shards("a@a:1", null);
        CartCacheStore store = new CartCacheStore(t, s);
        dead.add("a");
        assertThat(store.get("carts::1")).isNull();
        store.delete("carts::1");
        verify(t, never()).opsForValue();
        verify(t, never()).delete(any(String.class));
    }

    @Test
    @DisplayName("두 링 기간 — 지우기는 두 주인 모두")
    void deleteBothRings() {
        CacheShards s = shards("a@a:1,b@b:1,c@c:1", "a@a:1,b@b:1");
        CartCacheStore store = new CartCacheStore(shared(), s);
        String key = null;
        for (int i = 0; i < 10_000 && key == null; i++) {
            if (s.evictTargets("carts::" + i).size() == 2) key = "carts::" + i;
        }
        assertThat(key).isNotNull();
        store.delete(key);
        for (String id : s.evictTargets(key)) {
            verify(conns.get(id).keyCommands()).del(any(byte[][].class));
        }
    }
}
