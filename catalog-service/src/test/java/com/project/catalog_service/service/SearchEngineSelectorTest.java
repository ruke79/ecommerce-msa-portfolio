package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.catalog_service.repository.jpa.data.ProductDetailsRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.repository.jpa.data.ProductSkuRepository;
import com.project.catalog_service.repository.jpa.data.SubcategoryRepository;
import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.project.common.featureflag.FileFlagProvider;
import com.querydsl.jpa.impl.JPAQuery;
import com.querydsl.jpa.impl.JPAQueryFactory;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.OpenFeatureAPI;

/**
 * 검색 엔진 선택 — 기능 플래그 catalog.search-engine(docs/74).
 * [JA] 検索エンジンの選択 — 機能フラグ catalog.search-engine(docs/74)。
 */
class SearchEngineSelectorTest {

    @TempDir Path dir;
    private OpenFeatureAPI api;

    @AfterEach
    void tearDown() {
        if (api != null) api.shutdown();
    }

    static class Params extends SearchParamsRequest {
        Params(String search) { super(); setSearch(search); setPage(1); setPageSize(10); }
    }

    private Client flags(int esWeight) throws Exception {
        Path f = dir.resolve("flags.json");
        Files.writeString(f, """
            { "flags": { "catalog.search-engine": {
                "state": "ENABLED",
                "variants": { "es": "es", "postgres": "postgres" },
                "defaultVariant": "postgres",
                "targeting": { "fractional": [ ["es", %d], ["postgres", %d] ] },
                "metadata": { "owner": "catalog", "expires": "2027-03-31" } } } }
            """.formatted(esWeight, 100 - esWeight), StandardCharsets.UTF_8);
        api = OpenFeatureAPI.createIsolated();
        api.setProviderAndWait(new FileFlagProvider(f, Duration.ofSeconds(5)));
        return api.getClient("test");
    }

    @Test
    @DisplayName("비율대로 나뉘고, 같은 검색어는 대소문자 · 공백이 달라도 같은 엔진이다")
    void splitsByNormalizedTerm() throws Exception {
        SearchEngineSelector s = new SearchEngineSelector(flags(30), true);

        long es = IntStream.range(0, 5_000).filter(i -> s.select(new Params("term " + i)) == SearchEngine.ES).count();
        assertThat(es).isBetween(1300L, 1700L);
        SearchEngine nike = s.select(new Params("Nike  Air"));
        assertThat(s.select(new Params(" nike air "))).isEqualTo(nike);
    }

    @Test
    @DisplayName("0% 면 ES 가 있어도 전부 POSTGRES, 100% 면 전부 ES")
    void zeroAndHundred() throws Exception {
        SearchEngineSelector zero = new SearchEngineSelector(flags(0), true);
        assertThat(IntStream.range(0, 500).mapToObj(i -> zero.select(new Params("t" + i)))).containsOnly(SearchEngine.POSTGRES);
        api.shutdown();
        SearchEngineSelector all = new SearchEngineSelector(flags(100), true);
        assertThat(IntStream.range(0, 500).mapToObj(i -> all.select(new Params("t" + i)))).containsOnly(SearchEngine.ES);
    }

    @Test
    @DisplayName("🔴 ES 가 없는 배포(OCI)에서는 플래그를 평가하지 않고 POSTGRES — 추적에 거짓 'es' 를 남기지 않는다")
    void esNotDeployedNeverEvaluates() {
        Client client = mock(Client.class);
        SearchEngineSelector s = new SearchEngineSelector(client, false);

        assertThat(s.select(new Params("nike"))).isEqualTo(SearchEngine.POSTGRES);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("🔴 검색어 없는 필터 검색도 나눈다 — 쪽 번호 · 메뉴 여부가 달라도 같은 조건이면 같은 엔진(무한 스크롤이 어긋나지 않게)")
    void filterOnlySearchesAreSplitByConditions() throws Exception {
        SearchEngineSelector s = new SearchEngineSelector(flags(50), true);

        long es = IntStream.range(0, 2_000).filter(i -> {
            Params p = new Params(null);
            p.setCategory(String.valueOf(i));
            p.setBrand("^Acme");
            return s.select(p) == SearchEngine.ES;
        }).count();
        assertThat(es).as("카테고리 2,000개 × 브랜드 필터의 약 절반").isBetween(800L, 1_200L);

        for (int i = 0; i < 50; i++) {
            Params first = new Params(null);
            first.setCategory(String.valueOf(i));
            first.setColor("^Red");
            Params later = new Params(null);
            later.setCategory(String.valueOf(i));
            later.setColor("^Red");
            later.setPage(7);
            later.setIncludeFilters(false);
            assertThat(s.select(later)).isEqualTo(s.select(first));
        }
    }

    @Test
    @DisplayName("🔴 조건 없는 목록(카테고리만 · 전체)은 100% 여도 POSTGRES — 플래그를 평가하지 않는다. 필터 · 검색어가 붙으면 ES")
    void plainListingGoesToPostgres() throws Exception {
        Client client = mock(Client.class);
        SearchEngineSelector plain = new SearchEngineSelector(client, true);
        Params category = new Params(null);
        category.setCategory("3");
        category.setSubCategory("12");
        category.setPage(4);
        assertThat(plain.select(category)).isEqualTo(SearchEngine.POSTGRES);
        assertThat(plain.select(new Params("  "))).isEqualTo(SearchEngine.POSTGRES);
        verifyNoInteractions(client);

        SearchEngineSelector all = new SearchEngineSelector(flags(100), true);
        assertThat(all.select(category)).isEqualTo(SearchEngine.POSTGRES);
        Params priced = new Params(null);
        priced.setCategory("3");
        priced.setLowPrice(new java.math.BigDecimal("1000"));
        assertThat(all.select(priced)).isEqualTo(SearchEngine.ES);
        Params rated = new Params(null);
        rated.setRating(4.0f);
        assertThat(all.select(rated)).isEqualTo(SearchEngine.ES);
        assertThat(all.select(new Params("nike"))).isEqualTo(SearchEngine.ES);
    }

    @Test
    @DisplayName("스위치를 끄면(catalog.search.es.plain-listing-to-postgres=false) 조건 없는 목록도 플래그대로")
    void plainListingSwitchOff() throws Exception {
        SearchEngineSelector s = new SearchEngineSelector(flags(100), true, false);
        Params category = new Params(null);
        category.setCategory("3");
        assertThat(s.select(category)).isEqualTo(SearchEngine.ES);
    }

    @Test
    @DisplayName("열쇠는 쪽 · 쪽 크기를 빼고 조건(검색어 대소문자 · 공백 무시)만")
    void targetingKeyIgnoresPaging() {
        Params a = new Params("  Nike  Air ");
        a.setCategory("3");
        a.setPage(1);
        Params b = new Params("nike air");
        b.setCategory("3");
        b.setPage(9);
        b.setPageSize(50);
        assertThat(SearchEngineSelector.targetingKey(a)).isEqualTo(SearchEngineSelector.targetingKey(b));
        b.setBrand("^Acme");
        assertThat(SearchEngineSelector.targetingKey(a)).isNotEqualTo(SearchEngineSelector.targetingKey(b));
    }

    @Test
    @DisplayName("플래그 파일이 없으면 플래그 이전의 동작 — ES 가 있으면 ES(실습 ops/53 search es 가 이렇게 쓴다 · 색인이 없으면 폴백)")
    void missingFlagKeepsThePreviousBehaviour() {
        api = OpenFeatureAPI.createIsolated();
        api.setProviderAndWait(new FileFlagProvider(dir.resolve("none.json"), Duration.ofSeconds(5)));
        SearchEngineSelector s = new SearchEngineSelector(api.getClient("test"), true);

        assertThat(s.select(new Params("nike"))).isEqualTo(SearchEngine.ES);
    }

    // ---------------------------------------------------------------- 캐시 키
    // [JA] ---- キャッシュキー

    @Configuration
    @EnableCaching
    static class CacheConfig {
        static JPAQueryFactory queryFactory;

        @Bean ConcurrentMapCacheManager redisCacheManager() { return new ConcurrentMapCacheManager(); }

        /** SearchService 의 {@code @PersistenceContext(unitName = "dataPersistenceUnit")} — 이 시험은 JPA 를 띄우지 않는다(이름으로 찾는다). */
        // [JA] SearchService の {@code @PersistenceContext(unitName = "dataPersistenceUnit")} — この試験は JPA を起動しない(名前で探す)。
        @Bean(name = "dataPersistenceUnit") jakarta.persistence.EntityManagerFactory dataPersistenceUnit() {
            return mock(jakarta.persistence.EntityManagerFactory.class, Answers.RETURNS_DEEP_STUBS);   // 계획 고르기(set_config)는 아무 일 없이
            // [JA] プラン選び(set_config)は何もせず
        }

        @SuppressWarnings({ "rawtypes", "unchecked" })
        @Bean SearchService searchService() {
            JPAQueryFactory qf = mock(JPAQueryFactory.class);
            JPAQuery count = mock(JPAQuery.class, Answers.RETURNS_SELF);
            org.mockito.Mockito.when(count.fetchOne()).thenReturn(0L);
            JPAQuery list = mock(JPAQuery.class, Answers.RETURNS_SELF);
            org.mockito.Mockito.when(list.fetch()).thenReturn(Collections.emptyList());
            org.mockito.Mockito.when(qf.select(org.mockito.ArgumentMatchers.any(com.querydsl.core.types.Expression.class))).thenReturn(count);
            org.mockito.Mockito.when(qf.selectFrom(org.mockito.ArgumentMatchers.any())).thenReturn(list);
            queryFactory = qf;
            return new SearchService(mock(CategoryRepository.class), mock(SubcategoryRepository.class),
                    mock(ProductRepository.class), mock(ProductSkuRepository.class),
                    qf, mock(EventPricing.class), SearchBulkheadTest.direct());
        }
    }

    /**
     * 🔴 PostgreSQL 경로는 캐시하고(같은 검색 두 번 = 질의 한 번) ES 경로는 캐시하지 않는다 — ES 경로를 60분 캐시하면 색인 지연(초)보다
     * 캐시가 신선도를 더 해친다(docs/112 §5-4). 폴백도 PostgreSQL 경로 · 같은 캐시를 쓴다.
     * [JA] 🔴 PostgreSQL 経路はキャッシュし(同じ検索二回 = クエリ一回)、ES 経路はキャッシュしない — ES 経路を 60 分キャッシュすると、インデックス遅延(秒)より
     * キャッシュが鮮度をもっと損なう(docs/112 §5-4)。フォールバックも PostgreSQL 経路 · 同じキャッシュを使う。
     */
    @Test
    @DisplayName("🔴 PostgreSQL 경로는 캐시, ES 경로(searchViaEs)는 캐시하지 않는다")
    void onlyThePostgresPathIsCached() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(CacheConfig.class)) {
            SearchService svc = ctx.getBean(SearchService.class);
            Params p = new Params("nike");

            svc.searchProducts(p, SearchEngine.POSTGRES);
            svc.searchProducts(p, SearchEngine.POSTGRES);
            org.mockito.Mockito.verify(CacheConfig.queryFactory, org.mockito.Mockito.times(1))
                    .selectFrom(org.mockito.ArgumentMatchers.any());

            com.project.catalog_service.search.EsCatalogSearch es = mock(com.project.catalog_service.search.EsCatalogSearch.class);
            org.mockito.Mockito.when(es.page(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(),
                    org.mockito.ArgumentMatchers.anyInt()))
                    .thenReturn(new com.project.catalog_service.search.EsCatalogSearch.PageIds(java.util.List.of(), false));
            Object target = org.springframework.test.util.AopTestUtils.getTargetObject(svc);
            org.springframework.test.util.ReflectionTestUtils.setField(target, "esCatalogSearch", es);
            svc.searchViaEs(p);
            svc.searchViaEs(p);
            org.mockito.Mockito.verify(es, org.mockito.Mockito.times(2)).page(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
        }
    }
}
