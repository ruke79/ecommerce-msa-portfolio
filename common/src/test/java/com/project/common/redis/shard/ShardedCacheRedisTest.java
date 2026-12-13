package com.project.common.redis.shard;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * docs/120 §4-4 · §5 컨테이너 ① — 샤드를 늘리는 롤링 배포 중 <b>낡은 값을 읽는 일 0</b>(실제 Redis 셋).
 *
 * <p>🐛 설계의 구멍(2026-12-13 구현 중 발견): '새 목록 + 이전 목록' 한 번의 배포로는 롤링 중 <b>옛 설정 파드</b>가 옛 링만 안다 — 새 파드가 새
 * 주인 c 에 채운 키를, 옛 파드가 상품을 고치며 옛 주인에서만 지우면 c 의 낡은 값이 수명까지 남는다. 그래서 세 단계다(어느 순간에도 섞여
 * 도는 두 세대가 모두 두 링에 지운다):
 * <ol>
 *   <li>읽기 · 쓰기 옛 링 + 지우기 두 링({@code SHARDS}=옛 · {@code EVICT_ALSO}=새)
 *   <li>읽기 · 쓰기 새 링 + 지우기 두 링({@code SHARDS}=새 · {@code EVICT_ALSO}=옛)
 *   <li>지우기 새 링만({@code EVICT_ALSO} 비움 — 그 전에 {@code ops/76 retire-previous})
 * </ol>
 * 첫 시험은 그 순서로 이웃한 두 세대를 섞어 낡은 읽기 0, 둘째는 1단계를 건너뛰면(옛 파드 + 2단계 파드) 낡은 읽기가 생기는 것을 고정한다.
 *
 * <p>[JA] シャードを増やすローリング中に古い値を読まない — 一度の配布では旧設定の Pod が旧リングしか知らず古い値が残る(実装中に発見)。
 * 三段階なら、どの瞬間も混ざる二世代がどちらも両リングから消す。
 */
@Tag("containers")
@DisplayName("docs/120 §4-4 — 샤드를 늘리는 롤링 중 낡은 읽기 0(세 단계) · 한 단계를 건너뛰면 낡은 읽기")
class ShardedCacheRedisTest {

    private static final DockerImageName IMAGE = DockerImageName.parse("redis:7-alpine");
    private static final String OLD = "a@h:1,b@h:2";
    private static final String NEW = "a@h:1,b@h:2,c@h:3";
    private static final int KEYS = 400;
    private static final List<GenericContainer<?>> redis = new ArrayList<>();
    private static final Map<String, LettuceConnectionFactory> factories = new HashMap<>();

    /** 진실(DB) — 키마다 판. / [JA] 真実(DB) */
    private final Map<String, Integer> db = new HashMap<>();

    @BeforeAll
    static void start() {
        for (String id : List.of("a", "b", "c")) {
            GenericContainer<?> c = new GenericContainer<>(IMAGE).withExposedPorts(6379)
                    .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
            c.start();
            redis.add(c);
            LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration(c.getHost(), c.getMappedPort(6379)));
            f.afterPropertiesSet();
            factories.put(id, f);
        }
    }

    @AfterAll
    static void stop() {
        factories.values().forEach(LettuceConnectionFactory::destroy);
        redis.forEach(GenericContainer::stop);
    }

    @BeforeEach
    void flush() {
        factories.values().forEach(f -> {
            try (var c = f.getConnection()) {
                c.serverCommands().flushAll();
            }
        });
        db.clear();
        for (int i = 0; i < KEYS; i++) db.put("products::" + i, 1);
    }

    /** 파드 하나의 설정 — 읽기 · 쓰기 링 + 지우기만 하는 다른 링. */
    // [JA] Pod 一つの設定 — 読み書きのリング + 削除だけのもう一つのリング。
    private ShardedRedisCacheWriter pod(String shards, String evictAlso) {
        CacheShards s = new CacheShards(new CacheShardRing(CacheShardRing.parse(shards)),
                evictAlso == null ? null : new CacheShardRing(CacheShardRing.parse(evictAlso)),
                sh -> (RedisConnectionFactory) factories.get(sh.id()), System::nanoTime, (x, y) -> { });
        return new ShardedRedisCacheWriter(s);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** @Cacheable 처럼 — 있으면 캐시, 없으면 DB 를 읽어 채운다. 캐시 값이 DB 와 다르면 낡은 읽기. */
    // [JA] @Cacheable のように — あればキャッシュ、なければ DB を読んで埋める。キャッシュ値が DB と違えば古い読み。
    private boolean readIsStale(ShardedRedisCacheWriter pod, String key) {
        byte[] v = pod.get("products", b(key));
        if (v == null) {
            pod.put("products", b(key), b(String.valueOf(db.get(key))), Duration.ofMinutes(30));
            return false;
        }
        return Integer.parseInt(new String(v, StandardCharsets.UTF_8)) != db.get(key);
    }

    /** @CacheEvict 처럼 — DB 를 고치고 그 파드가 지운다. */
    // [JA] @CacheEvict のように — DB を直し、その Pod が消す。
    private void update(ShardedRedisCacheWriter pod, String key) {
        db.merge(key, 1, Integer::sum);
        pod.remove("products", b(key));
    }

    /** 두 세대가 섞여 도는 창 — 둘이 번갈아 읽고 고친다. 낡은 읽기 수. */
    // [JA] 二世代が混ざって動く窓 — 交互に読み、直す。古い読みの数。
    private int window(ShardedRedisCacheWriter x, ShardedRedisCacheWriter y) {
        int stale = 0;
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < KEYS; i++) {
                String k = "products::" + i;
                if (readIsStale(x, k)) stale++;
                if (readIsStale(y, k)) stale++;
                update(i % 2 == 0 ? x : y, k);
                if (readIsStale(y, k)) stale++;
                if (readIsStale(x, k)) stale++;
            }
        }
        return stale;
    }

    @Test
    @DisplayName("🔴 세 단계(옛 → 1 → 2 → 3) — 이웃한 두 세대가 섞여도 낡은 읽기 0")
    void phasedRolloutNoStaleReads() {
        ShardedRedisCacheWriter p0 = pod(OLD, null);
        ShardedRedisCacheWriter p1 = pod(OLD, NEW);
        ShardedRedisCacheWriter p2 = pod(NEW, OLD);
        ShardedRedisCacheWriter p3 = pod(NEW, null);
        assertThat(window(p0, p1)).as("옛 · 1단계").isZero();
        assertThat(window(p1, p2)).as("1 · 2단계").isZero();
        assertThat(window(p2, p3)).as("2 · 3단계").isZero();
    }

    @Test
    @DisplayName("🔴 1단계를 건너뛰면(옛 파드 + 2단계 파드) 낡은 읽기가 생긴다 — 설계의 구멍을 고정")
    void skippingPhaseOneServesStale() {
        int stale = window(pod(OLD, null), pod(NEW, OLD));
        System.out.printf("1단계 건너뜀: 낡은 읽기 %d%n", stale);   // 기록용 / [JA] 記録用
        assertThat(stale).isPositive();
    }
}
