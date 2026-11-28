package com.project.cart_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.cart_service.client.CatalogServiceClient;
import com.project.cart_service.service.CartService;
import com.zaxxer.hikari.HikariDataSource;

/**
 * catalog 를 부르는 동안 cart 는 DB 커넥션을 쥐지 않는다(실제 PostgreSQL · 실제 HikariCP · 실제 트랜잭션 관리자).
 *
 * <p>🐛 2026-11-24 실습(주문 천장, 데모 계정 200 · 초당 60 반복): 장바구니 경로가 모두 5xx(게이트웨이 cart 격벽 넘침).
 * 스레드 덤프 — cart 요청 스레드 대부분이 {@code HikariPool.getConnection} 대기(풀 5), 커넥션을 쥔 쪽은 SQL 이 아니라 catalog 응답을
 * 기다렸다(loadCart · getCartForCheckout). DB 쪽 cartdb 는 거의 놀았다. {@code findByUserId} 는 선언한 조회 메서드라 트랜잭션이 없고,
 * {@code NOT_SUPPORTED} 구간도 트랜잭션 동기화는 켜져 있어 Spring 이 EntityManager 를 그 메서드 끝까지 묶는다 — Hibernate 는 그
 * 커넥션을 놓지 않는다(DELAYED_ACQUISITION_AND_HOLD). 그래서 이어지는 catalog 호출 내내 커넥션을 쥐었다(B-87 의 의도가 깨져 있었다).
 *
 * <p>[JA] catalog を呼ぶ間 cart は DB 接続を持たない。findByUserId はトランザクションなしで、NOT_SUPPORTED でも同期が有効なため
 *      EntityManager がメソッドの終わりまで束ねられ、接続が catalog 呼び出しの間も握られていた。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("장바구니 — catalog 를 부르는 동안 DB 커넥션을 쥐지 않는다")
class CartConnectionHoldTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("cartdb").withUsername("product").withPassword("testpw");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);
        registry.add("eureka.client.enabled", () -> false);
        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
        registry.add("outbox.partitions.tables", () -> "cart.outbox_event");
        registry.add("outbox.partitions.initial-delay", () -> "PT1H");
        registry.add("outbox.backlog.initial-delay", () -> "PT1H");
    }

    // 주입 기본값(감싼 빈) 자리를 바꿔 끼운다 — CartService 가 받는 것이 이것이다
    // [JA] 注入の既定(包んだ Bean)の位置を差し替える — CartService が受けるのはこれ
    @MockitoBean(name = "catalogServiceClientWithBreaker")
    CatalogServiceClient catalog;

    @Autowired
    CartService cartService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Test
    @DisplayName("🔴 loadCart · 체크아웃(getCartForCheckout) — catalog 를 부르는 순간 사용 중인 커넥션 0")
    void catalogCallsHoldNoConnection() throws Exception {
        long userId = 5151L;
        jdbc.update("INSERT INTO cart.cart (cart_id, user_id, version) VALUES (950, ?, 0)", userId);
        jdbc.update("INSERT INTO cart.cart_product (cartproduct_id, cart_id, qty, style, name, product_id, selected, version) "
                + "VALUES (1951, 950, 1, 0, 'A', 77, true, 0)");

        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        List<Integer> activeDuringCatalog = new ArrayList<>();
        when(catalog.getProductsInfo(anyList())).thenAnswer(i -> {
            activeDuringCatalog.add(hikari.getHikariPoolMXBean().getActiveConnections());
            return ResponseEntity.ok(List.of());
        });

        cartService.loadCart(userId);
        try {
            cartService.getCartForCheckout(userId);
        } catch (RuntimeException ignored) {
            // catalog 가 빈 목록을 주면 체크아웃은 그 줄을 못 맞출 수 있다 — 여기서 보는 것은 호출하는 순간의 커넥션 수다
            // [JA] catalog が空の一覧を返すとチェックアウトはその行を合わせられないことがある — ここで見るのは呼ぶ瞬間の接続数
        }

        assertThat(activeDuringCatalog).as("catalog 호출이 있었다").isNotEmpty();
        assertThat(activeDuringCatalog).as("catalog 를 부르는 동안 쥔 DB 커넥션 — 풀 5 를 원격 대기로 묶으면 다른 요청이 줄을 선다")
                .containsOnly(0);
    }
}
