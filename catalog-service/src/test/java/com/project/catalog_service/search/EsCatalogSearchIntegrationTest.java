package com.project.catalog_service.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.catalog_service.service.SearchEngine;
import com.project.catalog_service.service.SearchService;
import com.project.common.dto.ProductDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * ES 검색 경로 전체(docs/112) — 실제 ES 9.5.8 + PostgreSQL 16(Flyway V33 까지) + Redis.
 *
 * <ul>
 *   <li>재색인(세대 + 별칭) → 검색 가능</li>
 *   <li>🔴 <b>결과 동등성</b> — 무작위 조건 200개에서 ES 경로와 PostgreSQL 경로(필터 키 켬)의 결과 상품 집합 · 순서가 같다(검색어 없는 조건 —
 *       검색어는 관련도 · 형태소라 일부러 다르다)</li>
 *   <li>대기열 → 릴레이 → 문서(바뀐 색상 · 삭제), 늦게 읽은 쪽이 이긴다(외부 버전)</li>
 *   <li>재색인 중에는 쓰기 별칭이 두 세대, 끝나면 새 세대만 · 옛 세대 하나만 남는다</li>
 *   <li>읽기 별칭이 없으면 ES 경로는 null(부르는 쪽이 PostgreSQL)</li>
 * </ul>
 * 분석기는 같은 이름의 standard({@code es-settings-test.json}) — nori · kuromoji 품질은 실습에서 본다.
 *
 * <p>[JA] ES 検索経路の全体 — 再索引 → 検索、ランダムな条件 200 個で ES と PostgreSQL の結果が同じ、キュー → リレー、外部バージョン、
 *      世代の切り替え、読みエイリアスがなければ null。
 */
@Tag("containers")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(properties = {
        "search.engine=es",
        "catalog.search.filter-keys=true",
        "catalog.search.es.settings-path=/es/es-settings-test.json",
        "catalog.search.index.relay-initial-delay-ms=3600000",
        "catalog.search.es.read-timeout-ms=5000",
        // 기동 때 검색 데우기를 실제 컨텍스트에서 — 프록시 · 격벽 · 시간 상한 트랜잭션을 지나 뜨는가(빈 DB 라 결과는 0, Eureka 없음)
        // [JA] 起動時の検索ウォームアップを実際のコンテキストで — プロキシ · 隔壁 · 時間上限トランザクションを通って立ち上がるか(空の DB なので結果は 0、Eureka なし)
        "catalog.search.warmup.enabled=true", "catalog.search.warmup.budget=20s" })
@DisplayName("ES 검색 경로 — 재색인 · PostgreSQL 과 같은 결과 · 대기열 · 세대 (Testcontainers)")
class EsCatalogSearchIntegrationTest {

    static ElasticsearchContainer elasticsearch = new ElasticsearchContainer(EsTestImage.image())
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("productdb").withUsername("product").withPassword("testpw");

    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw");

    // 인스턴스 하나(PER_CLASS)로 @BeforeAll 이 스프링 빈을 쓰므로 컨테이너는 클래스를 읽을 때 띄운다(@Container 는 컨텍스트보다 늦다).
    // [JA] インスタンス一つ(PER_CLASS)で @BeforeAll が Spring Bean を使うので、コンテナはクラス読み込み時に起動する(@Container はコンテキストより遅い)。
    static {
        elasticsearch.start();
        postgres.start();
        redis.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.elasticsearch.uris", () -> "http://" + elasticsearch.getHttpHostAddress());
        registry.add("catalog.search.es-server-major", EsTestImage::serverMajor);
        registry.add("spring.elasticsearch.username", () -> "");
        registry.add("spring.elasticsearch.password", () -> "");
        registry.add("spring.elasticsearch.ssl.bundle", () -> "");
        for (String ds : new String[] { "spring.datasource", "spring.datasource-data", "spring.datasource-meta" }) {
            registry.add(ds + ".url", postgres::getJdbcUrl);
            registry.add(ds + ".username", postgres::getUsername);
            registry.add(ds + ".password", postgres::getPassword);
        }
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);
        registry.add("eureka.client.enabled", () -> false);
        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
        for (String k : new String[] { "LOCAL_ELASTICSEARCH_USERNAME", "LOCAL_ELASTICSEARCH_PASSWORD", "LOCAL_CACERT_PATH", "LOCAL_CRT_PATH",
                "LOCAL_KEY_PATH", "LOCAL_KEY_STORE_PATH", "LOCAL_TRUST_STORE_PATH", "LOCAL_KEY_STORE_PASSWORD", "LOCAL_KEY_PASSWORD" }) {
            registry.add(k, () -> "");
        }
        registry.add("AMAZON_ACCESS_KEY", () -> "dummy");
        registry.add("AMAZON_SECRET_KEY", () -> "dummy");
        registry.add("AMAZON_BUCKET_NAME", () -> "dummy");
        registry.add("AMAZON_REGION", () -> "ap-northeast-2");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired SearchIndexRebuilder rebuilder;
    @Autowired ProductSearchIndex index;
    @Autowired SearchIndexRelay relay;
    @Autowired SearchIndexQueue queue;
    @Autowired SearchService searchService;
    @Autowired EsCatalogSearch esSearch;
    @Autowired PlatformTransactionManager transactionManager;

    static final long FIRST = 8_800_000L;
    static final int N = 400;
    static final String[] COLORS = { "Red", "#940800", "#1D4ED8", "Ivory" };
    /** 마지막 둘은 이 자료에 없는 계열 — 조건이 사라지지 않고 0건이어야 한다. [JA] 最後の二つはこの資料にない系統 — 条件が消えず 0 件であること。 */
    static final String[] FAMILIES = { "Red", "blue", "Red|Blue", "Purple", "Mauve" };
    static final String[] SIZES = { "S", "M", "L", "XL" };
    static final String[] BRANDS = { "Acme", "Bolt", "Cove", "Dune", "Echo" };
    static final String[] GENDERS = { "Men", "Women", "Unisex" };
    static final String[] STYLES = { "Casual", "Formal" };

    static class Params extends SearchParamsRequest {
        Params() {
            super();
            setPage(1);
            setPageSize(100);
            setIncludeFilters(false);
        }
    }

    @BeforeAll
    void seed() {
        jdbc.update("insert into product.category (category_id, category_name, slug) values (8801, 'Apparel', 'apparel'), (8802, 'Gear', 'gear')");
        jdbc.update("insert into product.subcategory (subcategory_id, category_id, subcategory_name, slug, version) values"
                + " (8811, 8801, 'Tops', 'tops', 0), (8812, 8801, 'Bottoms', 'bottoms', 0), (8821, 8802, 'Bags', 'bags', 0)");
        for (int c = 0; c < COLORS.length; c++) {
            jdbc.update("insert into product.product_color (color_id, color, version) values (?, ?, 0)", 8830 + c, COLORS[c]);
        }
        Random r = new Random(20261204);
        long sku = FIRST;
        for (int i = 1; i <= N; i++) {
            long id = FIRST + i;
            long cat = r.nextInt(4) == 0 ? 8802 : 8801;
            String shipping = r.nextInt(3) == 0 ? "0" : r.nextInt(3) == 0 ? null : "5";
            jdbc.update("insert into product.product (product_id, category_id, name, slug, brand, status, rating, shipping, version)"
                    + " values (?, ?, ?, ?, ?, 'ACTIVE', ?, " + (shipping == null ? "null" : shipping) + ", 0)",
                    id, cat, "item " + i, "es-it-" + i, BRANDS[r.nextInt(BRANDS.length)], (float) r.nextInt(6));
            long sub = cat == 8802 ? 8821 : (r.nextBoolean() ? 8811 : 8812);
            jdbc.update("insert into product.product_subcategory (product_id, subcategory_id, version) values (?, ?, 0)", id, sub);
            int skus = 1 + r.nextInt(3);
            for (int k = 0; k < skus; k++) {
                sku++;
                jdbc.update("insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) values (?, ?, ?, ?, 0, 0)",
                        sku, id, 8830 + r.nextInt(COLORS.length), r.nextInt(4) == 0 ? 30 : 0);
                int sizes = r.nextInt(3); // 0 이면 사이즈 줄 없음(색상만)
                // [JA] 0 ならサイズ行なし(色だけ)
                for (int z = 0; z < sizes; z++) {
                    jdbc.update("insert into product.product_size (skuproduct_id, size, price, quantity, version) values (?, ?, ?, 5, 0)",
                            sku, SIZES[r.nextInt(SIZES.length)], new BigDecimal(10 + r.nextInt(190)));
                }
            }
            if (r.nextInt(4) != 0) {
                jdbc.update("insert into product.product_details (product_id, name, value, version) values (?, 'Gender', ?, 0)",
                        id, GENDERS[r.nextInt(GENDERS.length)]);
            }
            if (r.nextBoolean()) {
                jdbc.update("insert into product.product_details (product_id, name, value, version) values (?, 'Style', ?, 0)",
                        id, STYLES[r.nextInt(STYLES.length)]);
            }
            jdbc.update("insert into product.product_details (product_id, name, value, version) values (?, 'Feature', 'made for men', 0)", id);
        }
    }

    /** ES 경로의 결과 전부 — 한 번에(결과 창 안). */
    // [JA] ES 経路の結果すべて — 一度に(結果ウィンドウ内)。
    private List<Long> esPage(SearchParamsRequest p) {
        return esSearch.page(p, 0, 5_000).ids();
    }

    /** PostgreSQL 경로의 결과 전부 — 쪽을 끝까지. */
    // [JA] PostgreSQL 経路の結果すべて — ページを最後まで。
    private List<Long> pgIds(Params p) {
        List<Long> out = new ArrayList<>();
        for (int page = 1; page < 50; page++) {
            p.setPage(page);
            SearchResultDto r = searchService.searchProducts(p, SearchEngine.POSTGRES);
            for (ProductDto d : r.getProduct().getContent()) {
                out.add(Long.valueOf(d.getId()));
            }
            if (r.getProduct().getContent().size() < p.getPageSize()) {
                break;
            }
        }
        return out;
    }

    @Test
    @Order(1)
    @DisplayName("🔴 읽기 별칭이 없으면 ES 경로는 null(부르는 쪽이 PostgreSQL) — 색인 전에 비율을 올려도 손님은 결과를 받는다")
    void noIndexMeansFallback() {
        Params p = new Params();
        p.setCategory("8801");
        assertThat(searchService.searchViaEs(p)).isNull();
    }

    @Test
    @Order(2)
    @DisplayName("재색인 — 원본 수만큼 · 읽기 · 쓰기 별칭이 새 세대")
    void rebuildPublishes() throws Exception {
        SearchIndexRebuilder.Result r = rebuilder.rebuild();
        assertThat(r.written()).isEqualTo(r.sourceCount()).isGreaterThanOrEqualTo(N);
        assertThat(index.readTargets()).containsExactly(r.generation());
        assertThat(index.writeTargets()).containsExactly(r.generation());
        assertThat(index.count(r.generation())).isEqualTo(r.sourceCount());
    }

    @Test
    @Order(3)
    @DisplayName("🔴 무작위 조건 200개 — ES 경로와 PostgreSQL 경로(필터 키)의 결과가 같다(상품 · 순서)")
    void sameResultsAsPostgres() {
        Random r = new Random(7);
        int nonEmpty = 0;
        for (int i = 0; i < 200; i++) {
            Params p = randomParams(r);
            List<Long> pg = pgIds(p);
            List<Long> es = esPage(p);
            assertThat(es).as("조건 %s", describe(p)).isEqualTo(pg);
            if (!pg.isEmpty()) {
                nonEmpty++;
            }
        }
        assertThat(nonEmpty).as("비지 않은 결과가 충분해야 비교가 뜻이 있다").isGreaterThan(80);
    }

    private static Params randomParams(Random r) {
        Params p = new Params();
        if (r.nextInt(3) != 0) {
            p.setCategory(r.nextInt(4) == 0 ? "8802" : "8801");
        }
        if (r.nextInt(4) == 0) {
            p.setSubCategory(r.nextBoolean() ? "8811" : "8812");
        }
        if (r.nextInt(3) == 0) {
            p.setColor(pick(r, COLORS, 1 + r.nextInt(2)));
        }
        if (r.nextInt(6) == 0) {
            p.setColorFamily(FAMILIES[r.nextInt(FAMILIES.length)]);
        }
        if (r.nextInt(3) == 0) {
            p.setSize(pick(r, SIZES, 1 + r.nextInt(2)));
        }
        if (r.nextInt(4) == 0) {
            p.setLowPrice(new BigDecimal(20 + r.nextInt(80)));
        }
        if (r.nextInt(4) == 0) {
            p.setHighPrice(new BigDecimal(60 + r.nextInt(140)));
        }
        if (r.nextInt(4) == 0) {
            p.setBrand(pick(r, BRANDS, 1 + r.nextInt(2)));
        }
        if (r.nextInt(4) == 0) {
            p.setGender(pick(r, GENDERS, 1));
        }
        if (r.nextInt(5) == 0) {
            p.setStyle(pick(r, STYLES, 1));
        }
        if (r.nextInt(5) == 0) {
            p.setRating(1 + r.nextInt(4));
        }
        if (r.nextInt(6) == 0) {
            p.setShipping(BigDecimal.ZERO);
        }
        return p;
    }

    private static String pick(Random r, String[] values, int n) {
        Set<String> chosen = new LinkedHashSet<>();
        while (chosen.size() < n) {
            chosen.add("^" + values[r.nextInt(values.length)]);
        }
        return String.join("|", chosen);
    }

    private static String describe(Params p) {
        return Map.of("c", String.valueOf(p.getCategory()), "sc", String.valueOf(p.getSubCategory()), "co", p.getColor() + "/" + p.getColorFamily(),
                "sz", String.valueOf(p.getSize()), "lp", String.valueOf(p.getLowPrice()), "hp", String.valueOf(p.getHighPrice()),
                "b", String.valueOf(p.getBrand()), "g", String.valueOf(p.getGender()) + "/" + p.getStyle(),
                "r", p.getRating() + "/" + p.getShipping()).toString();
    }

    @Test
    @Order(3)
    @DisplayName("🔴 색 계열 — hex 로 저장된 색을 이름으로 찾는다(두 경로 같음), 없는 계열은 전체가 아니라 0건")
    void colorFamily() {
        Params red = new Params();
        red.setColorFamily("Red");
        List<Long> expected = jdbc.queryForList("select distinct p.product_id from product.product_sku s join product.product p using (product_id)"
                + " where s.color_id in (8830, 8831) order by 1", Long.class);
        assertThat(expected).hasSizeBetween(1, N - 1);
        // 손님이 지나는 입구로 — 펼치기가 이 안에서 일어난다(esPage 는 질의만 부른다)
        // [JA] 客が通る入口で — 広げる処理はこの中で起きる(esPage はクエリだけを呼ぶ)。
        assertThat(searchService.searchViaEs(red).getProduct().getContent()).hasSize(Math.min(100, expected.size()))
                .allSatisfy(d -> assertThat(expected).contains(Long.valueOf(d.getId())));
        assertThat(pgIds(red)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(esPage(red)).containsExactlyInAnyOrderElementsOf(expected);

        for (String none : new String[] { "Purple", "Mauve" }) {
            Params p = new Params();
            p.setColorFamily(none);
            assertThat(searchService.searchViaEs(p).getProduct().getContent()).as(none).isEmpty();
            assertThat(pgIds(p)).as(none).isEmpty();
        }
    }

    @Test
    @Order(3)
    @DisplayName("🔴 해석한 검색 — 이름의 구로 거르고(item 7 은 item 70 이 아니다) 다른 조건과 함께, 원래 검색어가 맞는 것이 앞으로")
    void understoodSearch() {
        Params p = new Params();
        p.setSearch("없는말 8");
        assertThat(searchService.searchViaEs(p).getProduct().getContent()).isEmpty();

        List<Long> found = searchService.searchViaEs(p.understoodAs(List.of("item 7", "item 8", "item 9"), null, null, null, null))
                .getProduct().getContent().stream().map(d -> Long.valueOf(d.getId())).toList();
        assertThat(found).containsExactly(FIRST + 8, FIRST + 9, FIRST + 7);

        assertThat(searchService.searchViaEs(p.understoodAs(List.of("item 7"), "Purple", null, null, null)).getProduct().getContent())
                .as("해석한 색이 카탈로그에 없으면 0건").isEmpty();
    }

    @Test
    @Order(4)
    @DisplayName("🔴 Men 은 Women · 'made for men' 에 맞지 않는다 · 뜻 없는 검색어는 0건 · 이름 검색어는 모든 낱말(AND)")
    void exactDetailsAndTerms() {
        Params men = new Params();
        men.setGender("^Men");
        List<Long> ids = esPage(men);
        Integer menCount = jdbc.queryForObject("select count(distinct product_id) from product.product_details"
                + " where name = 'Gender' and value = 'Men' and product_id > ?", Integer.class, FIRST);
        assertThat(ids).hasSize(menCount);

        Params nonsense = new Params();
        nonsense.setSearch("fっdっfcdsw");
        assertThat(esPage(nonsense)).isEmpty();

        Params both = new Params();
        both.setSearch("item 7");
        assertThat(esPage(both)).as("item 과 7 이 모두 든 이름 — 'item 7' 하나").containsExactly(FIRST + 7);
    }

    @Test
    @Order(5)
    @DisplayName("🔴 대기열 → 릴레이 — 바뀐 색상이 검색에 보이고, 삭제된 상품은 빠진다(같은 트랜잭션의 한 줄)")
    void relayAppliesQueue() throws Exception {
        long target = FIRST + 11;
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.update("insert into product.product_color (color_id, color, version) values (8899, 'Magenta', 0)");
            jdbc.update("update product.product_sku set color_id = 8899 where product_id = ?", target);
            queue.enqueue(target);
        });
        long deleted = FIRST + 12;
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.update("update product.product set status = 'DELETED' where product_id = ?", deleted);
            queue.enqueue(deleted);
        });
        assertThat(relay.runOnce(index.writeTargets())).isEqualTo(2);
        index.client().indices().refresh(r -> r.index(ProductSearchIndex.READ_ALIAS));

        Params magenta = new Params();
        magenta.setColor("^Magenta");
        assertThat(esPage(magenta)).containsExactly(target);
        Params all = new Params();
        assertThat(esPage(all)).doesNotContain(deleted);
        assertThat(jdbc.queryForObject("select count(*) from product.search_index_queue", Integer.class)).isZero();
    }

    @Test
    @Order(6)
    @DisplayName("🔴 외부 버전 — 먼저 읽은(작은 버전) 문서는 나중 문서를 덮지 않는다(재색인 배치와 릴레이가 겹쳐도)")
    void olderReadNeverOverwrites() throws Exception {
        long target = FIRST + 21;
        String gen = index.readTargets().get(0);
        Map<String, Object> stale = new java.util.HashMap<>(Map.of("pid", target, "name", "stale", "status", "ACTIVE"));
        Map<Long, String> failed = index.bulk(List.of(gen), Map.of(target, stale), Set.of(), 1L);
        assertThat(failed).as("409 는 실패가 아니다 — 이미 더 새 문서").isEmpty();
        index.client().indices().refresh(r -> r.index(gen));
        Params p = new Params();
        p.setSearch("stale");
        assertThat(esPage(p)).isEmpty();
    }

    @Test
    @Order(7)
    @DisplayName("재색인 중 쓰기 별칭은 두 세대 → 끝나면 새 세대만, 옛 세대는 하나만 남는다")
    void generationsRollOver() throws Exception {
        String first = index.readTargets().get(0);
        String second = index.createGeneration(0);
        assertThat(index.writeTargets()).containsExactlyInAnyOrder(first, second);
        index.abandon(second);
        Thread.sleep(1100); // 세대 이름은 초 단위
        // [JA] 世代名は秒単位
        SearchIndexRebuilder.Result two = rebuilder.rebuild();
        assertThat(index.readTargets()).containsExactly(two.generation());
        assertThat(index.writeTargets()).containsExactly(two.generation());
        Thread.sleep(1100);
        SearchIndexRebuilder.Result three = rebuilder.rebuild();
        Set<String> all = index.client().indices().get(g -> g.index(ProductSearchIndex.PREFIX + "*")).indices().keySet();
        assertThat(all).containsExactlyInAnyOrder(two.generation(), three.generation());
    }
}
