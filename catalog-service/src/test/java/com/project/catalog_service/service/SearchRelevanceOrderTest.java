package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.DockerImageName;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * ES 이름 검색의 결과는 ES 가 준 관련도 순서다 — 실제 PostgreSQL 에서(ES 는 후보 id 를 순서대로 돌려주는 목).
 *
 * <p>🐛 2026-11-25: ES 후보로 {@code IN} 을 건 뒤 목록을 {@code ORDER BY product_id DESC} 로 다시 정렬해, 첫 쪽이 '가장 맞는 상품' 이
 * 아니라 '후보 중 최근 등록' 이었다. 쪽을 나눠도 같은 순서여야 하고(겹침 · 빠짐 없음), 다른 조건(카테고리)은 그대로 걸려야 한다.
 *
 * <p>[JA] ES 名前検索の結果は ES の関連度順。以前は候補で IN を掛けた後 product_id DESC で並べ直していた。
 */
@Tag("containers")
@SpringBootTest
@org.testcontainers.junit.jupiter.Testcontainers
@DisplayName("ES 이름 검색 — 관련도 순서 그대로 · 쪽 나눔 · 카테고리 조건")
class SearchRelevanceOrderTest {

    private static final long CAT = 9500L;
    private static final long OTHER = 9501L;
    private static final long P1 = 9_500_001L;
    private static final long P2 = 9_500_002L;
    private static final long P3 = 9_500_003L;
    private static final long P5 = 9_500_005L;
    /** 다른 카테고리의 후보. [JA] 別カテゴリーの候補。 */
    private static final long P6 = 9_500_006L;
    /** ES 의 관련도 순서 — 일부러 id 순서와 다르다. [JA] ES の関連度順 — わざと id 順と違う。 */
    private static final List<Long> RELEVANCE = List.of(P3, P1, P6, P5, P2);

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("productdb")
                    .withUsername("product")
                    .withPassword("testpw");

    @Container
    static GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--requirepass", "testpw");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource-data.url", postgres::getJdbcUrl);
        registry.add("spring.datasource-data.username", postgres::getUsername);
        registry.add("spring.datasource-data.password", postgres::getPassword);
        registry.add("spring.datasource-meta.url", postgres::getJdbcUrl);
        registry.add("spring.datasource-meta.username", postgres::getUsername);
        registry.add("spring.datasource-meta.password", postgres::getPassword);

        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);

        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
        registry.add("spring.elasticsearch.uris", () -> "http://localhost:9200");
        registry.add("LOCAL_CACERT_PATH", () -> "");
        registry.add("LOCAL_CRT_PATH", () -> "");
        registry.add("LOCAL_KEY_PATH", () -> "");
        registry.add("LOCAL_KEY_STORE_PATH", () -> "");
        registry.add("LOCAL_TRUST_STORE_PATH", () -> "");
        registry.add("LOCAL_KEY_STORE_PASSWORD", () -> "");
        registry.add("LOCAL_KEY_PASSWORD", () -> "");
        registry.add("LOCAL_ELASTICSEARCH_USERNAME", () -> "");
        registry.add("LOCAL_ELASTICSEARCH_PASSWORD", () -> "");
        registry.add("AMAZON_ACCESS_KEY", () -> "dummy");
        registry.add("AMAZON_SECRET_KEY", () -> "dummy");
        registry.add("AMAZON_BUCKET_NAME", () -> "dummy");
        registry.add("AMAZON_REGION", () -> "ap-northeast-2");
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SearchService searchService;

    /** search.engine=es 일 때만 생기는 빈 — 후보 id 를 관련도 순서로 돌려주는 목으로 둔다. [JA] search.engine=es のときだけできる Bean — 候補 id を関連度順に返すモックとして置く。 */
    @MockitoBean
    private EsProductSearchService es;

    static class Params extends SearchParamsRequest {
        Params() { super(); }
    }

    @BeforeEach
    void seed() {
        Integer seeded = jdbc.queryForObject("select count(*) from product.product where category_id in (?, ?)", Integer.class, CAT, OTHER);
        if (seeded == null || seeded == 0) {
            jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'rel', 'rel'), (?, 'rel-other', 'rel-other')",
                    CAT, OTHER);
            for (long id : List.of(P1, P2, P3, P5)) {
                insert(id, CAT);
            }
            insert(P6, OTHER);
        }
        when(es.searchProductIds(eq("relevance"), anyInt())).thenReturn(RELEVANCE);
    }

    private void insert(long id, long category) {
        jdbc.update("insert into product.product (product_id, category_id, name, slug, brand, status, rating, version) "
                + "values (?, ?, ?, ?, 'b', 'ACTIVE', 0, 0)", id, category, "rel " + id, "rel-" + id);
    }

    private SearchResultDto search(Long category, int page, int size) {
        Params params = new Params();
        params.setSearch("relevance");
        params.setCategory(category == null ? null : String.valueOf(category));
        params.setPage(page);
        params.setPageSize(size);
        params.setIncludeFilters(false);
        return searchService.searchProducts(params, SearchEngine.ES);
    }

    private static List<Long> ids(SearchResultDto r) {
        return r.getProduct().getContent().stream().map(ProductDto::getId).map(Long::valueOf).toList();
    }

    @Test
    @DisplayName("🔴 결과는 ES 의 관련도 순서 — product_id 내림차순이 아니다")
    void keepsRelevanceOrder() {
        assertThat(ids(search(null, 1, 10))).containsExactly(P3, P1, P6, P5, P2);
    }

    @Test
    @DisplayName("🔴 카테고리 조건은 그대로 걸리고 순서는 유지 · 쪽을 나눠도 겹치거나 빠지지 않는다 · 다음 쪽 판단")
    void filtersAndPagesInRelevanceOrder() {
        SearchResultDto first = search(CAT, 1, 2);
        assertThat(ids(first)).containsExactly(P3, P1);
        assertThat(first.getTotalProducts()).as("더 있다 — 받은 수 + 1").isEqualTo(3);

        SearchResultDto second = search(CAT, 2, 2);
        assertThat(ids(second)).containsExactly(P5, P2);
        assertThat(second.getTotalProducts()).as("마지막 쪽 — 정확한 수").isEqualTo(4);

        assertThat(ids(search(CAT, 3, 2))).isEmpty();
    }
}
