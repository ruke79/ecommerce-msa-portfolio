package com.project.common.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * docs/120 C1-0 — <b>상황을 먼저 만든다</b>(docs/120 §8 — 기다리지 않고 상황을 만든다): 공용 Redis 하나에 캐시와 상태가 함께 있으면, 캐시가 불어나
 * 상한에 닿을 때 쫓겨나는 것은 캐시만이 아니다.
 *
 * <p>운영 공용 Redis 는 {@code maxmemory 256mb} · {@code volatile-lru}(k8s/90) — 수명이 있는 키는 무엇이든 쫓아낸다. 리프레시
 * 세션 · 잠금 · 유입 제한 · 인증번호도 수명이 있다. 2026-12-13 운영 재고는 3.9MB(상한의 1.5%)라 지금은 아무 일도 없지만, 캐시(필터
 * 메뉴 · 검색 · 상품)가 상한까지 자라면 손님 세션이 쫓겨나 로그아웃된다. 상한을 작게(2MB) 줄여 그 순간을 만든다.
 *
 * <p>첫 시험은 <b>지금 모양의 실패</b>를 고정한다(세션이 쫓겨난다 — 이 시험이 실패하면 재현 조건이 바뀐 것). 둘째는 C1 모양(캐시
 * Redis 를 따로)에서 같은 압력에 세션이 하나도 쫓겨나지 않는 것 — C1 을 구현하면 앱 쪽 시험이 이 모양을 따른다.
 *
 * <p>[JA] 共用 Redis でキャッシュが上限に届くと、volatile-lru は寿命のある状態キー(セッション)も追い出す — 上限を小さくしてその瞬間を作る。
 * 一つ目は今の形の失敗(セッションが消える)、二つ目は C1 の形(キャッシュ Redis を別に)で消えないこと。
 */
@Tag("containers")
@DisplayName("docs/120 C1-0 재현 — 공용 Redis 에서 캐시가 불어나면 세션이 쫓겨난다 · 캐시층을 떼면 남는다")
class CacheEvictsSessionsReproTest {

    private static final DockerImageName IMAGE = DockerImageName.parse("redis:7-alpine");
    private static final int SESSIONS = 300;
    private static final String CACHE_VALUE = "x".repeat(1024);   // 필터 메뉴 키 하나 ≈ 6KB · 검색 ≈ 70KB — 작게 잡아도 충분하다
    // [JA] フィルタメニューのキー一つ ≈ 6KB · 検索 ≈ 70KB — 小さくても十分

    /** 운영과 같은 정책 · 상한만 작게. */
    // [JA] 本番と同じポリシー · 上限だけ小さく。
    private static GenericContainer<?> redis() {
        return new GenericContainer<>(IMAGE)
                .withExposedPorts(6379)
                .withCommand("redis-server", "--maxmemory", "2mb", "--maxmemory-policy", "volatile-lru", "--save", "", "--appendonly", "no")
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
    }

    private static StringRedisTemplate template(GenericContainer<?> c) {
        LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration(c.getHost(), c.getMappedPort(6379)));
        f.afterPropertiesSet();
        StringRedisTemplate t = new StringRedisTemplate(f);
        t.afterPropertiesSet();
        return t;
    }

    /** 리프레시 세션 꼴 — 키 = 세션 id, 수명 있음(RefreshTokenRepository). */
    // [JA] リフレッシュセッションの形 — キー = セッション id、寿命あり(RefreshTokenRepository)。
    private static void putSessions(StringRedisTemplate state) {
        for (int i = 0; i < SESSIONS; i++) {
            state.opsForValue().set("session-" + i, "digest-" + i, Duration.ofDays(7));
        }
    }

    /** 캐시 꼴 — Spring 캐시 키, 수명 있음 · 상한의 몇 배까지 불린다. */
    // [JA] キャッシュの形 — Spring キャッシュのキー、寿命あり · 上限の数倍まで膨らませる。
    private static void inflateCache(StringRedisTemplate cache) {
        for (int i = 0; i < 6_000; i++) {
            cache.opsForValue().set("search_cache::q" + i, CACHE_VALUE, Duration.ofMinutes(60));
        }
    }

    private static long survivingSessions(StringRedisTemplate state) {
        long n = 0;
        for (int i = 0; i < SESSIONS; i++) {
            if (Boolean.TRUE.equals(state.hasKey("session-" + i))) n++;
        }
        return n;
    }

    @Test
    @DisplayName("🔴 지금 모양(공용 하나): 캐시가 상한을 넘기면 세션도 쫓겨난다 — 손님 로그아웃")
    void sharedRedisEvictsSessions() {
        try (GenericContainer<?> shared = redis()) {
            shared.start();
            StringRedisTemplate t = template(shared);
            putSessions(t);
            inflateCache(t);
            long left = survivingSessions(t);
            System.out.printf("C1-0 재현: 세션 %d 개 중 %d 개 남음%n", SESSIONS, left);   // 기록용(docs/120 §8) / [JA] 記録用
            assertThat(left).as("세션 %d 개 중 남은 것 — 캐시 압력에 함께 쫓겨난다", SESSIONS).isLessThan(SESSIONS);
            assertThat(t.execute((org.springframework.data.redis.core.RedisCallback<String>) c ->
                    String.valueOf(c.serverCommands().info("stats").getProperty("evicted_keys"))))
                    .as("쫓겨난 키가 있다").isNotEqualTo("0");
        }
    }

    @Test
    @DisplayName("🔴 C1 모양(캐시 Redis 따로): 같은 캐시 압력에도 세션은 하나도 쫓겨나지 않는다")
    void separateCacheTierKeepsSessions() {
        try (GenericContainer<?> state = redis(); GenericContainer<?> cache = redis()) {
            state.start();
            cache.start();
            StringRedisTemplate s = template(state);
            putSessions(s);
            inflateCache(template(cache));
            assertThat(survivingSessions(s)).isEqualTo(SESSIONS);
        }
    }
}
