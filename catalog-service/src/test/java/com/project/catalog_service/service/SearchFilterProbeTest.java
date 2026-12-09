package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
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
import com.project.common.dto.ProductDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 필터 검색의 먼저 읽기 · 상세 필터 정확 비교 · 브랜드 인덱스(V30) — 실제 PostgreSQL · 실제 SearchService.
 *
 * <p>🐛 2026-12-04 운영(상품 200만): 카테고리 없이 브랜드 · 색상 · 성별을 고르는 동안 검색 질의 시간 초과 10건(503) — 목록 질의
 * ({@code ORDER BY product_id DESC LIMIT})가 드문 브랜드를 최신부터 거꾸로 읽어 표 전체(실습 1,000만 30초 넘음). 그리고 성별 {@code Men} 이
 * {@code ILIKE '%men%'} 라 {@code Women} 도 맞았다.
 *
 * <p>[JA] フィルター検索の先読み · 詳細フィルターの完全一致 · ブランドのインデックス(V30)。
 */
@Tag("containers")
@SpringBootTest
@org.testcontainers.junit.jupiter.Testcontainers
@DisplayName("필터 검색 — 브랜드 · 상세 먼저 읽기 · 상세 정확 비교 · lower(brand) 인덱스 (V30)")
class SearchFilterProbeTest {

    private static final long CATEGORY = 9800L;
    private static final long FIRST = 9_600_000L;

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("productdb").withUsername("product").withPassword("testpw")
            .withCommand("postgres", "-c", "log_statement=all", "-c", "fsync=off");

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
        jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'probe', 'probe')", CATEGORY);
        // 2만 개 · 브랜드 400개(돌아가며) · 색상 하나(#111111) — 드문 브랜드 'Rare Co' 셋은 #aa0000 SKU 도 가진다
        // [JA] 2 万個 · ブランド 400 個(順繰り) · 色一つ(#111111) — 珍しいブランド 'Rare Co' の三つは #aa0000 の SKU も持つ
        jdbc.update("insert into product.product_color (color_id, color, version) values (9801, '#111111', 0), (9802, '#aa0000', 0)");
        jdbc.update("""
                insert into product.product (product_id, category_id, name, slug, brand, status, rating, version)
                select ? + g, ?, 'item ' || g, 'fp-' || g, 'Brand ' || (g % 400), 'ACTIVE', 0, 0 from generate_series(1, 20000) g
                """, FIRST, CATEGORY);
        jdbc.update("""
                insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version)
                select ? + g, ? + g, 9801, 0, 0, 0 from generate_series(1, 20000) g
                """, FIRST, FIRST);
        jdbc.update("""
                insert into product.product (product_id, category_id, name, slug, brand, status, rating, version)
                values (9500001, ?, 'rare men', 'fr-1', 'Rare Co', 'ACTIVE', 0, 0), (9500002, ?, 'rare women', 'fr-2', 'Rare Co', 'ACTIVE', 0, 0),
                       (9500003, ?, 'rare feature', 'fr-3', 'Rare Co', 'ACTIVE', 0, 0)
                """, CATEGORY, CATEGORY, CATEGORY);
        jdbc.update("""
                insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version)
                values (9500001, 9500001, 9802, 0, 0, 0), (9500002, 9500002, 9802, 0, 0, 0), (9500003, 9500003, 9802, 0, 0, 0)
                """);
        // 사이즈: 'rare men' 의 SKU 에만 XS(가격 10) — 카테고리 + 사이즈 + 색상의 드문 겹침
        // [JA] サイズ: 'rare men' の SKU にだけ XS(価格 10) — カテゴリー + サイズ + 色の珍しい重なり
        jdbc.update("insert into product.product_size (skuproduct_id, size, price, quantity, version) values (9500001, 'XS', 10, 5, 0)");
        // 성별: 'rare men' 은 Men, 'rare women' 은 Women, 'rare feature' 는 다른 항목의 값에 'for men' 이 든다 · 2만 개 중 짝수는 Men
        // [JA] 性別: 'rare men' は Men、'rare women' は Women、'rare feature' は別項目の値に 'for men' が入る · 2 万個のうち偶数は Men
        jdbc.update("""
                insert into product.product_details (product_id, name, value, version)
                values (9500001, 'Gender', 'Men', 0), (9500002, 'Gender', 'Women', 0), (9500003, 'Feature 1', 'Made for men', 0)
                """);
        jdbc.update("""
                insert into product.product_details (product_id, name, value, version)
                select ? + g, 'Gender', case when g % 2 = 0 then 'Men' else 'Women' end, 0 from generate_series(1, 20000) g
                """, FIRST);
        jdbc.execute("analyze product.product");
        jdbc.execute("analyze product.product_sku");
        jdbc.execute("analyze product.product_details");
    }

    private List<String> names(Map<String, Object> filters) {
        Map<String, Object> q = new HashMap<>(Map.of("page", 1, "pageSize", 20, "includeFilters", false));
        q.putAll(filters);
        return searchService.searchProducts(mapper.convertValue(q, SearchParamsRequest.class), SearchEngine.POSTGRES)
                .getProduct().getContent().stream().map(ProductDto::getName).toList();
    }

    @Test
    @DisplayName("🔴 성별 Men 은 그 항목의 값이 Men 인 상품만 — Women · 다른 항목의 'for men' 은 아니다(예전 ILIKE '%men%')")
    void genderMatchesExactValueOfThatDetail() {
        assertThat(names(Map.of("brand", "^Rare Co", "gender", "^Men"))).containsExactly("rare men");
        assertThat(names(Map.of("brand", "^Rare Co", "gender", "^Women"))).containsExactly("rare women");
        assertThat(names(Map.of("brand", "^Rare Co", "gender", "^men|^Unisex"))).as("대소문자 없이 · 고른 값 중 하나").containsExactly("rare men");
        assertThat(names(Map.of("brand", "^Rare Co", "color", "^#aa0000", "gender", "^Men"))).as("브랜드 + 색상 + 성별").containsExactly("rare men");
    }

    @Test
    @DisplayName("🔴 카테고리 없이 브랜드를 고른 검색은 브랜드 id 를 먼저(비트맵만) 읽고 그 안에서 나머지 조건 — 순서 없이, 앱에서 최신순으로 자른다")
    void brandSearchIsProbedWithoutOrder() {
        String before = PgStatementLog.inline(postgres.getLogs());
        assertThat(names(Map.of("brand", "^Rare Co", "color", "^#aa0000"))).containsExactly("rare feature", "rare women", "rare men");
        String sent = PgStatementLog.inline(postgres.getLogs()).substring(before.length());
        assertThat(sent).as(sent)
                .containsPattern("(?s)set_config\\('enable_seqscan', 'off', true\\).{0,400}?set_config\\('enable_indexscan', 'off', true\\)"
                        + ".{0,4000}?select p1_0\\.product_id from product\\.product p1_0 where .{0,4000}?lower\\(p1_0\\.brand\\) like"
                        + ".{0,2000}? fetch first \\$\\d+ rows only"
                        + ".{0,4000}?set_config\\('enable_seqscan', 'on', true\\).{0,400}?set_config\\('enable_indexscan', 'on', true\\)")
                .as("브랜드에서 출발 — 브랜드 id(상한 5,000) 안에서만 나머지 조건(색상 EXISTS)을 본다(플래너 추정이 빗나가 성별에서 출발하던 것)")
                // 한 문장 안에서(줄바꿈 없이) — 다음 문장(쪽 자르기의 product_id in)과 이어 맞지 않게
                // [JA] 一つの文の中で(改行なしで) — 次の文(ページ切りの product_id in)とつながって一致しないように
                .containsPattern("select p1_0\\.product_id from product\\.product p1_0 where [^\\n]{0,3000}?exists\\(select 1 from product\\.product_sku"
                        + "[^\\n]{0,3000}?p1_0\\.product_id in \\(")
                .as("드문 브랜드는 최신부터 거꾸로 읽는 목록 질의로 가지 않는다")
                .doesNotContainPattern("(?s)lower\\(p1_0\\.brand\\) like[^\\n]{0,2000}order by p1_0\\.product_id desc")
                .as("상세 조인 · DISTINCT 는 없다").doesNotContain("left join product.product_details").doesNotContain("select distinct");
    }

    @Test
    @DisplayName("맞는 상품이 많은 브랜드 · 색상만 건 검색은 평소 질의(최신순) — 순서 · 쪽은 같다")
    void manyMatchesAndColorOnlyKeepOrderedQuery() {
        // '^Brand 1' — Brand 1 · 10 ~ 19 · 100 ~ 199 의 111개 × 50 = 5,550개(상한 초과)
        // [JA] '^Brand 1' — Brand 1 · 10 ~ 19 · 100 ~ 199 の 111 個 × 50 = 5,550 個(上限超過)
        List<String> expected = jdbc.queryForList("""
                select name from product.product where status <> 'DELETED' and lower(brand) like 'brand 1%' order by product_id desc limit 20
                """, String.class);
        assertThat(names(Map.of("brand", "^Brand 1"))).isEqualTo(expected);

        String before = PgStatementLog.inline(postgres.getLogs());
        assertThat(names(Map.of("color", "^#111111", "category", String.valueOf(CATEGORY)))).hasSize(20);
        assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length())).as("색상만이면 먼저 읽지 않는다(거꾸로 읽기가 몇 ms)")
                .doesNotContain("enable_seqscan").containsPattern("order by p1_0\\.product_id desc");
    }

    @Test
    @DisplayName("🔴 V30 인덱스가 있고, 카테고리 없는 브랜드 앞부분(ESCAPE '!' 꼴 그대로)이 그 인덱스로 읽힌다")
    void usesBrandIndexWithoutCategory() {
        assertThat(jdbc.queryForObject("select count(*) from pg_indexes where indexname = 'idx_product_brand_lower'", Integer.class))
                .isEqualTo(1);
        String plan = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                // V28 (category_id, lower(brand)) 를 통째로 훑는 길도 있다 — 이 인덱스가 쓰이는지만 보려고 한 트랜잭션 안에서 지우고 되돌린다
                // [JA] V28 (category_id, lower(brand)) を丸ごと走査する道もある — このインデックスが使われるかだけを見るため、一つのトランザクション内で消して戻す
                st.execute("drop index product.idx_product_category_brand_lower");
                st.execute("set local enable_seqscan = off");
                StringBuilder out = new StringBuilder();
                try (var rs = st.executeQuery("explain select product_id from product.product where status <> 'DELETED'"
                        + " and lower(brand) like 'rare co%' escape '!'")) {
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
        assertThat(plan).as(plan).contains("idx_product_brand_lower").doesNotContain("Seq Scan");
    }

    @Test
    @DisplayName("🔴 V31 · V32 트리거 — SKU · 사이즈 · 상세를 넣으면 그 상품의 필터 키(c: · s: · cs: · d:)를 셈한다, 세션에서 끄면(product.filter_keys_trigger) 건너뛴다")
    void filterKeysTriggerFillsKeys() {
        String keys = jdbc.queryForObject("select array_to_string(filter_keys, ',') from product.product where product_id = 9500001", String.class);
        assertThat(keys).isEqualTo("c:#aa0000,cs:#aa0000|xs,d:gender=men,s:xs");
        assertThat(jdbc.queryForObject("select array_to_string(filter_keys, ',') from product.product where product_id = 9500002", String.class))
                .isEqualTo("c:#aa0000,d:gender=women");
        assertThat(jdbc.queryForObject("select array_to_string(filter_keys, ',') from product.product where product_id = 9500003", String.class))
                .as("메뉴 밖 항목(Feature 1)은 키가 아니다").isEqualTo("c:#aa0000");
        String skipped = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("select set_config('product.filter_keys_trigger', 'off', true)");
                st.execute("insert into product.product_size (skuproduct_id, size, price, quantity, version) values (9500002, 'L', 10, 5, 0)");
                try (var rs = st.executeQuery("select array_to_string(filter_keys, ',') from product.product where product_id = 9500002")) {
                    rs.next();
                    return rs.getString(1);
                }
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        });
        assertThat(skipped).as("트리거를 끈 세션 — 그대로").isEqualTo("c:#aa0000,d:gender=women");
    }

    @Test
    @DisplayName("🔴 필터 키를 켜면(catalog.search.filter-keys) 카테고리 + 사이즈 + 색상은 키(cs:색상|사이즈)로 먼저 읽는다 — 결과는 같다, 끄면 키를 쓰지 않는다")
    void filterKeysNarrowRareSizeColorCombos() {
        SearchService target = org.springframework.test.util.AopTestUtils.getTargetObject(searchService);
        Map<String, Object> q = Map.of("category", String.valueOf(CATEGORY), "size", "^XS", "color", "^#aa0000|^#111111");
        String before = PgStatementLog.inline(postgres.getLogs());
        assertThat(names(q)).containsExactly("rare men");
        assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length())).as("꺼져 있으면 키로 거르지 않는다").doesNotContain("filter_keys &&");
        target.filterKeys = true;
        try {
            before = PgStatementLog.inline(postgres.getLogs());
            assertThat(names(Map.of("category", String.valueOf(CATEGORY), "size", "^xs", "color", "^#AA0000|^#111111"))).containsExactly("rare men");
            String sent = PgStatementLog.inline(postgres.getLogs()).substring(before.length());
            assertThat(sent).as(sent)
                    .containsPattern("set_config\\('enable_seqscan', 'off', true\\)")
                    .containsPattern("select p1_0\\.product_id from product\\.product p1_0 where [^\\n]{0,4000}?\\(p1_0\\.filter_keys && string_to_array\\(");
            assertThat(sent).as("켜면 색상 · 사이즈는 키 조건만 — SKU EXISTS 를 함께 두면 플래너가 그쪽에서 출발한다").doesNotContain("exists(select 1 from product.product_sku");
            assertThat(names(Map.of("category", String.valueOf(CATEGORY), "size", "^XS", "color", "^#111111"))).as("그 짝이 없으면 0건").isEmpty();
            assertThat(names(Map.of("category", String.valueOf(CATEGORY), "size", "^xs", "color", "^#AA0000", "highPrice", "0.01")))
                    .as("가격은 키에 없다 — 가격이 있으면 SKU EXISTS 도").isEmpty();
            // 상세(V32 — d:gender=men): 카테고리 + 성별도 키로 먼저 읽는다 · 결과는 정확 비교와 같다
            // [JA] 詳細(V32 — d:gender=men): カテゴリー + 性別もキーで先に読む · 結果は正確な比較と同じ
            before = PgStatementLog.inline(postgres.getLogs());
            assertThat(names(Map.of("category", String.valueOf(CATEGORY), "brand", "^Rare Co", "gender", "^Women"))).containsExactly("rare women");
            List<String> men = names(Map.of("category", String.valueOf(CATEGORY), "gender", "^Men", "pageSize", 5));
            assertThat(men).hasSize(5).doesNotContain("rare women");
            String detailSent = PgStatementLog.inline(postgres.getLogs()).substring(before.length());
            assertThat(detailSent).containsPattern("filter_keys && string_to_array\\(")
                    .as("켜면 상세는 키 조건만 — 상세 EXISTS 를 함께 두면 플래너가 성별 줄에서 출발한다(실습 6초)")
                    .doesNotContain("exists(select 1 from product.product_details");
        } finally {
            target.filterKeys = false;
        }
    }

    @Test
    @DisplayName("필터 키 — 색상 · 사이즈 둘이면 고른 것의 모든 짝(cs:), 하나면 그 키, 소문자")
    void filterKeysOfParams() {
        SearchParamsRequest both = mapper.convertValue(Map.of("color", "^#AA0000|^#111111", "size", "^XS"), SearchParamsRequest.class);
        assertThat(SearchService.filterKeysOf(both)).containsExactly("cs:#aa0000|xs", "cs:#111111|xs");
        assertThat(SearchService.filterKeysOf(mapper.convertValue(Map.of("size", "^M|^L"), SearchParamsRequest.class))).containsExactly("s:m", "s:l");
        assertThat(SearchService.filterKeysOf(mapper.convertValue(Map.of("brand", "^Acme"), SearchParamsRequest.class))).isNull();
    }
}
