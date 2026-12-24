package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.QProduct;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.search.SearchDocumentLoader;
import com.project.common.dto.catalog.request.CartProductInfoRequest;
import com.project.common.dto.stock.StockReservationRequest;
import com.querydsl.jpa.impl.JPAQueryFactory;

/**
 * docs/133 §5-4 — 합성 상품은 <b>실제 DB · 실제 Hibernate</b> 에서 질의로 읽는 모든 곳에서 빠지고, id 로 여는 길만 남는다.
 * 진짜 손님은 합성 상품을, 합성 손님은 진짜 상품을 담지도 · 잡지도 못한다.
 * [JA] docs/133 §5-4 — 合成商品は実際の DB · Hibernate でクエリから外れ、id で開く経路だけが残る。
 *
 * <p>엔티티의 늘 켜진 필터({@code Product.REAL_ONLY_FILTER})가 실제로 걸리는지는 목(mock)으로 볼 수 없다 — 필터를 떼면 이 시험이 운다.
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("docs/133 P1-3 — 합성 상품은 숨고, 합성 손님만 산다")
class SyntheticProductVisibilityTest {

    static final long REAL = 95001L;
    static final long SYNTHETIC = 95002L;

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
    JdbcTemplate jdbc;
    @Autowired
    ProductRepository products;
    @Autowired
    ProductService productService;
    @Autowired
    StockReservationService reservations;
    @Autowired
    JPAQueryFactory queryFactory;
    @Autowired
    SearchDocumentLoader documents;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactionManager;

    @BeforeEach
    void seed() {
        String[] sql = {
            "delete from product.stock_reservation where product_id between 95001 and 95099",
            "delete from product.product_size where skuproduct_id between 95301 and 95399",
            "delete from product.product_sku where product_id between 95001 and 95099",
            "delete from product.product_color where color_id between 95201 and 95299",
            "delete from product.product where product_id between 95001 and 95099",
            "delete from product.category where category_id = 9511",
            "insert into product.category (category_id, category_name, slug) values (9511, 'syn-cat', 'syn-cat')",
            "insert into product.product (product_id, category_id, name, slug, brand, status, rating, version, synthetic) values "
                    + "(95001, 9511, 'syn real', 'syn-real', 'b', 'ACTIVE', 0, 0, false), "
                    + "(95002, 9511, 'syn fake', 'syn-fake', 'b', 'ACTIVE', 0, 0, true)",
            "insert into product.product_color (color_id, color, version) values (95201, '#111111', 0), (95202, '#222222', 0)",
            "insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) "
                    + "values (95301, 95001, 95201, 0, 0, 0), (95302, 95002, 95202, 0, 0, 0)",
            "insert into product.product_size (skuproduct_id, size, price, quantity, version) "
                    + "values (95301, 'M', 10, 2, 0), (95302, 'M', 10, 2, 0)",
        };
        for (String q : sql) {
            jdbc.update(q);
        }
    }

    private static List<Long> ids(List<Product> found) {
        return found.stream().map(Product::getProductId).toList();
    }

    @Test
    @DisplayName("목록 · slug · 여러 id · 개수 · QueryDSL — 질의로 읽는 곳에는 합성 상품이 없다")
    void queriesNeverReturnSyntheticProducts() {
        assertThat(ids(products.findAllByCategory_CategoryNameOrderByProductIdDesc("syn-cat", PageRequest.of(0, 10))))
                .containsExactly(REAL);
        assertThat(ids(products.findAllByCategory_CategoryId(9511L, PageRequest.of(0, 10)).getContent())).containsExactly(REAL);
        assertThat(products.findBySlug("syn-fake")).isEmpty();
        assertThat(products.findBySlug("syn-real")).hasSize(1);
        assertThat(ids(products.findAllById(List.of(REAL, SYNTHETIC)))).containsExactly(REAL);
        assertThat(products.findByName("syn fake")).isEmpty();
        QProduct p = QProduct.product;
        assertThat(queryFactory.select(p.productId).from(p).where(p.category.categoryId.eq(9511L)).fetch()).containsExactly(REAL);
        assertThat(queryFactory.select(p.count()).from(p).where(p.category.categoryId.eq(9511L)).fetchOne()).isEqualTo(1L);
    }

    @Test
    @DisplayName("검색 색인 — 재색인 묶음에 없고, 문서를 읽으면 '없는 상품'(릴레이가 문서를 지운다)")
    void searchIndexSkipsSyntheticProducts() {
        assertThat(documents.nextIds(95000L, 10)).contains(REAL).doesNotContain(SYNTHETIC);
        // 릴레이처럼 트랜잭션 안에서 읽는다(문서가 LAZY 컬렉션을 돈다)
        // [JA] リレーと同じくトランザクションの中で読む(文書が LAZY コレクションをたどる)
        List<Long> loaded = new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .execute(tx -> List.copyOf(documents.load(List.of(REAL, SYNTHETIC)).keySet()));
        assertThat(loaded).containsExactly(REAL);
        long before = documents.liveCount();
        jdbc.update("update product.product set synthetic = false where product_id = ?", SYNTHETIC);
        assertThat(documents.liveCount()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("검색어 제안 후보 — 합성 상품의 이름으로만 맞는 말은 '상품 없음' 이다(제안에 오르지 않는다)")
    void suggestionCandidatesIgnoreSyntheticNames() {
        java.util.function.Predicate<String> matches =
                com.project.catalog_service.searchlog.SearchSuggestionCandidates.productMatcher(jdbc.getDataSource());
        assertThat(matches.test("syn real")).isTrue();
        assertThat(matches.test("syn fake")).isFalse();
    }

    @Test
    @DisplayName("id 로 여는 상세는 합성 상품도 읽는다 — 합성 손님이 살 상품을 열 수 있어야 한다")
    void detailByIdStillOpens() {
        assertThat(products.findById(SYNTHETIC)).isPresent();
        assertThat(productService.getProductById(SYNTHETIC)).isNotNull();
    }

    @Test
    @DisplayName("담기 — 진짜 손님에게는 진짜 상품만, 합성 손님에게는 합성 상품만")
    void cartInfoSplitsByCaller() {
        List<CartProductInfoRequest.Item> items = List.of(
                CartProductInfoRequest.Item.parse(REAL + ":0:0"), CartProductInfoRequest.Item.parse(SYNTHETIC + ":0:0"));

        assertThat(productService.getCartProductsInfo(items, false).keySet()).containsExactly(REAL + ":0:0");
        assertThat(productService.getCartProductsInfo(items).keySet()).containsExactly(REAL + ":0:0");
        assertThat(productService.getCartProductsInfo(items, true).keySet()).containsExactly(SYNTHETIC + ":0:0");

        assertThat(productService.getProductsByIds(List.of(REAL, SYNTHETIC), false)).extracting("id").containsExactly(Long.toString(REAL));
        assertThat(productService.getProductsByIds(List.of(REAL, SYNTHETIC), true)).extracting("id").containsExactly(Long.toString(SYNTHETIC));
    }

    private static StockReservationRequest order(long orderId, long productId, long colorId, boolean synthetic) {
        return StockReservationRequest.builder().orderId(orderId).ttlSeconds(1800).synthetic(synthetic)
                .lines(List.of(StockReservationRequest.Line.builder().productId(productId).colorId(colorId).size("M").qty(1).build()))
                .build();
    }

    @Test
    @DisplayName("예약 — 합성 주문은 진짜 상품을, 진짜 주문은 합성 상품을 잡지 못한다. 맞는 짝만 잡는다")
    void reservationsRequireMatchingMarker() {
        assertThat(reservations.reserve(order(950001, REAL, 95201, true)).isHeld()).as("합성 주문 → 진짜 상품").isFalse();
        assertThat(reservations.reserve(order(950002, SYNTHETIC, 95202, false)).isHeld()).as("진짜 주문 → 합성 상품").isFalse();
        assertThat(jdbc.queryForObject("select count(*) from product.stock_reservation where product_id between 95001 and 95099",
                Long.class)).as("거절은 아무것도 잡지 않는다").isZero();

        assertThat(reservations.reserve(order(950003, SYNTHETIC, 95202, true)).isHeld()).as("합성 주문 → 합성 상품").isTrue();
        assertThat(reservations.reserve(order(950004, REAL, 95201, false)).isHeld()).as("진짜 주문 → 진짜 상품").isTrue();
    }

    @Test
    @DisplayName("재고 채우기는 합성 상품의 수량만 바꾼다 · 범위 밖 수량은 거절")
    void restockTouchesOnlySyntheticProducts() {
        assertThat(productService.restockSynthetic(100)).isGreaterThanOrEqualTo(1);

        assertThat(jdbc.queryForObject("select quantity from product.product_size where skuproduct_id = 95302", Integer.class)).isEqualTo(100);
        assertThat(jdbc.queryForObject("select quantity from product.product_size where skuproduct_id = 95301", Integer.class))
                .as("진짜 상품의 재고는 그대로").isEqualTo(2);
        assertThat(productService.restockSynthetic(100)).as("같은 값이면 바꿀 행이 없다").isZero();
        assertThatThrownBy(() -> productService.restockSynthetic(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> productService.restockSynthetic(1001)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("표지 달기 — 단 상품은 목록에서 빠지고, 떼면 돌아온다. 팔린 적이 있는 상품에는 달 수 없다")
    void markingHidesAndUnmarkingRestores() {
        productService.markSynthetic(REAL, true);
        assertThat(products.findBySlug("syn-real")).isEmpty();
        productService.markSynthetic(REAL, false);
        assertThat(products.findBySlug("syn-real")).hasSize(1);

        jdbc.update("update product.product_sku set sold = 3 where skuproduct_id = 95301");
        assertThatThrownBy(() -> productService.markSynthetic(REAL, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("select synthetic from product.product where product_id = ?", Boolean.class, REAL)).isFalse();
    }

    @Test
    @DisplayName("V36 — 열은 NOT NULL DEFAULT false 라 열을 모르는 INSERT(옛 이미지)도 진짜 상품으로 들어간다")
    void columnDefaultsToReal() {
        jdbc.update("insert into product.product (product_id, category_id, name, slug, status, rating, version) "
                + "values (95003, 9511, 'syn old', 'syn-old', 'ACTIVE', 0, 0)");
        Map<String, Object> row = jdbc.queryForMap("select synthetic from product.product where product_id = 95003");
        assertThat(row.get("synthetic")).isEqualTo(false);
    }
}
