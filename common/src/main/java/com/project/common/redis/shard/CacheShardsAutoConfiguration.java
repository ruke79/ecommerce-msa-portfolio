package com.project.common.redis.shard;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * 캐시층 샤드(docs/120 C1) — {@code CACHE_REDIS_SHARDS} 에 값이 있을 때만. 비어 있으면 아무것도 만들지 않고 캐시는 공용 Redis 그대로다
 * (스위치 — 빈 값으로 배포한 뒤 값을 넣고 catalog · cart 를 다시 띄운다).
 *
 * <ul>
 *   <li>{@code CACHE_REDIS_SHARDS} — {@code id@host:port[*무게]} 쉼표 목록(주소는 이름 — 가드 B-124 ④)
 *   <li>{@code CACHE_REDIS_SHARDS_EVICT_ALSO} — 지우기만 하는 다른 목록(두 링 기간 §4-4 — ① 새 목록 ② 옛 목록, 평소에는 비움)
 *   <li>{@code CACHE_REDIS_PASSWORD} — 없으면 공용 Redis 비밀번호({@code spring.data.redis.password})
 *   <li>{@code CACHE_REDIS_SSL_ENABLED} — 기본 공용 Redis 와 같음({@code spring.data.redis.ssl.enabled}), 신뢰는 JVM 저장소(B-83)
 * </ul>
 * 상태층 연결({@code RedisEndpoints})은 건드리지 않는다. 명령 · 연결 상한 1초(catalog 와 같다 — 캐시는 늦느니 없는 편이 낫다).
 *
 * <p>[JA] {@code CACHE_REDIS_SHARDS} に値があるときだけ。空なら何も作らず、キャッシュは共用 Redis のまま(スイッチ)。状態層の接続は触らない。
 */
@AutoConfiguration
@ConditionalOnClass(name = { "org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory",
        "io.micrometer.core.instrument.MeterRegistry" })
@Conditional(CacheShardsAutoConfiguration.ShardsConfigured.class)
public class CacheShardsAutoConfiguration {

    public static final String SHARDS = "CACHE_REDIS_SHARDS";
    public static final String EVICT_ALSO = "CACHE_REDIS_SHARDS_EVICT_ALSO";
    static final Duration TIMEOUT = Duration.ofSeconds(1);

    @Bean(destroyMethod = "close")
    CacheShards cacheShards(Environment env, ObjectProvider<MeterRegistry> registry) {
        CacheShardRing current = new CacheShardRing(CacheShardRing.parse(env.getProperty(SHARDS)));
        var other = CacheShardRing.parse(env.getProperty(EVICT_ALSO, ""));
        CacheShardRing evictAlso = other.isEmpty() ? null : new CacheShardRing(other);

        String password = env.getProperty("CACHE_REDIS_PASSWORD", env.getProperty("spring.data.redis.password", ""));
        boolean ssl = Boolean.parseBoolean(env.getProperty("CACHE_REDIS_SSL_ENABLED",
                env.getProperty("spring.data.redis.ssl.enabled", "false")));
        MeterRegistry meters = registry.getIfAvailable();
        Map<String, Counter> evictFailures = new ConcurrentHashMap<>();

        CacheShards shards = new CacheShards(current, evictAlso, s -> connect(s, password, ssl), System::nanoTime,
                (shard, cache) -> {
                    if (meters != null) {
                        evictFailures.computeIfAbsent(shard + "|" + cache, k -> Counter.builder("cache_shard_evict_failures")
                                .description("캐시 샤드 지우기 실패(다시 시도 뒤 · 차단기 열림) — docs/120 §12-3")
                                .tag("shard", shard).tag("cache", cache).register(meters)).increment();
                    }
                });
        if (meters != null) {
            for (String id : shards.allIds()) {
                // 기동 때 0 으로 — increase() 경보가 첫 사고를 놓치지 않게(B-101 과 같은 까닭) / [JA] 起動時に 0 で登録
                Counter.builder("cache_shard_evict_failures").tag("shard", id).tag("cache", "_any").register(meters);
                ShardBreaker b = shards.breaker(id);
                Gauge.builder("cache_shard_breaker_open", b, x -> x.isOpen() ? 1 : 0)
                        .description("캐시 샤드 차단기가 열렸는가(1) — 열린 동안 그 몫은 DB 로").tag("shard", id).register(meters);
                Gauge.builder("cache_shard_breaker_opened", b, ShardBreaker::openedCount).tag("shard", id).register(meters);
            }
        }
        return shards;
    }

    static LettuceConnectionFactory connect(CacheShardRing.Shard s, String password, boolean ssl) {
        RedisStandaloneConfiguration conf = new RedisStandaloneConfiguration(s.host(), s.port());
        if (password != null && !password.isBlank()) conf.setPassword(password);
        LettuceClientConfiguration.LettuceClientConfigurationBuilder b = LettuceClientConfiguration.builder()
                .commandTimeout(TIMEOUT)
                .clientOptions(io.lettuce.core.ClientOptions.builder()
                        .socketOptions(io.lettuce.core.SocketOptions.builder().connectTimeout(TIMEOUT).build())
                        // 끊긴 동안 명령을 쌓지 않는다 — 바로 실패해 차단기가 센다 / [JA] 切断中はコマンドを溜めずに即失敗
                        .disconnectedBehavior(io.lettuce.core.ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .build());
        if (ssl) b.useSsl();
        LettuceConnectionFactory f = new LettuceConnectionFactory(conf, b.build());
        f.afterPropertiesSet();
        return f;
    }

    /** 값이 비어 있지 않을 때 — {@code @ConditionalOnProperty} 는 빈 값도 '있음' 으로 본다. */
    // [JA] 値が空でないとき — @ConditionalOnProperty は空の値も「あり」とみなす。
    static class ShardsConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String v = context.getEnvironment().getProperty(SHARDS);
            return v != null && !v.isBlank();
        }
    }
}
