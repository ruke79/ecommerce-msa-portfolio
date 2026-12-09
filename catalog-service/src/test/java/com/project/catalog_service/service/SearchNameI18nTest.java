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
import javax.sql.DataSource;

/**
 * 상품 이름의 한국어 · 일본어 별칭(catalog V27, docs/105 §16)으로 찾는다 — 실제 PostgreSQL · 실제 SearchService.
 *
 * <p>별칭(name_ko · name_ja)은 검색에만 쓴다 — 결과는 영어 원래 이름 그대로. V27 이 Flyway 로 끝나는지(처음 판의 CONCURRENTLY 는 Flyway 의
 * 다른 연결을 기다리며 멈췄다), 이름 · 별칭 셋의 OR 가 각자의 식 인덱스를 함께 쓰는지(BitmapOr)도 본다. 검색 기록의 제안 후보도 별칭으로
 * 상품이 있는지 본다(SearchSuggestionCandidates.productMatcher) — 보지 않으면 한국어 · 일본어 검색어는 늘 후보에서 빠진다.
 *
 * <p>[JA] 商品名の韓国語 · 日本語の別名で探す — 実際の PostgreSQL · SearchService。結果は英語の元の名前のまま。
 */
@Tag("containers")
@SpringBootTest
@org.testcontainers.junit.jupiter.Testcontainers
@DisplayName("상품 이름 별칭 검색 — 한국어 · 일본어 (V27)")
class SearchNameI18nTest {

    private static final long CATEGORY = 9700L;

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
        jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'i18n', 'i18n')", CATEGORY);
        Object[][] products = {
                { 9_700_001L, "Arbel Lightweight Running Shoes A123", "Arbel 경량 러닝화 A123", "Arbel 軽量ランニングシューズ A123" },
                { 9_700_002L, "Kalu Non-Stick Robot Vacuum R10", "Kalu 논스틱 로봇청소기 R10", "Kalu 焦げ付かないロボット掃除機 R10" },
                { 9_700_003L, "Real Seed Product #3", null, null },   // 별칭 없는 상품 — 영어로만 찾는다
                // [JA] 別名のない商品 — 英語でのみ見つかる
        };
        for (Object[] p : products) {
            jdbc.update("insert into product.product (product_id, category_id, name, name_ko, name_ja, slug, brand, status, rating, version) "
                    + "values (?, ?, ?, ?, ?, ?, 'b', 'ACTIVE', 0, 0)", p[0], CATEGORY, p[1], p[2], p[3], "i18n-" + p[0]);
        }
        // 다른 카테고리 2만 개(별칭도 있다) — 플래너가 인덱스를 고를 만한 크기
        // [JA] 別カテゴリ 2 万件(別名もある) — プランナーがインデックスを選びうる大きさ
        jdbc.update("insert into product.category (category_id, category_name, slug) values (9701, 'filler', 'filler')");
        jdbc.update("""
                insert into product.product (product_id, category_id, name, name_ko, name_ja, slug, brand, status, rating, version)
                select 9_800_000 + g, 9701, 'filler item ' || g, '채움 ' || g, '詰め物 ' || g, 'filler-' || g, 'b', 'ACTIVE', 0, 0
                from generate_series(1, 20000) g
                """);
        jdbc.execute("analyze product.product");
    }

    private List<String> names(String search) {
        SearchParamsRequest params = mapper.convertValue(Map.of(
                "search", search, "category", String.valueOf(CATEGORY), "page", 1, "pageSize", 20, "includeFilters", false),
                SearchParamsRequest.class);
        SearchResultDto r = searchService.searchProducts(params, SearchEngine.POSTGRES);
        return r.getProduct().getContent().stream().map(ProductDto::getName).sorted().toList();
    }

    @Test
    @DisplayName("🔴 한국어 · 일본어 별칭으로 찾고 영어 원래 이름을 돌려준다 · 영어 · 별칭 없는 상품은 그대로")
    void findsByKoreanAndJapaneseAliases() {
        assertThat(names("러닝화")).containsExactly("Arbel Lightweight Running Shoes A123");
        assertThat(names("로봇청소기")).containsExactly("Kalu Non-Stick Robot Vacuum R10");
        assertThat(names("ランニングシューズ")).containsExactly("Arbel Lightweight Running Shoes A123");
        assertThat(names("ﾛﾎﾞｯﾄ掃除機")).as("반각 카나도 NFKC 로").containsExactly("Kalu Non-Stick Robot Vacuum R10");
        assertThat(names("running")).containsExactly("Arbel Lightweight Running Shoes A123");
        assertThat(names("seed product")).containsExactly("Real Seed Product #3");
        assertThat(names("없는말")).isEmpty();
    }

    @Test
    @DisplayName("🔴 V27 이 Flyway 로 끝나고(기동이 멈추지 않는다) · 이름 · 별칭 셋의 OR 가 각자의 식 인덱스를 함께 쓴다")
    void indexesAreBuiltAndUsed() {
        assertThat(jdbc.queryForObject("select count(*) from product.flyway_schema_history where version = '27' and success",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from pg_index x join pg_class i on i.oid = x.indexrelid
                where i.relname in ('idx_product_name_ko_search_key_trgm', 'idx_product_name_ja_search_key_trgm') and x.indisvalid
                """, Integer.class)).isEqualTo(2);
        // 작은 표(2만)에서는 플래너가 표 훑기나 살아 있는 상품 전체 인덱스(idx_product_category_live)를 더 싸게 본다 — 별칭 인덱스를
        // **쓸 수 있는지**(부분 인덱스 조건 name_ko IS NOT NULL 이 질의에서 증명되는지)만 보려고, 한 트랜잭션 안에서 그 인덱스를 지우고
        // 표 훑기를 끈 뒤 계획을 받고 되돌린다. 쓸 수 없으면 그래도 Seq Scan 이 나온다.
        // [JA] 小さい表(2 万)ではプランナーが表スキャンや生きている商品全体のインデックス(idx_product_category_live)を安く見る — 別名インデックスを**使えるか**(部分インデックス条件 name_ko IS NOT NULL がクエリから証明できるか)だけを見るため、一つのトランザクション内でそのインデックスを消し、表スキャンを切って計画を取り、元に戻す。使えなければそれでも Seq Scan になる。
        String plan = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("drop index product.idx_product_category_live");
                // V28 의 (category_id, lower(brand)) 도 살아 있는 상품 전체를 담는 부분 인덱스라 같은 까닭으로 함께 뺀다
                st.execute("drop index product.idx_product_category_brand_lower");
                st.execute("set local enable_seqscan = off");
                StringBuilder out = new StringBuilder();
                try (var rs = st.executeQuery("""
                        explain select product_id from product.product where status <> 'DELETED' and (
                            product.search_key(name) like '%' || product.search_key('러닝화') || '%' escape '!'
                         or product.search_key(name_ko) like '%' || product.search_key('러닝화') || '%' escape '!'
                         or product.search_key(name_ja) like '%' || product.search_key('러닝화') || '%' escape '!')
                        """)) {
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
        assertThat(plan).as(plan).contains("BitmapOr").contains("idx_product_name_ko_search_key_trgm")
                .contains("idx_product_name_ja_search_key_trgm").contains("idx_product_name_search_key_trgm")
                .doesNotContain("Seq Scan");
    }

    @Autowired
    private DataSource dataSource;

    @Test
    @DisplayName("🔴 검색 기록의 제안 후보 — 한국어 · 일본어 검색어도 별칭으로 상품이 있으면 남는다")
    void suggestionCandidatesSeeAliases() {
        var matcher = com.project.catalog_service.searchlog.SearchSuggestionCandidatesAccess.productMatcher(dataSource);
        assertThat(matcher.test("러닝화")).isTrue();
        assertThat(matcher.test("掃除機")).isTrue();
        assertThat(matcher.test("없는말")).isFalse();
    }
}
