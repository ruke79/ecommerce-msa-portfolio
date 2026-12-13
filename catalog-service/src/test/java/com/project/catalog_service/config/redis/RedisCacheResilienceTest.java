package com.project.catalog_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * 캐시 설정 — products 는 만료가 있고, Redis 오류는 조회를 막지 않는다.
 *
 * <p>🐛 예전: products 는 만료 없는 영구 캐시였고(놓친 무효화가 영원히 남았다), 캐시 오류 처리기가 없어 Redis 가 멈추면 검색 · 상세 ·
 * 홈이 모두 500 이었다.
 *
 * <p>[JA] products には期限があり、Redis の失敗は照会を止めない。
 */
@DisplayName("캐시 설정 — 만료 · 장애 내성")
class RedisCacheResilienceTest {

    @Test
    @DisplayName("🔴 products 캐시에는 만료가 있다(30분) — 놓친 무효화가 영원히 남지 않는다")
    void productsHaveTtl() {
        RedisCacheManager manager = new RedisCacheConfig(null).redisCacheManager(mock(RedisConnectionFactory.class));
        manager.afterPropertiesSet();
        var config = manager.getCacheConfigurations().get("products");
        assertThat(config).isNotNull();
        assertThat(config.getTtlFunction().getTimeToLive(null, null))
                .isLessThanOrEqualTo(RedisCacheConfig.PRODUCTS_TTL)
                .isGreaterThanOrEqualTo(RedisCacheConfig.PRODUCTS_TTL.multipliedBy(8).dividedBy(10));
        assertThat(RedisCacheConfig.PRODUCTS_TTL).isGreaterThan(Duration.ZERO);
    }

    @Test
    @DisplayName("🔴 설정 맵의 캐시는 모두 수명이 있다 — 영구 캐시 없음(예전 product_cache · products_cache — 쓰는 곳 없이 수명 없음, docs/120 C0)")
    void noPermanentCaches() {
        // 수명 없는 캐시는 캐시 샤드를 바꿀 때(docs/120 §4-4 두 링 기간) 옛 샤드의 낡은 사본이 영원히 남는다 — 가드 B-124 ③ 의 앞단
        // [JA] 寿命のないキャッシュはシャード変更時に古い写しが永遠に残る — 設定マップのキャッシュはすべて寿命を持つ。
        RedisCacheManager manager = new RedisCacheConfig(null).redisCacheManager(mock(RedisConnectionFactory.class));
        manager.afterPropertiesSet();
        assertThat(manager.getCacheConfigurations()).isNotEmpty().allSatisfy((name, config) ->
                assertThat(config.getTtlFunction().getTimeToLive("k", "v")).as(name).isGreaterThan(Duration.ZERO));
        assertThat(manager.getCacheConfigurations()).doesNotContainKeys("product_cache", "products_cache");
    }

    @Test
    @DisplayName("🔴 수명은 키마다 흩어진다(최대 20% 짧게) — 한꺼번에 채워진 키가 같은 초에 만료되지 않는다(예전: search_cache 48개가 모두 17:15)")
    void ttlsAreSpread() {
        RedisCacheManager manager = new RedisCacheConfig(null).redisCacheManager(mock(RedisConnectionFactory.class));
        manager.afterPropertiesSet();
        manager.getCache("products_by_category");   // 설정 맵에 없는 캐시 — 기본값(10분)으로 실행 중에 생긴다 ／ [JA] 設定マップにないキャッシュ — 既定値(10 分)で実行中に生まれる
        Map<String, Duration> nominal = Map.of(
                "products", RedisCacheConfig.PRODUCTS_TTL,
                "search_cache", Duration.ofMinutes(60),
                "colors_cache", RedisCacheConfig.FACETS_TTL,
                "products_by_category", Duration.ofMinutes(10));
        nominal.forEach((name, base) -> {
            var ttl = manager.getCacheConfigurations().get(name).getTtlFunction();
            Set<Long> seconds = new HashSet<>();
            Duration min = base, max = Duration.ZERO;
            for (int i = 0; i < 500; i++) {
                Duration d = ttl.getTimeToLive("k" + i, "v");
                seconds.add(d.toSeconds());
                min = d.compareTo(min) < 0 ? d : min;
                max = d.compareTo(max) > 0 ? d : max;
            }
            assertThat(max).as(name + " 최대").isLessThanOrEqualTo(base);
            assertThat(min).as(name + " 최소").isGreaterThanOrEqualTo(base.multipliedBy(8).dividedBy(10));
            assertThat(max.minus(min)).as(name + " — 같은 초에 몰리지 않는다").isGreaterThan(base.dividedBy(10));
            assertThat(seconds).as(name).hasSizeGreaterThan(100);
        });
    }

    @Test
    @DisplayName("🔴 필터 메뉴 캐시 넷은 다시 계산 주기(기본 24시간)보다 12시간 넘게 오래 남는다(흩어짐 뒤에도) — 옛 값을 내주며 뒤에서 다시 계산할 수 있게(예전: 기본 10분)")
    void facetCachesOutliveTheirRefresh() {
        // 🐛 2026-10-20 ~ 21 실습 8시간: 기본 10분(흩어져 8 ~ 10분)이라 다시 계산할 때가 오기 전에 사라져, 카테고리마다 8 ~ 10분에 한 번
        //    첫 쪽이 메뉴를 1.5초 기다린 뒤 빈 채로 나갔다(밤새 검색 p95 1,513ms)
        // [JA] 🐛 2026-10-20〜21 の実習 8 時間: 既定 10 分(散らして 8〜10 分)なので再計算の時期が来る前に消え、カテゴリごとに 8〜10 分に一回、
        //      最初のページがメニューを 1.5 秒待った後に空のまま返っていた(夜通し検索 p95 1,513ms)
        RedisCacheManager manager = new RedisCacheConfig(null).redisCacheManager(mock(RedisConnectionFactory.class));
        manager.afterPropertiesSet();
        // catalog.facets.refresh-after 기본값 — 앱이 쓰는 그 상수에서(2026-12-06 6 → 24시간). 흩어짐 뒤 가장 짧은 수명도 이보다 길어야
        // 다시 계산 때 옛 값을 내줄 수 있다 — 수명만 그대로 두고 주기를 늘리면 키가 먼저 사라져 첫 쪽이 메뉴를 기다린다.
        // [JA] catalog.facets.refresh-after の既定値 — アプリが使うその定数から(2026-12-06 6 → 24 時間)。散らし後の最も短い寿命もこれより長くないと
        //      再計算時に古い値を返せない — 寿命だけそのままで周期を延ばすとキーが先に消え、最初のページがメニューを待つ。
        Duration refreshAfter = org.springframework.boot.convert.DurationStyle.detectAndParse(
                com.project.catalog_service.service.SearchFilterFacets.DEFAULT_REFRESH_AFTER);
        for (String name : java.util.List.of("brands_cache", "colors_cache", "sizes_cache", "details_cache")) {
            var config = manager.getCacheConfigurations().get(name);
            assertThat(config).as(name + " — 설정 맵에 있다(없으면 기본 10분)").isNotNull();
            for (int i = 0; i < 200; i++) {
                assertThat(config.getTtlFunction().getTimeToLive("k" + i, "v")).as(name)
                        .isGreaterThanOrEqualTo(Duration.ofHours(12))
                        .isGreaterThan(refreshAfter.plusHours(12));
            }
        }
    }

    @Test
    @DisplayName("🔴 필터 메뉴 다시 계산 기본 주기는 24시간 이상 — 6시간이면 매시 회차마다 약 1/6 을 다시 계산해 파드마다 매시간 5 ~ 7분 DB 디스크를 몰아 읽었다(2026-12-06 HPA 3회차)")
    void facetRefreshIsDaily() {
        Duration refreshAfter = org.springframework.boot.convert.DurationStyle.detectAndParse(
                com.project.catalog_service.service.SearchFilterFacets.DEFAULT_REFRESH_AFTER);
        assertThat(refreshAfter).isGreaterThanOrEqualTo(Duration.ofHours(24));
    }

    @Test
    @DisplayName("🔴 매니저가 내주는 캐시는 키마다 한 번 계산(SingleFlightCache) — 안쪽 설정 조회는 그대로")
    void managerHandsOutSingleFlightCaches() {
        RedisCacheManager manager = new RedisCacheConfig(null).redisCacheManager(mock(RedisConnectionFactory.class));
        manager.afterPropertiesSet();
        assertThat(manager.getCache("search_cache")).isInstanceOf(SingleFlightCache.class);
        assertThat(manager.getCache("search_cache")).as("같은 감싸개 — 잠금을 함께 쓴다").isSameAs(manager.getCache("search_cache"));
        assertThat(manager.getCache("anything_new")).as("실행 중 생기는 캐시도").isInstanceOf(SingleFlightCache.class);
        assertThat(manager.getCacheConfigurations()).containsKeys("products", "search_cache");
    }

    @Test
    @DisplayName("🔴 캐시 오류는 삼킨다 — 읽기는 미스로, 쓰기 · 비우기는 경고로(Redis 가 멈춰도 조회는 된다)")
    void cacheErrorsDoNotPropagate() {
        var handler = new RedisCacheConfig(null).errorHandler();
        var cache = new ConcurrentMapCache("products");
        RuntimeException down = new RedisConnectionFailureException("down");
        assertThatCode(() -> handler.handleCacheGetError(down, cache, "k")).doesNotThrowAnyException();
        assertThatCode(() -> handler.handleCachePutError(down, cache, "k", "v")).doesNotThrowAnyException();
        assertThatCode(() -> handler.handleCacheEvictError(down, cache, "k")).doesNotThrowAnyException();
        assertThatCode(() -> handler.handleCacheClearError(down, cache)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("🔴 Redis 명령 시간 제한은 1초 — 직접 만든 Lettuce 설정의 기본값(60초)이 아니다")
    void commandTimeoutIsShort() throws Exception {
        RedisCacheConfig config = new RedisCacheConfig(null);
        // 주소는 RedisEndpoints 가 환경에서 읽는다(docs/119 — 단일 또는 Sentinel) [JA] アドレスは RedisEndpoints が環境から読む
        config.setEnvironment(new org.springframework.mock.env.MockEnvironment()
                .withProperty("spring.data.redis.host", "localhost")
                .withProperty("spring.data.redis.port", "6379")
                .withProperty("spring.data.redis.password", "pw"));
        var factory = (org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory) config.redisConnectionFactory();
        assertThat(factory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofSeconds(1));
    }
}
