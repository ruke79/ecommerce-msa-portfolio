package com.project.order_service.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.core.ScanOptions;

import com.project.order_service.config.redis.RedisCacheConfig;

/**
 * 🐛 주문 경로가 회차마다 느려졌다(2026-11-30 실습, docs/91 §4-1-1) — {@code @CacheEvict(allEntries = true)} 의 비우기가
 * {@code KEYS <이름>::*} 였다.
 *
 * <p>주문 생성 · 입금 안내 · 취소 · 결제마다 캐시 다섯 개를 비운다. 기본 작성기는 KEYS 로 공유 Redis 의 키 <b>전체</b>를 훑고, 그동안
 * Redis 는 다른 명령(게이트웨이 유입 제한 · 로그인 · 장바구니)을 받지 못한다 — 실습 키 4만 7천 개에 한 번 1.5ms(부하 중 11 ~ 14ms).
 * 비우기는 SCAN 으로 나눠 한다(catalog 와 같다). Redis 없이 본다 — 연결을 mock 으로 두고 어느 명령이 불리는지만.
 *
 * <p>[JA] 注文経路が回ごとに遅くなった — allEntries の消去が KEYS だった。共有 Redis の全キーを走査する間 Redis を止める。
 * 消去は SCAN で分けて行う(catalog と同じ)。
 */
@DisplayName("order-service — 캐시 전체 비우기는 KEYS 가 아니라 SCAN")
class OrderCacheClearScanTest {

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"orders", "orderList", "order", "ordersPage", "ordersCursor"})
    @DisplayName("🔴 트랜잭션 밖에서 비우면 SCAN 만 부르고 KEYS 는 부르지 않는다")
    void clearUsesScan(String cacheName) {
        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class, RETURNS_DEEP_STUBS);
        RedisKeyCommands keys = connection.keyCommands();
        when(factory.getConnection()).thenReturn(connection);

        RedisCacheManager manager = new RedisCacheConfig(new DefaultResourceLoader()).redisCacheManager(factory);
        manager.afterPropertiesSet();
        manager.getCache(cacheName).clear();   // @CacheEvict(allEntries = true) — 트랜잭션 밖이라 바로 / [JA] トランザクション外なので即時

        // KEYS 는 연결의 것이든 keyCommands 의 것이든 부르지 않는다 / [JA] KEYS はどちら経由でも呼ばない
        verify(connection, never()).keys(any());
        verify(keys, never()).keys(any());
        verify(connection, atLeastOnce()).scan(any(ScanOptions.class));
    }

    /**
     * SCAN 도 키 전체를 훑는다 — 쓰기 한 번에 캐시 다섯 × 약 100 왕복이라 실습 주문 p99 가 9초가 됐다(2026-11-30). 그래서 order 의 Redis
     * 캐시는 걷어 냈다({@code OrderCacheService} 주석). 다시 넣으려면 그 손님의 키만 지울 수 있는 모양으로 — 이 시험을 고친다.
     *
     * <p>[JA] SCAN も全キーを走査する — 書き込み一回でキャッシュ五つ × 約 100 往復、注文 p99 が 9 秒になった。order の Redis キャッシュは外した。
     */
    @Test
    @DisplayName("🔴 order-service 코드에 @Cacheable · @CacheEvict · @CachePut · @Caching 이 없다 — 주문 쓰기마다 공유 Redis 전체를 훑었다")
    void noSpringCacheAnnotations() throws IOException {
        Path src = Path.of("src/main/java");
        List<String> offenders;
        try (Stream<Path> walk = Files.walk(src)) {
            offenders = walk.filter(x -> x.toString().endsWith(".java")).filter(x -> {
                try {
                    String code = Files.readString(x, StandardCharsets.UTF_8)
                            .replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                    return code.matches("(?s).*@(?:[\\w.]+\\.)?(Cacheable|CacheEvict|CachePut|Caching)\\b.*");   // 패키지째 쓴 것도 / [JA] 完全修飾名も
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).map(Path::toString).toList();
        }
        assertThat(Files.isDirectory(src)).as("order-service 모듈 디렉터리에서 돈다").isTrue();
        assertThat(offenders).isEmpty();
    }
}
