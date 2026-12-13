package com.project.common.redis.shard;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * docs/120 §5 단위 ⑦ — 스위치: {@code CACHE_REDIS_SHARDS} 가 비면(매니페스트 기본) 샤드가 없다 → 캐시는 공용 Redis 그대로.
 * [JA] スイッチ — 空ならシャードなし(キャッシュは共用 Redis のまま)。
 */
@DisplayName("CacheShardsAutoConfiguration — 빈 값이면 꺼짐 · 값이 있으면 샤드 · 지표는 기동 때 0")
class CacheShardsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CacheShardsAutoConfiguration.class))
            .withBean(SimpleMeterRegistry.class);

    @Test
    @DisplayName("⑦ 빈 값 · 없음이면 CacheShards 가 없다")
    void offWhenBlank() {
        runner.run(c -> assertThat(c).doesNotHaveBean(CacheShards.class));
        runner.withPropertyValues("CACHE_REDIS_SHARDS=").run(c -> assertThat(c).doesNotHaveBean(CacheShards.class));
        runner.withPropertyValues("CACHE_REDIS_SHARDS=  ").run(c -> assertThat(c).doesNotHaveBean(CacheShards.class));
    }

    @Test
    @DisplayName("값이 있으면 샤드 · 두 링 · 차단기 지표가 0 으로 생긴다(연결은 게으르다 — Redis 없이 뜬다)")
    void onWithShards() {
        runner.withPropertyValues("CACHE_REDIS_SHARDS=s0@cache-redis-0.redis.svc:6379",
                        "CACHE_REDIS_SHARDS_EVICT_ALSO=s0@cache-redis-0.redis.svc:6379,s1@cache-redis-1.redis.svc:6379")
                .run(c -> {
                    CacheShards s = c.getBean(CacheShards.class);
                    assertThat(s.allIds()).containsExactly("s0", "s1");
                    assertThat(s.twoRings()).isTrue();
                    SimpleMeterRegistry m = c.getBean(SimpleMeterRegistry.class);
                    assertThat(m.get("cache_shard_breaker_open").tag("shard", "s1").gauge().value()).isZero();
                    assertThat(m.get("cache.shard.evict.failures").tag("shard", "s0").tag("cache", "_any").counter().count()).isZero();
                    assertThat(m.get("cache.shard.evict.failures").tag("shard", "s1").tag("cache", "_any").counter().count())
                            .as("지우기만 하는 링의 샤드도 기동 때 0 — 두 링 기간의 실패가 그 샤드에서 난다").isZero();
                    // 지우기 실패 콜백이 같은 계수기를 올린다 / [JA] 削除失敗のコールバックが同じカウンターを上げる
                    s.countEvictFailure("s1", "products");
                    assertThat(m.get("cache.shard.evict.failures").tag("shard", "s1").tag("cache", "products").counter().count()).isEqualTo(1);
                });
    }
}
