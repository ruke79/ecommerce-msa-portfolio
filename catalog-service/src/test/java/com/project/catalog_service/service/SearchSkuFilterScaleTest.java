package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.DockerImageName;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 가격 · 색상 · 사이즈 필터 검색 — 실제 PostgreSQL 에서, 상품 7만 개 카테고리와 할인 · 기획전이 섞인 작은 카테고리.
 *
 * <p>🐛 2026-10-19 데이터 규모 측정(상품 100만, docs/83 §5): 필터 검색을 초당 3번 섞자 catalog 3개가 20초 만에
 * {@code OutOfMemoryError: Java heap space} 로 쓰러졌다(실패 93.76%). 후보 SKU 를 카테고리와 상관없이 전부 앱으로 읽고(가격대는 하한
 * 이상인 사이즈 줄 전부) 맞는 id 를 {@code IN (…)} 으로 다시 보냈다 — 7만 개면 바인드 변수 한도(65,535)에도 걸린다. 이제 EXISTS 로
 * DB 안에서 판정한다. 값의 규칙(화면의 할인가 · 기획전은 높은 쪽 · 앞부분 일치)은 예전과 같아야 한다.
 *
 * <p>[JA] 価格 · 色 · サイズのフィルター検索 — 本物の PostgreSQL で。以前は候補を全部アプリに読み IN で送り直し、100 万商品で
 *      ヒープ不足になった(7 万件ならバインド変数の上限にも掛かる)。今は EXISTS で DB の中で判定する。
 */
@Tag("containers")
@SpringBootTest
@org.testcontainers.junit.jupiter.Testcontainers
@DisplayName("필터 검색 — 상품 7만 개 카테고리 · 할인가 · 기획전 (EXISTS)")
class SearchSkuFilterScaleTest {

    private static final long BIG = 9300L;
    private static final long SMALL = 9301L;
    /** 카테고리 전체에 기획전 20% 가 걸린 카테고리. */
    // [JA] カテゴリ全体に企画展 20% がかかったカテゴリ。
    private static final long SALE = 9302L;
    private static final int PRODUCTS = 70_000;
    private static final long FIRST_ID = 9_300_000L;
    /** 작은 카테고리(SMALL)의 상품 — 정가 · 상시 할인 · 색상 · 사이즈가 다르다. */
    // [JA] 小さいカテゴリ(SMALL)の商品 — 定価・常時割引・色・サイズが異なる。
    private static final long P_SKU30 = 9_400_001L;     // 100 · 상시 30% → 70 · Navy Blue · M ／ [JA] 100・常時 30% → 70・Navy Blue・M
    private static final long P_PLAIN = 9_400_002L;     // 85 · 0% → 85 · Red · XL
    private static final long P_EVENT50 = 9_400_003L;   // 100 · 상시 10% · 상품 기획전 50% → 50 · Red · M ／ [JA] 100・常時 10%・商品企画展 50% → 50・Red・M
    /** 기획전 카테고리(SALE, 20%)의 상품. */
    // [JA] 企画展カテゴリ(SALE, 20%)の商品。
    private static final long P_BOTH = 9_400_004L;      // 100 · 0% · 상품 기획전 40% + 카테고리 20% → 60 · Red · L ／ [JA] 100・0%・商品企画展 40% + カテゴリ 20% → 60・Red・L
    private static final long P_CATEGORY = 9_400_005L;  // 100 · 0% · 카테고리 20% → 80 · Red · L ／ [JA] 100・0%・カテゴリ 20% → 80・Red・L
    /** 사이즈 가격이 벌어진 상품(GAP 카테고리) — 100 · 300, 범위 칸으로는 200 띠에 걸리지만 맞는 사이즈가 없다(정확성 — 0건이 정답). */
    // [JA] サイズ価格が離れた商品(GAP カテゴリ) — 100 · 300、範囲の列では 200 帯に掛かるが合うサイズがない(正確さ — 0 件が正解)。
    private static final long GAP = 9303L;
    private static final long P_GAP = 9_400_006L;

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
        // 필터 메뉴 미리 채우기(FacetWarmer — 기동 5분 뒤) 끔: 🐛 2026-12-10 CI 두 번 빨강 — 7만 개 시드가 부하로 6분을 넘자 미리 채우기가
        // 시드 도중에 돌아 덜 들어간 사이즈 목록을 캐시에 넣었고, '없는 사이즈 → 0건' 판정으로 ^m · ^l 이 0건이었다(초록 실행은 시드 4분).
        // 2초마다 돌게 하면 매번 재현된다. [JA] フィルターメニューの事前計算を切る — シードが 6 分を超えると途中で動き、未投入のサイズ一覧を
        // キャッシュして「ないサイズ → 0 件」と判定した(2 秒ごとに動かすと毎回再現)。
        registry.add("catalog.facets.warm.enabled", () -> "false");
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
    private EventPricing eventPricing;

    /** 검색 결과 캐시(search_cache) — 스위치를 바꾼 뒤 같은 조건이 캐시에서 나오지 않게 비운다. */
    // [JA] 検索結果キャッシュ — スイッチを変えた後、同じ条件がキャッシュから出ないように空にする。
    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("redisCacheManager")
    private org.springframework.cache.CacheManager redisCacheManager;

    /** SearchParamsRequest 는 protected 기본 생성자만 있다. */
    // [JA] SearchParamsRequest には protected のデフォルトコンストラクタしかない。
    static class Params extends SearchParamsRequest {
        Params() { super(); }
    }

    @BeforeEach
    void seed() {
        Integer seeded = jdbc.queryForObject("select count(*) from product.product where category_id = ?", Integer.class, BIG);
        if (seeded == null || seeded != PRODUCTS) {
            jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'big', 'big'), (?, 'small', 'small'), (?, 'sale', 'sale')",
                    BIG, SMALL, SALE);
            jdbc.update("insert into product.product_color (color_id, color, version) values (9301, 'Red', 0), (9302, 'Navy Blue', 0)");
            // 큰 카테고리: 상품마다 SKU 하나(Red) · 사이즈 하나(M, 10.00)
            // [JA] 大きいカテゴリ: 商品ごとに SKU 一つ(Red)・サイズ一つ(M, 10.00)
            jdbc.update("""
                    insert into product.product (product_id, category_id, name, slug, brand, status, rating, version)
                    select ? + g, ?, 'big ' || g, 'big-' || g, 'b', 'ACTIVE', 0, 0 from generate_series(1, ?) g
                    """, FIRST_ID, BIG, PRODUCTS);
            jdbc.update("""
                    insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version)
                    select ? + g, ? + g, 9301, 0, 0, 0 from generate_series(1, ?) g
                    """, FIRST_ID, FIRST_ID, PRODUCTS);
            jdbc.update("""
                    insert into product.product_size (skuproduct_id, size, price, quantity, version)
                    select ? + g, 'M', 10, 5, 0 from generate_series(1, ?) g
                    """, FIRST_ID, PRODUCTS);

            Object[][] small = { { P_SKU30, "100", 30, 9302, "M", SMALL }, { P_PLAIN, "85", 0, 9301, "XL", SMALL },
                    { P_EVENT50, "100", 10, 9301, "M", SMALL }, { P_BOTH, "100", 0, 9301, "L", SALE }, { P_CATEGORY, "100", 0, 9301, "L", SALE } };
            for (Object[] p : small) {
                long id = (Long) p[0];
                jdbc.update("insert into product.product (product_id, category_id, name, slug, brand, status, rating, version) "
                        + "values (?, ?, ?, ?, 'b', 'ACTIVE', 0, 0)", id, p[5], "small " + id, "small-" + id);
                jdbc.update("insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) values (?, ?, ?, ?, 0, 0)",
                        id, id, p[3], p[2]);
                jdbc.update("insert into product.product_size (skuproduct_id, size, price, quantity, version) values (?, ?, ?, 5, 0)",
                        id, p[4], new BigDecimal((String) p[1]));
            }
            // 진행 중인 기획전 둘 — 상품 지정(50% · 40%)과 SALE 카테고리 전체 20%
            // [JA] 進行中の企画展二つ — 商品指定(50%・40%)と SALE カテゴリ全体 20%
            jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'gap', 'gap')", GAP);
            jdbc.update("insert into product.product (product_id, category_id, name, slug, brand, status, rating, version) "
                    + "values (?, ?, 'gap', 'gap', 'b', 'ACTIVE', 0, 0)", P_GAP, GAP);
            jdbc.update("insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) values (?, ?, 9301, 0, 0, 0)",
                    P_GAP, P_GAP);
            jdbc.update("insert into product.product_size (skuproduct_id, size, price, quantity, version) values (?, 'S', 100, 5, 0), (?, 'L', 300, 5, 0)",
                    P_GAP, P_GAP);
            jdbc.update("insert into content.event (event_id, title, slug, status) values (9301, 'e1', 'e1', 'ACTIVE'), (9302, 'e2', 'e2', 'ACTIVE')");
            jdbc.update("insert into content.event_product (event_id, product_id, discount_rate) values (9301, ?, 50), (9301, ?, 40)", P_EVENT50, P_BOTH);
            jdbc.update("insert into content.event_category (event_id, category_id, discount_rate) values (9302, ?, 20)", SALE);
            jdbc.execute("vacuum analyze product.product");
        }
        eventPricing.refresh();
    }

    private SearchResultDto search(long category, String low, String high, String color, String size) {
        Params params = new Params();
        params.setCategory(String.valueOf(category));
        params.setPage(1);
        params.setPageSize(10);
        params.setIncludeFilters(false);
        params.setLowPrice(low == null ? null : new BigDecimal(low));
        params.setHighPrice(high == null ? null : new BigDecimal(high));
        params.setColor(color);
        params.setSize(size);
        return searchService.searchProducts(params, SearchEngine.POSTGRES);
    }

    private static List<Long> ids(SearchResultDto r) {
        return r.getProduct().getContent().stream().map(ProductDto::getId).map(Long::valueOf).sorted().toList();
    }

    private SearchResultDto search(long category, String low, int page) {
        Params params = new Params();
        params.setCategory(String.valueOf(category));
        params.setPage(page);
        params.setPageSize(10);
        params.setIncludeFilters(false);
        params.setLowPrice(new BigDecimal(low));
        return searchService.searchProducts(params, SearchEngine.POSTGRES);
    }

    @Test
    @DisplayName("🔴 7만 개 카테고리의 가격대 · 색상 · 사이즈 필터가 실패하지 않는다 — 예전: 후보를 전부 앱으로 읽어 IN (65,535 한도 · 힙)")
    void filtersOnHugeCategory() {
        SearchResultDto priced = search(BIG, "5", "20", null, null);
        assertThat(priced.getProduct().getContent()).hasSize(10);
        assertThat(priced.getTotalProducts()).as("더 있다 — 받은 수 + 1").isEqualTo(11);

        assertThat(search(BIG, null, null, "^Red", null).getProduct().getContent()).hasSize(10);
        assertThat(search(BIG, "5", "20", "^red", "^m").getProduct().getContent()).as("대소문자 무시").hasSize(10);
        assertThat(search(BIG, "11", null, null, null).getTotalProducts()).as("맞는 것이 없으면 0 — 전부가 아니다").isZero();
    }

    /**
     * 🐛 2026-10-25 운영(상품 200만 · 카테고리 하나에 55,395개): 필터 검색의 개수 세기가 상품마다 EXISTS 를 돌려 42초 — 검색 상한 5초에
     * 걸려 가격 필터가 늘 503 이었다. 이제 필터 검색은 끝까지 세지 않고 한 쪽 + 1 만 가져온다. 화면(browse.jsx nextPageParam)은
     * "받은 수 < total" 이면 다음 쪽을 부르므로, 더 있으면 받은 수 + 1, 마지막 쪽은 정확한 수여야 무한 스크롤이 이어지고 멈춘다.
     *
     * <p>[JA] 本番(200 万商品)でフィルター検索の件数が 42 秒かかり常に 503 だった。今は最後まで数えない — あれば「受け取った数 + 1」、
     *      最後のページは正確な数。
     */
    @Test
    @DisplayName("🔴 필터 검색은 끝까지 세지 않는다 — 더 있으면 받은 수 + 1, 마지막 쪽은 정확한 수")
    void filterSearchDoesNotCountTheWholeCategory() {
        SearchResultDto second = search(BIG, "5", 2);
        assertThat(second.getProduct().getContent()).hasSize(10);
        assertThat(second.getTotalProducts()).as("2쪽까지 20개 + 1").isEqualTo(21);
        assertThat(second.getProduct().getTotalElements()).isEqualTo(21);

        int last = PRODUCTS / 10;
        SearchResultDto end = search(BIG, "5", last);
        assertThat(end.getProduct().getContent()).hasSize(10);
        assertThat(end.getTotalProducts()).as("마지막 쪽 — 정확히").isEqualTo(PRODUCTS);

        SearchResultDto beyond = search(BIG, "5", last + 1);
        assertThat(beyond.getProduct().getContent()).isEmpty();
        assertThat(beyond.getTotalProducts()).isEqualTo(PRODUCTS);

        // 필터가 없어도 같다 — 🐛 2026-10-25 운영: 하위 카테고리만 고른 검색의 개수가 200만 상품을 훑어 늘 503(목록은 16ms).
        //    개수는 조건마다 계획이 달라 안전한 조건을 미리 알 수 없어 어떤 검색도 세지 않는다.
        // [JA] フィルタがなくても同じ — 🐛 2026-10-25 本番: サブカテゴリだけを選んだ検索の件数が 200 万商品を走査して常に 503(一覧は 16ms)。
        //      件数は条件ごとに実行計画が異なり安全な条件を事前に知ることができないので、どの検索も数えない。
        Params plain = new Params();
        plain.setCategory(String.valueOf(BIG));
        plain.setPage(1);
        plain.setPageSize(10);
        plain.setIncludeFilters(false);
        assertThat(searchService.searchProducts(plain, SearchEngine.POSTGRES).getTotalProducts()).as("1쪽 10개 + 1").isEqualTo(11);
        plain.setPage(last);
        assertThat(searchService.searchProducts(plain, SearchEngine.POSTGRES).getTotalProducts()).as("마지막 쪽 — 정확히").isEqualTo(PRODUCTS);
    }

    @Test
    @DisplayName("🔴 가격은 화면의 할인가 — 상시 할인 · 기획전(상품 · 카테고리 지정)은 높은 쪽")
    void priceIsTheShownPrice() {
        assertThat(ids(search(SMALL, null, "80", null, null))).as("70 · 50 — 정가 85 는 빠진다(예전 버그: 정가로 걸렀다)")
                .containsExactly(P_SKU30, P_EVENT50);
        assertThat(ids(search(SMALL, "75", null, null, null))).as("85 — 상시 30% 의 70 · 기획전 50% 의 50 은 빠진다").containsExactly(P_PLAIN);
        assertThat(ids(search(SMALL, null, "60", null, null))).as("상품 기획전 50% 가 상시 10% 보다 크다").containsExactly(P_EVENT50);

        assertThat(ids(search(SALE, null, "60", null, null))).as("상품 40% 와 카테고리 20% 가 겹치면 40% → 60").containsExactly(P_BOTH);
        assertThat(ids(search(SALE, "61", "80", null, null))).as("카테고리 20% → 80").containsExactly(P_CATEGORY);
        assertThat(ids(search(SALE, "60", "60", null, null))).as("경계는 포함").containsExactly(P_BOTH);
        assertThat(search(SALE, "81", null, null, null).getTotalProducts()).as("정가 100 이어도 할인가로 — 0건").isZero();
    }

    private java.util.List<Object> range(long id) {
        return jdbc.queryForObject("select min_price, max_price from product.product where product_id = ?",
                (rs, i) -> java.util.Arrays.asList(rs.getBigDecimal(1), rs.getBigDecimal(2)), id);
    }

    @Test
    @DisplayName("🔴 V34 트리거 — 사이즈 · SKU 할인이 바뀌면 그 상품의 화면 가격 범위(기획전 빼고)를 다시 셈한다, 세션에서 끄면(product.price_range_trigger) 건너뛴다")
    void priceRangeTriggerFillsColumns() {
        assertThat(range(P_SKU30)).as("100 · 상시 30%").containsExactly(new BigDecimal("70.00"), new BigDecimal("70.00"));
        assertThat(range(P_EVENT50)).as("기획전 50% 는 칸에 없다 — 상시 10% 만").containsExactly(new BigDecimal("90.00"), new BigDecimal("90.00"));
        assertThat(range(P_GAP)).containsExactly(new BigDecimal("100.00"), new BigDecimal("300.00"));
        assertThat(range(FIRST_ID + 1)).containsExactly(new BigDecimal("10.00"), new BigDecimal("10.00"));

        java.util.List<Object> skipped = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<java.util.List<Object>>) c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("update product.product_sku set discount = 50 where skuproduct_id = " + P_GAP);
                java.util.List<Object> changed = new java.util.ArrayList<>();
                try (var rs = st.executeQuery("select min_price, max_price from product.product where product_id = " + P_GAP)) {
                    rs.next();
                    changed.add(rs.getBigDecimal(1));
                    changed.add(rs.getBigDecimal(2));
                }
                st.execute("select set_config('product.price_range_trigger', 'off', true)");
                st.execute("insert into product.product_size (skuproduct_id, size, price, quantity, version) values (" + P_GAP + ", 'XL', 1, 5, 0)");
                try (var rs = st.executeQuery("select min_price from product.product where product_id = " + P_GAP)) {
                    rs.next();
                    changed.add(rs.getBigDecimal(1));
                }
                return changed;
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        });
        assertThat(skipped).as("할인 50% → 50 · 150, 트리거를 끈 세션의 1.00 사이즈는 셈하지 않음")
                .containsExactly(new BigDecimal("50.00"), new BigDecimal("150.00"), new BigDecimal("50.00"));
    }

    /**
     * v2c(docs/111): 가격 범위 칸으로 먼저 좁혀도 결과는 같아야 한다 — 기획전으로 칸보다 싸게 보이는 상품이 상한 검색에서 빠지지 않고,
     * 사이즈 100 · 300 상품이 200 띠에 나오지 않는다(좁히기 뒤 EXISTS 가 확정).
     * [JA] 価格範囲の列で先に絞っても結果は同じ — 企画展で列より安い商品が上限検索から漏れず、100 · 300 の商品が 200 帯に出ない。
     */
    @Test
    @DisplayName("🔴 가격 범위 칸을 켜도(catalog.search.price-range) 결과가 같다 — 기획전 상품 · 카테고리는 상한에서 빠지지 않고, 100 · 300 상품은 200 띠에 0건")
    void priceRangeKeepsTheSameResults() {
        SearchService target = org.springframework.test.util.AopTestUtils.getTargetObject(searchService);
        assertThat(search(GAP, "150", "250", null, null).getTotalProducts()).as("꺼져 있어도 0건(EXISTS)").isZero();
        target.priceRange = true;
        redisCacheManager.getCache("search_cache").clear();
        try {
            priceIsTheShownPrice();
            assertThat(search(GAP, "150", "250", null, null).getTotalProducts()).as("범위로는 걸리지만 맞는 사이즈가 없다 — 0건").isZero();
            assertThat(ids(search(GAP, "300", "300", null, null))).containsExactly(P_GAP);
            assertThat(ids(search(GAP, "90", "110", null, null))).containsExactly(P_GAP);
            assertThat(search(BIG, "5", "20", null, null).getProduct().getContent()).hasSize(10);
            assertThat(search(BIG, "11", null, null, null).getTotalProducts()).isZero();
        } finally {
            target.priceRange = false;
            redisCacheManager.getCache("search_cache").clear();
        }
    }

    @Test
    @DisplayName("🔴 색상 · 사이즈는 앞부분 일치 · 글자 그대로 — M 이 XL 을, .* 가 아무거나를 고르지 않는다")
    void colorAndSizeArePrefixLiterals() {
        assertThat(ids(search(SMALL, null, null, "^navy", null))).containsExactly(P_SKU30);
        assertThat(ids(search(SMALL, null, null, null, "^M"))).containsExactly(P_SKU30, P_EVENT50);
        assertThat(ids(search(SMALL, null, null, null, "^L|^XL"))).as("L 은 XL 을 고르지 않는다 — XL 만").containsExactly(P_PLAIN);
        assertThat(ids(search(SALE, null, null, null, "^l"))).containsExactly(P_BOTH, P_CATEGORY);
        assertThat(search(SMALL, null, null, "^.*", null).getTotalProducts()).isZero();
        assertThat(ids(search(SMALL, null, "60", "^Red", "^M"))).as("가격 · 색상 · 사이즈가 같은 SKU 줄에서").containsExactly(P_EVENT50);
    }
}
