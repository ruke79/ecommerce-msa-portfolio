package com.project.cart_service.service;

import com.project.common.redis.shard.CacheShards;
import com.project.common.redis.shard.ShardBreaker;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * 장바구니 캐시의 읽기 · 쓰기 · 지우기 한 곳(docs/120 §4-3) — 캐시층 샤드({@link CacheShards})가 있으면 키의 주인 샤드에, 없으면(스위치 빈
 * 값) 공용 Redis 의 {@code redisTemplate} 그대로(예전과 같은 동작).
 *
 * <p>샤드가 있을 때: 읽기 실패 · 차단기 열림은 '없음'(→ DB 에서 다시 만든다 — 진실은 cart DB), 쓰기 실패는 버린다, 지우기는 두 링의 주인
 * 모두에 한 번 다시 시도까지(§12-3 — 그래도 실패면 30분 수명 안에 풀린다). 장바구니가 상태층에 남지 않으므로 캐시가 불어나도 세션 · 잠금과
 * 메모리를 다투지 않는다(C1-0 재현 — {@code CacheEvictsSessionsReproTest}).
 *
 * <p>[JA] カートキャッシュの入口 — シャードがあれば主のシャードへ、なければ共用 Redis のまま。読み失敗は「なし」、書き失敗は捨てる、
 * 削除は二つのリングの主へ一度だけ再試行まで。
 */
@Slf4j
public class CartCacheStore {

    private final RedisTemplate<String, Object> shared;
    private final CacheShards shards;
    private final Map<String, RedisTemplate<String, Object>> templates = new HashMap<>();

    public CartCacheStore(RedisTemplate<String, Object> shared, CacheShards shards) {
        this.shared = shared;
        this.shards = shards;
        if (shards != null) {
            for (String id : shards.allIds()) {
                RedisTemplate<String, Object> t = new RedisTemplate<>();
                t.setConnectionFactory(shards.factory(id));
                // 공용 템플릿과 같은 직렬화 — 값 모양이 같다 / [JA] 共用テンプレートと同じシリアライザ
                t.setKeySerializer(shared.getKeySerializer());
                t.setValueSerializer(shared.getValueSerializer());
                t.afterPropertiesSet();
                templates.put(id, t);
            }
        }
    }

    public Object get(String key) {
        if (shards == null) return shared.opsForValue().get(key);
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return null;
        try {
            Object v = templates.get(id).opsForValue().get(key);
            b.success();
            return v;
        } catch (RuntimeException e) {
            b.failure();
            log.warn("장바구니 캐시 읽기 실패 — DB 에서 만든다. shard={} ({})", id, e.getClass().getSimpleName());
            return null;
        }
    }

    public void set(String key, Object value, Duration ttl) {
        if (shards == null) {
            shared.opsForValue().set(key, value, ttl);
            return;
        }
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return;
        try {
            templates.get(id).opsForValue().set(key, value, ttl);
            b.success();
        } catch (RuntimeException e) {
            b.failure();
            log.warn("장바구니 캐시 쓰기 실패 — 응답은 그대로. shard={} ({})", id, e.getClass().getSimpleName());
        }
    }

    public void delete(String key) {
        if (shards == null) {
            shared.delete(key);
            return;
        }
        List<String> targets = shards.evictTargets(key);
        for (String id : targets) {
            ShardBreaker b = shards.breaker(id);
            if (b.allow() && deleteOnce(id, key, b)) continue;
            if (b.allow() && deleteOnce(id, key, b)) continue;    // 한 번 다시 / [JA] 一度だけ再試行
            log.warn("장바구니 캐시 지우기 실패 — 30분 수명 안에 풀린다. shard={}", id);
        }
    }

    private boolean deleteOnce(String id, String key, ShardBreaker b) {
        try {
            templates.get(id).delete(key);
            b.success();
            return true;
        } catch (RuntimeException e) {
            b.failure();
            return false;
        }
    }
}
