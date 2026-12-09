package com.project.order_service.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.common.constants.PaymentProvider;
import com.project.order_service.service.OrderCacheService;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 결제사 조회(verify) 동안 DB 커넥션을 하나도 쥐지 않는다 — 실제 PostgreSQL · Hikari · JPA(컨테이너).
 *
 * <p>2026-12-07 실습 결제 부하(docs/109 §6, 모의 PG 가 조회의 25% 를 1 ~ 7초): 처음에는 recordPayment 전체가 트랜잭션이라 행을 잠근 채
 * 조회했다(풀 5 고갈 → 주문 생성 44% 실패). 조회를 트랜잭션 밖으로 뺀 첫 수정도 같은 결과였다 — 앞의 짧은 읽기를 트랜잭션 없는 파생
 * 조회로 불러 Hibernate 가 그 커넥션을 범위 끝(조회 뒤)까지 놓지 않았다. 단위 시험(가짜 트랜잭션 관리자)으로는 보이지 않아 실제 풀로 본다.
 * [JA] 決済会社への照会中、DB 接続を一つも持たない — 実 PostgreSQL · Hikari で確認。最初の修正も派生クエリが接続を離さず同じ結果だった。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("결제사 조회 중 커넥션 0 — 실제 풀(2026-12-07 실습)")
class PaymentVerifyConnectionReleaseTest {

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("orderdb")
                    .withUsername("product")
                    .withPassword("testpw");

    @Container
    static GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--requirepass", "testpw");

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
        registry.add("paypal.verification.mode", () -> "disabled");
        registry.add("order-service.outbox-scheduler-fixed-rate", () -> 3_600_000);
        registry.add("order-service.outbox-scheduler-initial-delay", () -> 3_600_000);
        registry.add("order-service.outbox-relay-on-commit", () -> false);
    }

    private static final String TRACKING_ID = "t-verify-1";
    private static final long CUSTOMER = 77L;

    @MockitoBean
    private PaymentGateways paymentGateways;

    @Autowired
    private OrderCacheService orders;

    @Autowired
    private DataSource dataSource;

    @Test
    @DisplayName("🔴 조회하는 순간 풀의 쓰는 커넥션 0 — 그 뒤 기록은 된다(결제 참조 · 아웃박스 행)")
    void noConnectionHeldWhileVerifying() throws java.sql.SQLException {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("insert into orders.orders (order_id, customer_id, tracking_id, order_status, payment_method, shipping_price, "
                + "total_before_discount, total, currency, charged_amount, version, created_at) values "
                + "(9001, ?, ?, 'NOT_PROCESSED', 'card', 0, 10, 10, 'USD', 10, 0, now())", CUSTOMER, TRACKING_ID);

        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        List<Integer> activeDuringVerify = new ArrayList<>();
        when(paymentGateways.require(any())).thenReturn(new PaymentGateway() {
            @Override
            public PaymentProvider provider() {
                return PaymentProvider.STRIPE;
            }

            @Override
            public VerifiedPayment verify(String providerPaymentId) {
                activeDuringVerify.add(hikari.getHikariPoolMXBean().getActiveConnections());
                return new VerifiedPayment(PaymentProvider.STRIPE, providerPaymentId, true, "paid",
                        new BigDecimal("10"), "USD", TRACKING_ID);
            }
        });

        orders.recordPayment(TRACKING_ID, PaymentProvider.STRIPE, "cs_test_1", CUSTOMER);

        assertThat(activeDuringVerify).containsExactly(0);
        assertThat(jdbc.queryForObject("select provider_payment_id from orders.orders where order_id = 9001", String.class))
                .isEqualTo("cs_test_1");
        assertThat(jdbc.queryForObject("select count(*) from orders.payment_outbox_event where event_type is not null", Integer.class))
                .isPositive();
    }
}
