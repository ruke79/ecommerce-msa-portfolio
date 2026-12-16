package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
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
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import com.project.catalog_service.document.ProductDocument;
import com.project.catalog_service.mapper.ProductDocumentMapper;
import com.project.catalog_service.model.Product;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;

import com.project.catalog_service.search.SearchIndexQueue;
import com.project.catalog_service.service.RatingBatchService.RatingUpdate;

import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.verify;

/**
 * 별점 묶음 — 한 문장으로 바뀐 행만 쓰고, 바뀐 상품만 색인 대기열 · 상세 캐시를 맞춘다(실제 PostgreSQL, docs/122 R4).
 *
 * <p>🐛 예전: 매일 재조정이 상품마다 한 번씩 불렀다 — 431,011개에 한 회차 66분 57초(docs/122 §9-1).
 */
// [JA] 評点の一括 — 一文で変わった行だけを書き、変わった商品だけ索引キュー · 詳細キャッシュを合わせる(実 PostgreSQL)。
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("별점 묶음 — 바뀐 행만(실제 PostgreSQL)")
class RatingBatchServiceTest {

    private static final long BASE = 9_100_000L;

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
    private RatingBatchService service;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CacheManager cacheManager;

    /** 색인 대기열은 ES 배포에만 있다 — 여기서는 가짜로 무엇이 들어가는지만 본다. */
    // [JA] 索引キューは ES のデプロイにだけある — ここでは偽物で何が入るかだけを見る。
    @MockBean
    private SearchIndexQueue queue;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM product.product WHERE product_id >= ?", BASE);
        jdbc.update("DELETE FROM product.category WHERE category_id = ?", BASE);
        jdbc.update("INSERT INTO product.category (category_id, category_name, slug, version) VALUES (?, 'rb', 'rb', 0)", BASE);
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO product.product (product_id, name, slug, category_id, rating, shipping, status, version) "
                    + "VALUES (?, ?, ?, ?, 4.5, 0, 'ACTIVE', 0)", BASE + i, "Rb " + i, "rb-" + i, BASE);
        }
        cacheManager.getCache("product").clear();
        cacheManager.getCache("products").clear();
    }

    private float rating(long id) {
        return jdbc.queryForObject("SELECT rating FROM product.product WHERE product_id = ?", Float.class, id);
    }

    @Test
    @DisplayName("🔴 같은 값(반올림 차이 포함)은 쓰지 않는다 · 바뀐 것만 쓴다 · 범위 밖 · NaN 은 그 항목만 거절")
    void writesOnlyChangedRows() {
        long version0 = jdbc.queryForObject("SELECT xmin::text::bigint FROM product.product WHERE product_id = ?", Long.class, BASE);

        RatingBatchService.Result r = service.apply(List.of(
                new RatingUpdate(BASE, 4.5F),            // 같다
                // [JA] 同じ
                new RatingUpdate(BASE + 1, 4.5002F),     // 반올림 차이 — 같다
                // [JA] 丸め差 — 同じ
                new RatingUpdate(BASE + 2, 2.0F),        // 바뀐다
                // [JA] 変わる
                new RatingUpdate(BASE + 3, Float.NaN),   // 거절
                // [JA] 拒否
                new RatingUpdate(BASE + 3, 9F),          // 거절
                // [JA] 拒否
                new RatingUpdate(BASE + 99, 3F)));       // 없는 상품
                // [JA] ない商品

        assertThat(r.received()).isEqualTo(6);
        assertThat(r.changed()).isEqualTo(1);
        assertThat(r.rejected()).isEqualTo(2);
        assertThat(rating(BASE + 2)).isEqualTo(2.0F);
        assertThat(rating(BASE + 3)).isEqualTo(4.5F);
        assertThat(jdbc.queryForObject("SELECT xmin::text::bigint FROM product.product WHERE product_id = ?", Long.class, BASE))
                .as("같은 값의 행은 다시 쓰지 않는다(행 버전 그대로)").isEqualTo(version0);
    }

    @Test
    @DisplayName("🔴 바뀐 상품만 색인 대기열에 한 번에 · 그 상품의 상세 캐시만 지운다(목록 캐시는 그대로)")
    void enqueuesAndEvictsOnlyChanged() {
        cacheManager.getCache("product").put(BASE, "old-same");
        cacheManager.getCache("product").put(BASE + 2, "old-changed");
        cacheManager.getCache("products").put("slug:rb-2", "old-slug");
        cacheManager.getCache("products").put("name:Rb 2", "old-name");
        cacheManager.getCache("products").put("cat:rb_0_20", "list");

        service.apply(List.of(new RatingUpdate(BASE, 4.5F), new RatingUpdate(BASE + 2, 1.5F)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Collection<Long>> ids = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(queue).enqueueAll(ids.capture());
        assertThat(ids.getValue()).containsExactly(BASE + 2);
        assertThat(cacheManager.getCache("product").get(BASE + 2)).isNull();
        assertThat(cacheManager.getCache("products").get("slug:rb-2")).isNull();
        assertThat(cacheManager.getCache("products").get("name:Rb 2")).isNull();
        assertThat(cacheManager.getCache("product").get(BASE).get()).isEqualTo("old-same");
        assertThat(cacheManager.getCache("products").get("cat:rb_0_20").get()).isEqualTo("list");
    }

    @Test
    @DisplayName("상한(1,000)을 넘으면 통째 거절")
    void rejectsOversize() {
        List<RatingUpdate> many = new java.util.ArrayList<>();
        for (int i = 0; i <= RatingBatchService.MAX_BATCH; i++) {
            many.add(new RatingUpdate(BASE, 4F));
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.apply(many))
                .isInstanceOf(IllegalArgumentException.class);
        org.mockito.Mockito.verifyNoInteractions(queue);
    }
}
