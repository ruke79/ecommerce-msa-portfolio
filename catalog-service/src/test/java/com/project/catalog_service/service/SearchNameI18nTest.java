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
            .withDatabaseName("productdb").withUsername("product").withPassword("testpw")
            // 이름 검색이 보낸 SQL 을 본다(namesWithFewMatchesAreProbedWithoutOrder)
            // [JA] 名前検索が送った SQL を見る(namesWithFewMatchesAreProbedWithoutOrder)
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
                // [JA] V28 の (category_id, lower(brand)) も生きている商品全体を含む部分インデックスなので、同じ理由で一緒に外す
                st.execute("drop index product.idx_product_category_brand_lower");
                // V30 의 lower(brand) 도 같다(2026-12-04 — 실습 1,000만에서는 이름 검색 먼저 읽기가 그대로 trigram 셋을 쓴다)
                // [JA] V30 の lower(brand) も同じ(2026-12-04 — 実習 1,000 万では名前検索の先読みがそのまま trigram 三つを使う)
                st.execute("drop index product.idx_product_brand_lower");
                // V31 의 필터 키 GIN 도 살아 있는 상품 전체를 담는 부분 인덱스(빈 배열 · NULL)라 같은 까닭으로
                // [JA] V31 のフィルタキー GIN も生きている商品全体を含む部分インデックス(空配列 · NULL)なので、同じ理由で
                st.execute("drop index product.idx_product_filter_keys");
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

    private List<String> ids(String search, int page) {
        SearchParamsRequest params = mapper.convertValue(Map.of(
                "search", search, "page", page, "pageSize", 20, "includeFilters", false), SearchParamsRequest.class);
        return searchService.searchProducts(params, SearchEngine.POSTGRES).getProduct().getContent().stream()
                .map(ProductDto::getId).toList();
    }

    @Test
    @DisplayName("🔴 맞는 상품이 상한(1000) 이하인 이름 검색은 순서 없이 먼저 읽고(인덱스 길) 앱에서 최신순으로 자른다 — 넘으면 비트맵을 끈 평소 질의(최신순 거꾸로 읽기), 쪽 · 순서는 같다(2026-12-02 · 12-03 운영 503)")
    void namesWithFewMatchesAreProbedWithoutOrder() {
        // 'filler item 99' — 99 · 990 ~ 999 · 9900 ~ 9999 의 111개(상한 이하): 둘째 쪽까지 최신순 그대로
        // [JA] 'filler item 99' — 99 · 990 ~ 999 · 9900 ~ 9999 の 111 個(上限以下): 二ページ目まで最新順そのまま
        List<String> expected = jdbc.queryForList("""
                select product_id::text from product.product where name like '%filler item 99%' order by product_id desc limit 20 offset 20
                """, String.class);
        String before = PgStatementLog.inline(postgres.getLogs());
        assertThat(ids("filler item 99", 2)).isEqualTo(expected);
        String sent = PgStatementLog.inline(postgres.getLogs()).substring(before.length());
        assertThat(sent).as("순서 없는 먼저 읽기 — ORDER BY 없이 LIMIT 1001")
                .containsPattern("(?s)select p1_0\\.product_id from product\\.product p1_0 where .{0,2000}?search_key.{0,2000}? fetch first \\$\\d+ rows only")
                .doesNotContainPattern("(?s)search_key[^\\n]{0,2000}order by p1_0\\.product_id desc")
                .as("맞는 것이 적으면 목록 계획(비트맵 끄기)은 건드리지 않는다").doesNotContain("enable_bitmapscan")
                .as("먼저 읽기는 trigram 비트맵만 — 표 훑기 · 일반 인덱스 훑기를 끄고 되돌린다(2026-12-03 세 글자 말 3 ~ 4초)")
                .containsPattern("(?s)set_config\\('enable_seqscan', 'off', true\\).{0,400}?set_config\\('enable_indexscan', 'off', true\\)"
                        + ".{0,4000}?search_key.{0,2000}? fetch first \\$\\d+ rows only"
                        + ".{0,4000}?set_config\\('enable_seqscan', 'on', true\\).{0,400}?set_config\\('enable_indexscan', 'on', true\\)");
        // '채움' — 2만 개(상한 초과): 평소 질의(최신순 거꾸로 읽기)
        // [JA] '채움' — 2 万個(上限超過): 通常クエリ(最新順の逆読み)
        List<String> many = jdbc.queryForList("""
                select product_id::text from product.product where name_ko like '%채움%' order by product_id desc limit 20
                """, String.class);
        before = PgStatementLog.inline(postgres.getLogs());
        assertThat(ids("채움", 1)).isEqualTo(many);
        assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length()))
                .as("맞는 것이 많으면 비트맵 · 표 훑기를 끄고(최신순 거꾸로 읽기) 평소 질의 → 되돌림 — 2026-12-03 운영 인기 검색어 5초, "
                        + "2026-12-10 v2b: 표 훑기를 열어 두면 조건 하나에 추정이 2 ~ 4개로 떨어져 병렬 표 훑기 + 정렬(6.5초)")
                .containsPattern("(?s)set_config\\('enable_bitmapscan', 'off', true\\).{0,400}?set_config\\('enable_seqscan', 'off', true\\)"
                        + ".{0,4000}?search_key[^\\n]{0,2000}order by p1_0\\.product_id desc"
                        + ".{0,4000}?set_config\\('enable_bitmapscan', 'on', true\\).{0,400}?set_config\\('enable_seqscan', 'on', true\\)");
        assertThat(ids("없는말없는말", 1)).isEmpty();
        // 'ab' — 세 글자 묶음이 없는 짧은 말(2글자 조각 스위치 꺼짐): 인덱스로 못 찾으니 먼저 읽기의 계획은 그대로
        // [JA] 'ab' — 三文字の組がない短い語(2 文字片スイッチ off): インデックスで探せないので、先読みのプランはそのまま
        before = PgStatementLog.inline(postgres.getLogs());
        ids("ab", 1);
        assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length())).as("짧은 말은 비트맵만으로 강제하지 않는다(GIN 을 통째로 훑게 된다)")
                .doesNotContain("enable_seqscan");
    }

    @Test
    @DisplayName("🔴 V29 — 트리거가 이름 · 별칭의 2글자 조각을 채우고(넣을 때 · 별칭을 바꿀 때), 스위치를 켜면 두 글자 말도 인덱스(@>)로 찾는다")
    void bigramArrayFindsTwoLetterTerms() {
        assertThat(jdbc.queryForObject("select name_ngrams @> array['러닝','닝화','ラン'] from product.product where product_id = 9700001",
                Boolean.class)).as("넣을 때 트리거").isTrue();
        jdbc.update("update product.product set name_ko = name_ko || ' 운동화' where product_id = 9700002");
        assertThat(jdbc.queryForObject("select name_ngrams @> array['운동','동화'] from product.product where product_id = 9700002",
                Boolean.class)).as("별칭을 바꿀 때 트리거").isTrue();
        assertThat(jdbc.queryForObject("select array_to_string(product.name_bigrams('ab'), ',')", String.class)).isEqualTo("ab");

        // 빈은 프록시(@Cacheable · 트랜잭션) — 필드는 대상 객체에
        // [JA] Bean はプロキシ(@Cacheable · トランザクション) — フィールドは対象オブジェクトに
        SearchService target = org.springframework.test.util.AopTestUtils.getTargetObject(searchService);
        boolean was = target.nameNgrams;
        target.nameNgrams = true;
        try {
            String before = PgStatementLog.inline(postgres.getLogs());
            assertThat(ids("러닝", 1)).as("두 글자 한국어 별칭").containsExactly("9700001");
            assertThat(ids("ラン", 1)).as("두 글자 일본어 별칭").containsExactly("9700001");
            assertThat(ids("운동", 1)).as("트리거가 채운 새 별칭").containsExactly("9700002");
            assertThat(ids("닝러", 1)).as("조각은 다 있어도 이어져 있지 않으면 LIKE 가 거른다").isEmpty();
            assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length())).contains("name_ngrams @> product.name_bigrams(product.search_key(");
            // 세 글자 묶음이 있는 말은 trigram 그대로 — 조각 조건을 붙이지 않는다(2026-12-10 v2b: 'goods' 에도 붙어 추정이 흔들렸다)
            // [JA] 3 文字の並びがある語は trigram のまま — 断片条件を付けない(2026-12-10 v2b: 'goods' にも付いて推定が揺れた)
            before = PgStatementLog.inline(postgres.getLogs());
            assertThat(ids("러닝화", 1)).containsExactly("9700001");
            assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length())).as("세 글자 말에는 조각 조건 없음")
                    .doesNotContain("name_ngrams @>");
        } finally {
            target.nameNgrams = was;
        }
        // 스위치를 끄면 예전 그대로(조각 조건 없음)
        // [JA] スイッチを切ると以前のまま(片の条件なし)
        String before = PgStatementLog.inline(postgres.getLogs());
        ids("러닝화", 1);
        assertThat(PgStatementLog.inline(postgres.getLogs()).substring(before.length())).doesNotContain("name_ngrams @>");
    }

    @Autowired
    private FacetQueries facetQueries;

    @Test
    @DisplayName("🔴 필터 메뉴의 상세는 Style · Material · Gender 만 — 스펙(ESCI 글머리 · Feature N)은 메뉴에 나오지 않는다(2026-12-03 ops/69 details)")
    void detailMenuShowsOnlyFilterNames() {
        jdbc.update("delete from product.product_details where product_id = 9700001");
        jdbc.update("""
                insert into product.product_details (product_id, name, value, createdat, version) values
                  (9700001, 'Style', 'Lightweight', now(), 0), (9700001, 'Material', 'Mesh', now(), 0),
                  (9700001, 'Gender', 'Unisex', now(), 0), (9700001, 'Feature 1', 'Grippy outsole for wet or dry ground.', now(), 0),
                  (9700001, 'Model', 'A123', now(), 0)
                """);
        try {
            var names = facetQueries.details(CATEGORY).stream().map(d -> d.getName() + "=" + d.getValue()).sorted().toList();
            assertThat(names).containsExactly("Gender=Unisex", "Material=Mesh", "Style=Lightweight");
            var all = facetQueries.details(null).stream().map(d -> d.getName()).distinct().sorted().toList();
            assertThat(all).containsExactly("Gender", "Material", "Style");
        } finally {
            jdbc.update("delete from product.product_details where product_id = 9700001");
        }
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
