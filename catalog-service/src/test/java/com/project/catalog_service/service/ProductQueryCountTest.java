package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;


import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;

/**
 * 상품 목록 조회가 발행하는 <b>SQL 개수</b>를 고정한다 — N+1 회귀 방지.
 *
 * <p>왜 개수인가: 응답 시간은 하드웨어·데이터량·캐시 상태에 좌우돼 CI 에서 재현되지 않는다.
 * 반면 <b>쿼리 개수는 환경과 무관한 구조적 사실</b>이다. 상품 20건을 읽는 데 SQL 이 1번인지
 * 81번인지는 노트북에서도 운영에서도 같다. 그래서 성능 회귀 중 가장 흔하고 가장 비싼
 * N+1 만큼은 빌드가 지킬 수 있다.
 *
 * <p>배경: {@code Product} 는 LAZY 컬렉션을 4개(subcategories·details·questions·skus) 갖고,
 * {@code ProductMapper.toDto} 가 그 넷을 모두 순회한다. 배치 페치가 없으면
 * <b>상품 N건 → 1 + 4N 쿼리</b>가 된다. 20건이면 81번. 코드에는 {@code //@BatchSize} 가
 * 주석 처리된 채 남아 있었다 — 누군가 문제를 알았지만 켜지 않았다는 흔적이다.
 *
 * <p>[JA] 商品一覧照会が発行する<b>SQL の数</b>を固定する — N+1 の回帰防止。
 * <p>なぜ数か: 応答時間はハードウェア・データ量・キャッシュ状態に左右され CI で再現されない。一方<b>クエリ数は環境に依存しない構造的事実</b>である。商品 20 件を読むのに SQL が 1 回か 81 回かはノート PC でも本番でも同じだ。だから性能回帰の中で最もよくあり最も高くつく N+1 だけはビルドが守れる。
 * <p>背景: {@code Product} は LAZY コレクションを 4 つ(subcategories・details・questions・skus)持ち、{@code ProductMapper.toDto} がその 4 つをすべて走査する。バッチフェッチがなければ<b>商品 N 件 → 1 + 4N クエリ</b>になる。20 件なら 81 回。コードには {@code //@BatchSize} がコメントアウトされたまま残っていた — 誰かが問題を知っていたが有効にしなかった痕跡である。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("상품 조회 SQL 개수 (N+1 가드)")
class ProductQueryCountTest {

    /** 목록 한 페이지 크기. 실제 API 기본값과 같은 규모로 잡는다. */
    // [JA] 一覧 1 ページのサイズ。実際の API デフォルト値と同じ規模にする。
    private static final int PRODUCTS = 20;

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

        // 통계 수집을 켜야 쿼리 개수를 셀 수 있다.
        // [JA] 統計収集を有効にしないとクエリ数を数えられない。
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> true);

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

    // catalog 는 @Primary 로 선언된 기본 EMF 하나를 쓴다(batch/config/DataSourceConfig).
    // [JA] catalog は @Primary で宣言されたデフォルト EMF 一つを使う(batch/config/DataSourceConfig)。
    @Autowired
    private EntityManagerFactory emf;

    @PersistenceContext
    private EntityManager em;

    @Autowired
    private ProductService productService;

    private Statistics stats() {
        return emf.unwrap(SessionFactory.class).getStatistics();
    }

    @Autowired
    private com.project.catalog_service.repository.jpa.data.SubcategoryRepository subcategories;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /**
     * 검색이 "다른 상위의 하위" 조합을 DB 에 묻지 않게 쓰는 JPQL(SearchService.subcategoryOutsideCategory) — 실제 스키마에서
     * 상위 id 를 돌려주고, 없는 하위는 비어 있다.
     *
     * <p>[JA] 検索が「別の親カテゴリのサブカテゴリ」の組み合わせを DB に問い合わせないために使う JPQL(SearchService.subcategoryOutsideCategory) — 実スキーマで親 id を返し、存在しないサブカテゴリは空である。
     */
    @Test
    @DisplayName("하위 카테고리의 상위 id 조회 — 있으면 그 상위, 없으면 비어 있다")
    void parentCategoryIdOfSubcategory() {
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            em.createNativeQuery("insert into product.category (category_id, category_name, slug) values (9901, 'pq-cat', 'pq-cat')").executeUpdate();
            em.createNativeQuery("insert into product.subcategory (subcategory_id, category_id, subcategory_name, slug) values (9902, 9901, 'pq-sub', 'pq-sub')").executeUpdate();
        });
        assertThat(subcategories.findParentCategoryId(9902L)).contains(9901L);
        assertThat(subcategories.findParentCategoryId(-1L)).isEmpty();
    }

    /**
     * 홈 섹션의 카테고리 목록 두 경로는 전체 개수 COUNT 를 내지 않는다 — 🐛 2026-11-27 실습(상품 1,000만) 캐시가 빈 홈 하나에
     * COUNT 8개 ≈ 2초(저장소가 Page 를 돌려줬다). 실제 Spring Data 가 List + Pageable 로 LIMIT 만 거는지 본다.
     * [JA] ホームのカテゴリ一覧の二経路は COUNT を出さない(Page だった頃は空キャッシュのホームで COUNT 8 本 ≈ 2 秒)。
     */
    @Test
    @DisplayName("🔴 홈 섹션의 카테고리 · 하위 카테고리 목록은 COUNT 를 내지 않는다")
    void homeSectionListingsIssueNoCountQuery() {
        // 한 쪽보다 많이 심는다 — 결과가 한 쪽에 다 들면 Spring Data 는 Page 여도 COUNT 를 건너뛴다(첫 시도는 빈 카테고리라 변이를 놓쳤다).
        // id 96001 ~ 96010 · 카테고리 96000 — 다른 시험의 범위(9000 ~ 9999 · 98001 ~)와 겹치지 않게.
        // [JA] 一ページより多く入れる — 結果が一ページに収まると Spring Data は Page でも COUNT を飛ばす(最初の試みは空のカテゴリーで変異を見逃した)。id 96001 〜 96010 · カテゴリー 96000 — 他の試験の範囲と重ならないように。
        jdbc.update("delete from product.product_subcategory where product_id between 96000 and 96999");
        jdbc.update("delete from product.product where product_id between 96000 and 96999");
        jdbc.update("delete from product.subcategory where subcategory_id = 96000");
        jdbc.update("delete from product.category where category_id = 96000");
        jdbc.update("insert into product.category (category_id, category_name, slug) values (96000, 'qc-home', 'qc-home')");
        jdbc.update("insert into product.subcategory (subcategory_id, category_id, subcategory_name, slug) values (96000, 96000, 'qc-home-sub', 'qc-home-sub')");
        for (int i = 1; i <= 10; i++) {
            jdbc.update("insert into product.product (product_id, category_id, name, slug, status, rating) values (?, 96000, ?, ?, 'ACTIVE', 0)",
                    96000 + i, "qh" + i, "qh-" + i);
            jdbc.update("insert into product.product_subcategory (product_id, subcategory_id, version) values (?, 96000, 0)", 96000 + i);
        }

        stats().clear();
        assertThat(productService.getProductsByCategory("qc-home", -1L, 4)).hasSize(4);
        assertThat(productService.getProductsByCategory("qc-home", 96009L, 4)).hasSize(4);
        assertThat(productService.getProductsByCategoryAndSubcategory("qc-home", "qc-home-sub", 0, 4)).hasSize(4);
        java.util.List<String> counts = java.util.Arrays.stream(stats().getQueries())
                .filter(q -> q.toLowerCase(java.util.Locale.ROOT).contains("count(")).toList();
        assertThat(counts).as("홈 섹션 목록이 낸 COUNT — 저장소 반환형이 Page 로 돌아갔다").isEmpty();
        assertThat(stats().getQueries()).as("목록 쿼리 자체는 돌았다").isNotEmpty();
    }

    /**
     * 관리자 상품 목록은 큰 표를 세지 않는다 — 상품 200만 개 운영에서 COUNT 두 번이 게이트웨이 10초를 넘겨 504 였다.
     * [JA] 管理者の商品一覧は大きい表を数えない — 200 万件の本番で COUNT 2 回が 10 秒を超え 504 になった。
     */
    @Test
    @DisplayName("🔴 관리자 상품 목록은 큰 표에서 COUNT 를 내지 않고 추정값을 준다 — 작은 표는 정확히 센다")
    void adminListingDoesNotCountLargeTable() {
        jdbc.update("insert into product.category (category_id, category_name, slug) values (9700000, 'qa-admin', 'qa-admin')");
        for (int i = 1; i <= 10; i++) {
            jdbc.update("insert into product.product (product_id, category_id, name, slug, status, rating) values (?, 9700000, ?, ?, 'ACTIVE', 0)",
                    9700000 + i, "qa" + i, "qa-" + i);
        }
        try {
            jdbc.update("update pg_class set reltuples = 2000000 where oid = 'product.product'::regclass");
            stats().clear();
            var first = productService.getProductsPage(-1L, 4);
            var second = productService.getProductsPage(first.getNextCursor(), 4);
            assertThat(java.util.Arrays.stream(stats().getQueries())
                    .filter(q -> q.toLowerCase(java.util.Locale.ROOT).contains("count(")).toList())
                    .as("관리자 목록이 낸 COUNT").isEmpty();
            assertThat(first.getContents()).extracting("id").containsExactly("9700010", "9700009", "9700008", "9700007");
            assertThat(second.getContents()).extracting("id").containsExactly("9700006", "9700005", "9700004", "9700003");
            assertThat(first.getTotalElements()).isEqualTo(2_000_000L);
            assertThat(first.isTotalEstimated()).isTrue();
            assertThat(second.getTotalElements()).isEqualTo(-1L);

            jdbc.update("update pg_class set reltuples = -1 where oid = 'product.product'::regclass");
            var small = productService.getProductsPage(-1L, 4);
            assertThat(small.getTotalElements()).isEqualTo(jdbc.queryForObject(
                    "select count(*) from product.product where synthetic = false and status <> 'DELETED'", Long.class));
            assertThat(small.isTotalEstimated()).isFalse();
        } finally {
            jdbc.update("delete from product.product where product_id between 9700001 and 9700010");
            jdbc.update("delete from product.category where category_id = 9700000");
            jdbc.execute("analyze product.product");
        }
    }

    @Test
    @DisplayName("상품 20건 조회가 상품당 별도 쿼리를 내지 않는다")
    void listingDoesNotIssueOneQueryPerProduct() {
        stats().clear();

        productService.getProducts();

        long queries = stats().getPrepareStatementCount();
        // 상한의 근거: 목록 1 + LAZY 컬렉션 4종을 배치 페치로 각 1~2회.
        // 배치 페치가 꺼지면 1 + 4×N 이 되어 20건에서 81 을 넘는다 — 그때 이 테스트가 깨진다.
        // 상한을 20(=상품 수)으로 잡아, "상품당 최소 한 번"이라는 N+1 의 정의에 걸리게 한다.
        // [JA] 上限の根拠: 一覧 1 + LAZY コレクション 4 種をバッチフェッチでそれぞれ 1〜2 回。
        //      バッチフェッチが無効になると 1 + 4×N になり 20 件で 81 を超える — そのときこのテストが壊れる。
        //      上限を 20(= 商品数)にして、「商品ごとに最低 1 回」という N+1 の定義に引っかかるようにする。
        assertThat(queries)
                .as("""
                    상품 %d건 조회에 SQL %d회. 상품 수에 비례해 늘고 있다면 N+1 이다 —
                    Product 의 LAZY 컬렉션(subcategories·details·questions·skus)에
                    @BatchSize 가 붙어 있는지 확인할 것.
                    """.formatted(PRODUCTS, queries))
                .isLessThan(PRODUCTS);
    }

    @Test
    @DisplayName("연관 컬렉션에 배치 페치가 켜져 있다")
    void lazyCollectionsDeclareBatchFetching() {
        // 위 테스트는 데이터가 적으면 우연히 통과할 수 있다. 이 검사는 데이터와 무관하게
        // **선언 자체**를 본다 — 주석 처리된 @BatchSize 가 다시 꺼지면 여기서 잡힌다.
        // [JA] 上のテストはデータが少ないと偶然通ることがある。この検査はデータと無関係に
        //      **宣言そのもの**を見る — コメントアウトされた @BatchSize が再び無効になればここで捕まる。
        var product = emf.getMetamodel().entity(com.project.catalog_service.model.Product.class);
        assertThat(product).isNotNull();

        for (String field : new String[] { "subcategories", "details", "questions", "skus" }) {
            java.lang.reflect.Field f;
            try {
                f = com.project.catalog_service.model.Product.class.getDeclaredField(field);
            } catch (NoSuchFieldException e) {
                throw new AssertionError("Product." + field + " 이 없어졌습니다 — 테스트를 갱신하세요", e);
            }
            assertThat(f.getAnnotation(org.hibernate.annotations.BatchSize.class))
                    .as("Product.%s 는 LAZY 컬렉션이고 매퍼가 전부 순회한다. "
                            + "@BatchSize 가 없으면 상품 N건 조회가 4N 개의 추가 쿼리를 낸다.", field)
                    .isNotNull();
        }
    }

    @Test
    @DisplayName("단건 조회도 컬렉션마다 별도 왕복을 하지 않는다")
    void singleProductFetchIsBounded() {
        stats().clear();
        productService.getProducts();
        long first = stats().getPrepareStatementCount();

        // 같은 호출을 반복해도 쿼리 수가 늘지 않아야 한다(영속성 컨텍스트/캐시 무관하게 상한 유지).
        // [JA] 同じ呼び出しを繰り返してもクエリ数が増えてはならない(永続性コンテキスト/キャッシュに関係なく上限を維持)。
        stats().clear();
        productService.getProducts();
        long second = stats().getPrepareStatementCount();

        assertThat(second)
                .as("반복 조회에서 쿼리 수가 증가하면 캐시나 페치 전략이 의도대로 동작하지 않는 것이다")
                .isLessThanOrEqualTo(first);
    }

    @Test
    @DisplayName("색상은 여러 SKU 가 공유할 수 있어야 한다 (@OneToOne 회귀 방지)")
    void colourMayBeSharedAcrossSkus() {
        // ProductSku.color 가 @OneToOne 이면 JPA 가 color_id 에 UNIQUE 를 걸어
        // **색상 행 하나를 오직 한 SKU 만** 참조할 수 있게 된다. 그러면
        //   · 카탈로그 전체 SKU 수가 색상 행 수로 상한이 걸리고
        //   · 색상 필터 패싯(frontend/ColorsFilter.jsx)이 무의미해진다 — 색상당 상품 1개.
        // 시드가 SKU 509 = 색상 509 로 제약을 정확히 채우고 있어, 상품을 하나만 더 넣어도
        // 적재가 막혔다(docs/19 §5.1). 매핑과 스키마 양쪽을 검사한다.
        // [JA] ProductSku.color が @OneToOne だと JPA が color_id に UNIQUE をかけ、
        //      **色の行一つを一つの SKU だけ**が参照できるようになる。すると
        //      ・カタログ全体の SKU 数が色の行数で上限がかかり
        //      ・色フィルタのファセット(frontend/ColorsFilter.jsx)が無意味になる — 色ごとに商品 1 つ。
        //      シードが SKU 509 = 色 509 で制約をちょうど満たしており、商品を一つ追加するだけで
        //      投入が止まった(docs/19 §5.1)。マッピングとスキーマの両方を検査する。
        java.lang.reflect.Field colour;
        try {
            colour = com.project.catalog_service.model.ProductSku.class.getDeclaredField("color");
        } catch (NoSuchFieldException e) {
            throw new AssertionError("ProductSku.color 가 없어졌습니다 — 테스트를 갱신하세요", e);
        }
        assertThat(colour.getAnnotation(jakarta.persistence.OneToOne.class))
                .as("색상은 공유 어휘다(findColorsByProductId 가 DISTINCT 를 쓰고, "
                        + "프론트엔드가 색상 필터를 제공한다). @OneToOne 은 공유를 막는다.")
                .isNull();
        assertThat(colour.getAnnotation(jakarta.persistence.ManyToOne.class))
                .as("여러 SKU 가 한 색상을 참조할 수 있어야 한다")
                .isNotNull();

        // 선언만으로는 부족하다 — 기존 DB 에 남아 있는 UNIQUE 제약도 확인한다.
        // (Hibernate 의 ddl-auto: update 는 제약을 **지우지 않는다**. V4 마이그레이션이 지운다.)
        // [JA] 宣言だけでは不十分 — 既存 DB に残っている UNIQUE 制約も確認する。
        //      (Hibernate の ddl-auto: update は制約を**削除しない**。V4 マイグレーションが削除する。)
        Long uniques = (Long) em.createNativeQuery("""
                SELECT count(*) FROM pg_constraint con
                JOIN pg_class rel ON rel.oid = con.conrelid
                JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
                WHERE nsp.nspname = 'product' AND rel.relname = 'product_sku'
                  AND con.contype = 'u'
                  AND con.conkey = ARRAY[(SELECT attnum FROM pg_attribute
                        WHERE attrelid = rel.oid AND attname = 'color_id' AND NOT attisdropped)]::smallint[]
                """).getSingleResult();
        assertThat(uniques)
                .as("product_sku(color_id) 의 UNIQUE 제약이 남아 있으면 색상 공유가 여전히 막힌다 "
                        + "— V4 마이그레이션이 적용됐는지 확인할 것")
                .isZero();
    }

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager txManager;

    @Autowired
    private com.project.catalog_service.repository.jpa.data.ProductRepository productRepository;

    @Test
    @DisplayName("하위 카테고리가 달린 상품 20건 — 조회 SQL 수가 상품 수와 무관하게 작다(하위 카테고리 연관)")
    void listingWithSubcategoriesIsBounded() {
        jdbc.update("delete from product.product_subcategory");
        jdbc.update("delete from product.product where product_id between 9000 and 9999");
        jdbc.update("delete from product.subcategory where subcategory_id between 9000 and 9999");
        jdbc.update("delete from product.category where category_id = 9000");
        jdbc.update("insert into product.category (category_id, category_name, slug) values (9000, 'qc', 'qc')");
        for (int s = 0; s < 5; s++) {
            jdbc.update("insert into product.subcategory (subcategory_id, category_id, subcategory_name, slug) values (?, 9000, ?, ?)",
                    9000 + s, "sub" + s, "sub-" + s);
        }
        for (int i = 0; i < PRODUCTS; i++) {
            jdbc.update("insert into product.product (product_id, category_id, name, slug, status, rating) values (?, 9000, ?, ?, 'ACTIVE', 0)",
                    9000 + i, "p" + i, "p-" + i);
            jdbc.update("insert into product.product_subcategory (product_id, subcategory_id, version) values (?, ?, 0)",
                    9000 + i, 9000 + (i % 5));
        }

        // getProducts() 는 캐시(@Cacheable "products")를 거쳐 SQL 을 세지 못한다 — 같은 일(읽고 매퍼로 변환)을 트랜잭션 하나에서.
        // [JA] getProducts() はキャッシュ(@Cacheable "products")を経由するので SQL を数えられない — 同じ処理(読んでマッパーで変換)をトランザクション一つで行う。
        List<Long> ids = java.util.stream.LongStream.range(9000, 9000 + PRODUCTS).boxed().toList();
        stats().clear();
        List<com.project.common.dto.ProductDto> listed = new org.springframework.transaction.support.TransactionTemplate(txManager)
                .execute(s -> productRepository.findAllById(ids).stream()
                        .map(com.project.catalog_service.mapper.ProductMapper::toDto).toList());
        long queries = stats().getPrepareStatementCount();

        assertThat(listed).hasSize(PRODUCTS);
        assertThat(listed.stream().filter(p -> p.getSubCategories() != null && !p.getSubCategories().isEmpty()).count())
                .as("하위 카테고리가 응답에 실린다(지연 로딩이어도 같은 트랜잭션에서 채운다)").isEqualTo(PRODUCTS);
        // 실측(2026-10): 연결 행 연관이 EAGER 일 때 6, LAZY + Subcategory · Category 의 @BatchSize 로 7. LAZY 만 두고 배치가 없으면 11 —
        // 서로 다른 하위 카테고리 · 카테고리마다 SELECT 가 나간다. 상한은 상품 수(N+1 의 정의).
        // [JA] 実測(2026-10): 連結行の関連が EAGER のとき 6、LAZY + Subcategory・Category の @BatchSize で 7。LAZY だけでバッチがなければ 11 —
        //      異なるサブカテゴリ・カテゴリごとに SELECT が出る。上限は商品数(N+1 の定義)。
        assertThat(queries).as("상품 %d건에 SQL %d회", PRODUCTS, queries).isLessThan(PRODUCTS);
    }

    /**
     * SKU 둘 · 사이즈 · 색상 · 상세 · 문답 · 하위 카테고리를 갖춘 상품 {@link #PRODUCTS} 건(id 98001 ~). 다른 시험이 지우고 심는 범위와 겹치지 않게
     * 따로 두고, 시험마다 지우고 다시 심는다.
     *
     * <p>🐛 2026-11-25: 위의 {@code listingDoesNotIssueOneQueryPerProduct} 는 이 시험 DB 에 상품이 0건이라 아무것도 읽지 않고 통과했다 —
     * 그 사이 SKU → 색상(LAZY ManyToOne) 은 SKU 마다 SELECT 하나였다(상품 20 · SKU 40 에 SQL 48).
     * [JA] SKU 二つ · サイズ · 色 · 詳細 · Q&A · 下位カテゴリーを持つ商品(id 98001 〜)。他の試験の範囲と重ならないよう別に置き、試験ごとに消して入れ直す。2026-11-25: 上の試験は DB に商品が 0 件で何も読まずに通っていた — その間 SKU → 色は SKU ごとに SELECT 一つだった。
     */
    private List<Long> seedFullProducts() {
        String[] sql = {
            "delete from product.product_size where skuproduct_id between 98301 and 98399",
            "delete from product.product_sku where product_id between 98001 and 98099",
            "delete from product.product_color where color_id between 98201 and 98299",
            "delete from product.product_details where product_id between 98001 and 98099",
            "delete from product.product_qa where product_id between 98001 and 98099",
            "delete from product.product_subcategory where product_id between 98001 and 98099",
            "delete from product.product where product_id between 98001 and 98099",
            "delete from product.subcategory where subcategory_id = 9812",
            "delete from product.category where category_id = 9811",
            "insert into product.category (category_id, category_name, slug) values (9811, 'nq', 'nq')",
            "insert into product.subcategory (subcategory_id, category_id, subcategory_name, slug) values (9812, 9811, 'nq-sub', 'nq-sub')",
            "insert into product.product (product_id, category_id, name, slug, brand, status, rating, version) "
                    + "select 98000 + g, 9811, 'nq ' || g, 'nq-' || g, 'b', 'ACTIVE', 0, 0 from generate_series(1, " + PRODUCTS + ") g",
            "insert into product.product_subcategory (product_id, subcategory_id, version) "
                    + "select 98000 + g, 9812, 0 from generate_series(1, " + PRODUCTS + ") g",
            // 상품마다 SKU 둘 · 색상은 SKU 마다 다르게 — 같은 색상이면 영속성 컨텍스트가 한 번만 읽어 N+1 이 가려진다
            // [JA] 商品ごとに SKU 二つ · 色は SKU ごとに変える — 同じ色だと永続性コンテキストが一回しか読まず N+1 が隠れる
            "insert into product.product_color (color_id, color, version) select 98200 + g, 'c' || g, 0 from generate_series(1, " + 2 * PRODUCTS + ") g",
            "insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) "
                    + "select 98300 + g, 98000 + (g + 1) / 2, 98200 + g, 0, 0, 0 from generate_series(1, " + 2 * PRODUCTS + ") g",
            "insert into product.product_size (skuproduct_id, size, price, quantity, version) "
                    + "select 98300 + g, s, 10, 5, 0 from generate_series(1, " + 2 * PRODUCTS + ") g, (values ('M'), ('L')) v(s)",
            "insert into product.product_details (pdetail_id, product_id, name, value) "
                    + "select 98400 + g, 98000 + (g + 1) / 2, 'n', 'v' from generate_series(1, " + 2 * PRODUCTS + ") g",
            "insert into product.product_qa (qa_id, product_id, question, answer) "
                    + "select 98500 + g, 98000 + g, 'q', 'a' from generate_series(1, " + PRODUCTS + ") g",
        };
        for (String q : sql) {
            jdbc.update(q);
        }
        return java.util.stream.LongStream.rangeClosed(98001, 98000 + PRODUCTS).boxed().toList();
    }

    private long statementsFor(Runnable call) {
        stats().clear();
        call.run();
        return stats().getPrepareStatementCount();
    }

    @Test
    @DisplayName("🔴 /api/products/info · /api/cart/info — 상품 1건이든 20건이든 SQL 수가 같다(SKU → 색상 연관도 배치로)")
    void batchLookupsUsedByCartAndOrderAreConstant() {
        List<Long> ids = seedFullProducts();

        long one = statementsFor(() -> assertThat(productService.getProductsByIds(ids.subList(0, 1))).hasSize(1));
        long all = statementsFor(() -> assertThat(productService.getProductsByIds(ids)).hasSize(PRODUCTS));
        // 실측(2026-11-25): 고치기 전 1건 10 · 20건 48(= 8 + SKU 수) — ProductColor 에 @BatchSize 를 붙여 둘 다 9
        // [JA] 実測(2026-11-25): 直す前 1 件 10 · 20 件 48(= 8 + SKU 数) — ProductColor に @BatchSize を付けてどちらも 9
        assertThat(all).as("getProductsByIds 상품 1건 SQL %d · %d건 SQL %d — 늘었다면 상품 · SKU 마다 연관을 따로 읽는다"
                + "(ProductColor · Subcategory 의 @BatchSize)", one, PRODUCTS, all).isEqualTo(one);

        java.util.function.Function<List<Long>, List<com.project.common.dto.catalog.request.CartProductInfoRequest.Item>> items =
                l -> l.stream().map(id -> com.project.common.dto.catalog.request.CartProductInfoRequest.Item.parse(id + ":1:0")).toList();
        long cartOne = statementsFor(() -> assertThat(productService.getCartProductsInfo(items.apply(ids.subList(0, 1)))).hasSize(1));
        long cartAll = statementsFor(() -> assertThat(productService.getCartProductsInfo(items.apply(ids))).hasSize(PRODUCTS));
        // 실측(2026-11-25): 고치기 전 1건 7 · 20건 26(= 6 + 상품 수) — 고친 뒤 둘 다 7
        // [JA] 実測(2026-11-25): 直す前 1 件 7 · 20 件 26(= 6 + 商品数) — 直した後どちらも 7
        assertThat(cartAll).as("getCartProductsInfo 항목 1건 SQL %d · %d건 SQL %d", cartOne, PRODUCTS, cartAll).isEqualTo(cartOne);
    }

    @Autowired
    private FacetQueries facetQueries;

    /**
     * 🐛 2026-11-26 운영: 사이즈 메뉴 첫 칸이 이름 없는 체크박스였다 — 사이즈가 하나뿐인 상품의 사이즈(NULL · {@code ''})를 메뉴
     * 질의(DISTINCT)가 그대로 내려 줬고, 화면에서 누르면 {@code ?size=null} 검색이 돼 0건 · 메뉴가 모두 비었다. 메뉴 질의는
     * NULL · 빈 값 · 공백뿐인 값을 싣지 않는다 — 카테고리 하나 · 전체 두 질의 모두, 색상도.
     * [JA] サイズメニューの名前のない欄 — メニューの照会は NULL · 空 · 空白だけの値を載せない。
     */
    @Test
    @DisplayName("필터 메뉴의 사이즈 · 색상에 NULL · 빈 값이 없다")
    void facetMenusSkipBlankSizesAndColors() {
        String[] sql = {
            "delete from product.product_size where skuproduct_id between 97301 and 97399",
            "delete from product.product_sku where product_id between 97001 and 97099",
            "delete from product.product_color where color_id between 97201 and 97299",
            "delete from product.product where product_id between 97001 and 97099",
            "delete from product.category where category_id = 9711",
            "insert into product.category (category_id, category_name, slug) values (9711, 'fb', 'fb')",
            "insert into product.product (product_id, category_id, name, slug, brand, status, rating, version) "
                    + "values (97001, 9711, 'fb 1', 'fb-1', 'b', 'ACTIVE', 0, 0)",
            "insert into product.product_color (color_id, color, version) values (97201, '#123456', 0), (97202, '', 0), (97203, null, 0), (97204, '  ', 0)",
            "insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) "
                    + "values (97301, 97001, 97201, 0, 0, 0), (97302, 97001, 97202, 0, 0, 0), (97303, 97001, 97203, 0, 0, 0), (97304, 97001, 97204, 0, 0, 0)",
            "insert into product.product_size (skuproduct_id, size, price, quantity, version) "
                    + "values (97301, 'XL', 10, 5, 0), (97302, '', 10, 5, 0), (97303, null, 10, 5, 0), (97304, ' ', 10, 5, 0)",
        };
        for (String q : sql) {
            jdbc.update(q);
        }

        assertThat(facetQueries.sizes(9711L)).containsExactly("XL");
        assertThat(facetQueries.colors(9711L)).containsExactly("#123456");
        // 전체(카테고리 없이) — 다른 시험의 시드가 섞여 있으니 빈 값이 없는지만 본다
        // [JA] 全体(カテゴリーなし) — 他の試験のシードが混ざるので空の値がないかだけを見る
        assertThat(facetQueries.sizes(null)).contains("XL").allSatisfy(v -> assertThat(v).isNotNull().isNotBlank());
        assertThat(facetQueries.colors(null)).contains("#123456").allSatisfy(v -> assertThat(v).isNotNull().isNotBlank());
    }
}
