package com.project.catalog_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * catalog 는 open-in-view 를 끈 채 뜨고, 트랜잭션 밖에서 연관을 읽던 하위 카테고리 목록이 그대로 200 — 실제 PostgreSQL · Redis.
 *
 * <p>🐛 2026-12-05 운영 매일 시험: open-in-view(기본 켬)로 요청 내내 DB 커넥션을 쥐어 풀 5/5 · 대기 16 — 검색이 필터 메뉴를 기다리는
 * 동안에도 커넥션을 놓지 않아 첫 화면 · 상품까지 늦어졌고 게이트웨이 격벽이 503 을 냈다. 끄면 트랜잭션 밖의 지연 로딩이 깨진다 —
 * {@code GET /api/category/product/subcategories} 는 하위 카테고리만 골라 상위가 프록시였다({@code item.getCategory().getCategoryName()}
 * → LazyInitializationException → 컨트롤러가 400). 그 질의를 join fetch 로 고쳤다. 설정을 되돌리거나 질의를 되돌리면 실패한다.
 *
 * <p>[JA] catalog は open-in-view オフで起動し、トランザクション外で関連を読んでいたサブカテゴリ一覧がそのまま 200 か。
 */
@Tag("containers")
@SpringBootTest
@Testcontainers
@DisplayName("catalog open-in-view 끔 — 인터셉터 없음 · 하위 카테고리 목록이 상위 이름과 함께 200 (실제 PostgreSQL · Redis)")
class OpenInViewOffIntegrationTest {

    private static final long CATEGORY = 9700L;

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
        for (String ds : new String[] { "spring.datasource-data", "spring.datasource-meta" }) {
            registry.add(ds + ".url", postgres::getJdbcUrl);
            registry.add(ds + ".username", postgres::getUsername);
            registry.add(ds + ".password", postgres::getPassword);
        }
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);
        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
        registry.add("spring.elasticsearch.uris", () -> "http://localhost:9200");
        for (String k : new String[] { "LOCAL_CACERT_PATH", "LOCAL_CRT_PATH", "LOCAL_KEY_PATH", "LOCAL_KEY_STORE_PATH",
                "LOCAL_TRUST_STORE_PATH", "LOCAL_KEY_STORE_PASSWORD", "LOCAL_KEY_PASSWORD", "LOCAL_ELASTICSEARCH_USERNAME",
                "LOCAL_ELASTICSEARCH_PASSWORD" }) {
            registry.add(k, () -> "");
        }
        registry.add("AMAZON_ACCESS_KEY", () -> "dummy");
        registry.add("AMAZON_SECRET_KEY", () -> "dummy");
        registry.add("AMAZON_BUCKET_NAME", () -> "dummy");
        registry.add("AMAZON_REGION", () -> "ap-northeast-2");
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("🔴 open-in-view 인터셉터가 없다 — 요청이 끝날 때까지 커넥션을 쥐지 않는다")
    void openInViewIsOff() {
        assertThat(context.getBeanNamesForType(OpenEntityManagerInViewInterceptor.class)).isEmpty();
    }

    @Test
    @DisplayName("🔴 하위 카테고리 목록 — 상위 카테고리 이름이 트랜잭션 밖에서도 읽힌다(join fetch)")
    void subcategoriesCarryTheirCategoryName() throws Exception {
        jdbc.update("insert into product.category (category_id, category_name, slug) values (?, 'Osiv Shoes', 'osiv-shoes')", CATEGORY);
        jdbc.update("insert into product.subcategory (subcategory_id, subcategory_name, slug, category_id, version) values "
                + "(?, 'running', 'running', ?, 0), (?, 'boots', 'boots', ?, 0)", CATEGORY + 1, CATEGORY, CATEGORY + 2, CATEGORY);

        MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).build();
        MvcResult r = mvc.perform(get("/api/category/product/subcategories").param("category", String.valueOf(CATEGORY))).andReturn();
        String body = r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(r.getResponse().getStatus()).as(body).isEqualTo(200);
        assertThat(body).contains("running", "boots", "Osiv Shoes");
    }
}
