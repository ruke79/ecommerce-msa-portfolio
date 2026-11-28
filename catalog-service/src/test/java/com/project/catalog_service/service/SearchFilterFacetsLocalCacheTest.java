package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDetailsDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 필터 메뉴의 파드 메모리 캐시({@code catalog.facets.local-ttl}) — 맞으면 Redis 에 가지 않는다.
 *
 * <p>🐛 2026-11-27 실습(docs/95 §7-3): 검색 첫 쪽 요청 하나가 Redis GET 다섯 번을 차례로 보냈고 그중 넷이 메뉴였다 — catalog 를 왕복 10ms
 * 노드에 두자 메뉴만 40ms. 이 시험의 캐시 관리자는 GET 수를 세는 메모리 캐시(Redis 왕복 하나 = {@code get} 하나).
 *
 * <p>[JA] フィルターメニューの Pod メモリキャッシュ — 当たれば Redis に行かない。検索 1 ページ目の Redis GET 五回(順番)のうち四回がメニューだった。
 */
@DisplayName("필터 메뉴 — 파드 메모리 캐시(Redis GET 을 줄인다)")
class SearchFilterFacetsLocalCacheTest {

    /** {@code get} 을 세는 캐시 — 운영의 Redis 왕복 수. [JA] {@code get} を数えるキャッシュ — 本番の Redis 往復数。 */
    static final class CountingCacheManager extends ConcurrentMapCacheManager {
        final AtomicInteger gets = new AtomicInteger();

        @Override
        protected Cache createConcurrentMapCache(String name) {
            return new ConcurrentMapCache(name, new ConcurrentHashMap<>(256), false) {
                @Override
                public <T> T get(Object key, Class<T> type) {
                    gets.incrementAndGet();
                    return super.get(key, type);
                }
            };
        }
    }

    static class Params extends SearchParamsRequest {
        Params(String category) {
            super();
            setCategory(category);
            setIncludeFilters(true);
        }
    }

    private static SearchResultDto empty() {
        return SearchResultDto.builder().colors(List.of()).sizes(List.of()).details(List.of()).brandsDB(List.of()).build();
    }

    private static FacetQueries queries() {
        FacetQueries q = mock(FacetQueries.class);
        when(q.brands(any())).thenReturn(List.of("a"));
        when(q.brandsByCategoryName(anyString())).thenReturn(List.of("c"));
        when(q.colors(any())).thenReturn(List.of("Red"));
        when(q.sizes(any())).thenReturn(List.of("M"));
        when(q.details(any())).thenReturn(List.of(ProductDetailsDto.builder().name("Style").value("Casual").build()));
        return q;
    }

    private static Clock clock(AtomicLong now) {
        return new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
    }

    private static SearchFilterFacets facets(FacetQueries q, CountingCacheManager caches, AtomicLong now, Duration localTtl) {
        return new SearchFilterFacets(q, caches, Runnable::run, Duration.ofHours(6), Duration.ofMillis(500), clock(now),
                FacetRefreshClaim.LOCAL, localTtl);
    }

    /** 다른 파드가 Redis 에 채워 둔 상태 — 메뉴 넷(카테고리 7). [JA] 別の Pod が Redis に入れておいた状態 — メニュー四つ(カテゴリー 7)。 */
    private static void filledByAnotherPod(CountingCacheManager caches, long computedAt) {
        caches.getCache("brands_cache").put("id:7", new FacetEntry(new ArrayList<>(List.of("a")), computedAt));
        caches.getCache("colors_cache").put("7", new FacetEntry(new ArrayList<>(List.of("Red")), computedAt));
        caches.getCache("sizes_cache").put("7", new FacetEntry(new ArrayList<>(List.of("M")), computedAt));
        caches.getCache("details_cache").put("7", new FacetEntry(new ArrayList<>(List.of(
                ProductDetailsDto.builder().name("Style").value("Casual").build())), computedAt));
    }

    @Test
    @DisplayName("🔴 같은 카테고리를 열 번 — Redis GET 은 처음 넷뿐(그 뒤 아홉 번은 파드 메모리)")
    void repeatedRequestsSkipRedis() {
        CountingCacheManager caches = new CountingCacheManager();
        AtomicLong now = new AtomicLong(1_000_000);
        filledByAnotherPod(caches, now.get());
        SearchFilterFacets facets = facets(queries(), caches, now, Duration.ofSeconds(60));

        for (int i = 0; i < 10; i++) {
            SearchResultDto r = facets.attach(empty(), new Params("7"));
            assertThat(r.getSizes()).containsExactly("M");
            assertThat(r.getBrandsDB()).containsExactly("a");
            now.addAndGet(1_000);
        }
        assertThat(caches.gets.get()).as("메뉴 넷 × 첫 요청 한 번").isEqualTo(4);
    }

    @Test
    @DisplayName("🔴 local-ttl 이 지나면 Redis 를 다시 본다 — 다른 파드의 상품 쓰기가 길어야 이 시간 뒤에 보인다")
    void expiresAfterLocalTtl() {
        CountingCacheManager caches = new CountingCacheManager();
        AtomicLong now = new AtomicLong(1_000_000);
        filledByAnotherPod(caches, now.get());
        SearchFilterFacets facets = facets(queries(), caches, now, Duration.ofSeconds(60));
        facets.attach(empty(), new Params("7"));

        // 다른 파드가 상품을 바꾸며 지우고 다시 계산해 둔 새 값
        // [JA] 別の Pod が商品を変えて消し、計算し直しておいた新しい値
        caches.getCache("sizes_cache").put("7", new FacetEntry(new ArrayList<>(List.of("M", "XL")), now.get()));
        now.addAndGet(59_000);
        assertThat(facets.attach(empty(), new Params("7")).getSizes()).as("59초 — 아직 파드 메모리").containsExactly("M");
        now.addAndGet(1_000);
        assertThat(facets.attach(empty(), new Params("7")).getSizes()).as("60초 — Redis 의 새 값").containsExactly("M", "XL");
        assertThat(caches.gets.get()).isEqualTo(8);
    }

    @Test
    @DisplayName("🔴 오래된(refresh-after) 값은 파드 메모리에 담지 않는다 — 다시 계산을 맡은 다른 파드의 새 값을 바로 본다")
    void staleValuesAreNotKeptLocally() {
        CountingCacheManager caches = new CountingCacheManager();
        AtomicLong now = new AtomicLong(Duration.ofHours(7).toMillis());
        filledByAnotherPod(caches, 0);   // 7시간 전 계산 — refresh-after 6시간 넘음 [JA] 7 時間前の計算 — refresh-after 6 時間を超えた
        FacetRefreshClaim elsewhere = new FacetRefreshClaim() {   // 다시 계산은 다른 파드가 맡았다 [JA] 再計算は別の Pod が受け持った
            @Override public String tryClaim(String flightKey) { return null; }
            @Override public void release(String flightKey, String token) { }
        };
        SearchFilterFacets facets = new SearchFilterFacets(queries(), caches, Runnable::run, Duration.ofHours(6), Duration.ofMillis(500),
                clock(now), elsewhere, Duration.ofSeconds(60));

        assertThat(facets.attach(empty(), new Params("7")).getSizes()).as("옛 값을 내준다").containsExactly("M");
        caches.getCache("sizes_cache").put("7", new FacetEntry(new ArrayList<>(List.of("M", "L")), now.get()));   // 맡은 파드가 씀 [JA] 受け持った Pod が書く
        now.addAndGet(1_000);
        assertThat(facets.attach(empty(), new Params("7")).getSizes()).as("1초 뒤 — 옛 값을 파드 메모리에 두지 않았다").containsExactly("M", "L");
    }

    @Test
    @DisplayName("local-ttl 0 이면 끈다 — 요청마다 Redis(예전 동작)")
    void zeroDisables() {
        CountingCacheManager caches = new CountingCacheManager();
        AtomicLong now = new AtomicLong(1_000_000);
        filledByAnotherPod(caches, now.get());
        SearchFilterFacets facets = facets(queries(), caches, now, Duration.ZERO);
        for (int i = 0; i < 3; i++) {
            facets.attach(empty(), new Params("7"));
        }
        assertThat(caches.gets.get()).isEqualTo(12);
        assertThatThrownBy(() -> facets(queries(), caches, now, Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("이름 검색의 마구잡이 키 — 파드 메모리는 상한을 넘지 않는다")
    void boundedKeys() throws Exception {
        CountingCacheManager caches = new CountingCacheManager();
        AtomicLong now = new AtomicLong(1_000_000);
        SearchFilterFacets facets = facets(queries(), caches, now, Duration.ofSeconds(60));
        for (int i = 0; i < SearchFilterFacets.LOCAL_MAX_KEYS * 2; i++) {
            facets.attach(empty(), new Params("cat-" + i));
        }
        java.lang.reflect.Field f = SearchFilterFacets.class.getDeclaredField("local");
        f.setAccessible(true);
        assertThat(((java.util.Map<?, ?>) f.get(facets)).size()).isLessThanOrEqualTo(SearchFilterFacets.LOCAL_MAX_KEYS);
    }
}
