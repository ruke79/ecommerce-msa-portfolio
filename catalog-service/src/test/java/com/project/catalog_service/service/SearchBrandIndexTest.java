package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.DockerImageName;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 브랜드 필터 — 대소문자 없는 앞부분 일치 + 인덱스 (category_id, lower(brand)) (catalog V28) · 실제 PostgreSQL · 실제 SearchService.
 *
 * <p>🐛 2026-12-02 실습 전수 점검(상품 1,000만): 하위 카테고리 안에 몇 개뿐인 브랜드를 메뉴에서 고르면 503 · 2 ~ 4초 — ILIKE '%값%' 라
 * 인덱스를 못 써 최신 상품부터 수만 줄을 훑었다(8.2초). 이제 그 브랜드의 상품만 읽는다(20ms).
 *
 * <p>[JA] ブランドフィルター — 大文字小文字なしの前方一致 + (category_id, lower(brand)) インデックス。実際の PostgreSQL · SearchService。
 */
@Tag("containers")
@SpringBootTest
@org.testcontainers.junit.jupiter.Testcontainers
@DisplayName("브랜드 필터 — 앞부분 일치 · (category, lower(brand)) 인덱스 (V28)")
class SearchBrandIndexTest {

    private static final long CATEGORY = 9900L;
    private static final long SUB = 9901L;

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("productdb").withUsername("product").withPassword("testpw");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw");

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

    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void seed() {
        Integer seeded = jdbc.queryForObject("select count(*) from product.product where category_id = ?", Integer.class, CATEGORY);
        if (seeded != null && seeded > 0) {
            return;
        }
        jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'brand', 'brand')", CATEGORY);
        jdbc.update("insert into product.subcategory (subcategory_id, subcategory_name, slug, category_id) values (?, 'sub', 'sub', ?)", SUB, CATEGORY);
        // 2만 개 · 브랜드 400개(돌아가며) · 짝수 상품만 하위 카테고리 — 'Rare Co' 는 하위 안에 세 개뿐
        // [JA] 2 万個 · ブランド 400 個(順繰り) · 偶数の商品だけ下位カテゴリー — 'Rare Co' は下位の中に三つだけ
        jdbc.update("""
                insert into product.product (product_id, category_id, name, slug, brand, status, rating, version)
                select 9_900_000 + g, ?, 'item ' || g, 'b-' || g, 'Brand ' || (g % 400), 'ACTIVE', 0, 0 from generate_series(1, 20000) g
                """, CATEGORY);
        jdbc.update("""
                insert into product.product (product_id, category_id, name, slug, brand, status, rating, version)
                values (9_800_001, ?, 'rare 1', 'r-1', 'Rare Co', 'ACTIVE', 0, 0), (9_800_002, ?, 'rare 2', 'r-2', 'Rare Co', 'ACTIVE', 0, 0),
                       (9_800_003, ?, 'rare 3', 'r-3', 'Rare Co', 'ACTIVE', 0, 0)
                """, CATEGORY, CATEGORY, CATEGORY);
        jdbc.update("""
                insert into product.product_subcategory (proc_subcategory_id, product_id, subcategory_id, version)
                select row_number() over (), product_id, ?, 0 from product.product
                where category_id = ? and (product_id % 2 = 0 or brand = 'Rare Co')
                """, SUB, CATEGORY);
        jdbc.execute("analyze product.product");
        jdbc.execute("analyze product.product_subcategory");
    }

    private List<String> names(String brand, String sub) {
        java.util.Map<String, Object> q = new java.util.HashMap<>(Map.of("category", String.valueOf(CATEGORY), "brand", brand,
                "page", 1, "pageSize", 20, "includeFilters", false));
        if (sub != null) {
            q.put("subCategory", sub);
        }
        SearchResultDto r = searchService.searchProducts(mapper.convertValue(q, SearchParamsRequest.class), SearchEngine.POSTGRES);
        return r.getProduct().getContent().stream().map(ProductDto::getName).sorted().toList();
    }

    @Test
    @DisplayName("🔴 메뉴의 브랜드(정확한 이름 · '^값')를 대소문자 없이 앞부분으로 찾는다 — 하위 안의 드문 브랜드 · 다른 대소문자 · 가운데 글자는 안 맞음")
    void brandPrefixMatches() {
        assertThat(names("^Rare Co", String.valueOf(SUB))).containsExactly("rare 1", "rare 2", "rare 3");
        assertThat(names("^rare co", String.valueOf(SUB))).as("대소문자 없이").hasSize(3);
        assertThat(names("^Co", String.valueOf(SUB))).as("가운데 글자는 앞부분이 아니다").isEmpty();
        assertThat(names("^Brand 7", null)).as("Brand 7 · 70 ~ 79 · 7?? 의 앞부분").isNotEmpty();
    }

    @Test
    @DisplayName("🔴 V28 인덱스가 있고, 카테고리 + 브랜드 앞부분(ESCAPE '!' 꼴 그대로)이 그 인덱스로 읽힌다")
    void usesCategoryBrandIndex() {
        assertThat(jdbc.queryForObject("select count(*) from pg_indexes where indexname = 'idx_product_category_brand_lower'", Integer.class))
                .isEqualTo(1);
        String plan = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                // 작은 표에서는 카테고리 인덱스로 훑는 쪽이 싸게 보인다 — 쓸 수 있는지만 보려고 한 트랜잭션 안에서 그 인덱스를 지우고 되돌린다
                // [JA] 小さい表ではカテゴリーインデックスで走査する方が安く見える — 使えるかだけを見るため、一つのトランザクション内でそのインデックスを消して戻す
                st.execute("drop index product.idx_product_category_live");
                st.execute("set local enable_seqscan = off");
                StringBuilder out = new StringBuilder();
                try (var rs = st.executeQuery("explain select product_id from product.product where status <> 'DELETED' and category_id = "
                        + CATEGORY + " and lower(brand) like 'rare co%' escape '!' order by product_id desc limit 21")) {
                    while (rs.next()) {
                        out.append(rs.getString(1)).append('\n');
                    }
                }
                return out.toString();
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        });
        assertThat(plan).as(plan).contains("idx_product_category_brand_lower").doesNotContain("Seq Scan");
    }
}
