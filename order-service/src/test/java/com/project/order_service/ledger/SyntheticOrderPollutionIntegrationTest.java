package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.common.dto.order.PurchaseStatDto;
import com.project.order_service.repository.jpa.OrderRepository;
import com.project.order_service.service.PurchaseStatsService;

/**
 * docs/133 §7 P0 — 합성 고객의 주문이 <b>오늘 코드 그대로</b> 매출 · 원장 · 구매 집계에 섞이는 것을 실제 PostgreSQL 에서 보인다.
 * [JA] docs/133 §7 P0 — 合成顧客の注文が今日のコードのまま売上 · 元帳 · 購入集計に混ざることを本物の PostgreSQL で示す。
 *
 * <p>진짜 손님(7) 하나 · 합성 손님(9001) 하나가 같은 95 짜리 주문을 결제하고 배송 완료까지 간다. 지금은
 * 주문 · 원장 어디에도 둘을 가를 열이 없다 — 결제 수단도 진짜 PG 를 쓸 수밖에 없다({@code SYNTHETIC} 은 P1).
 * P1 에서 합성 결제 · 표지를 넣으면 이 시험의 기대값을 뒤집는다.
 * [JA] P1 で合成決済 · 印を入れたらこの試験の期待値を反転する。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("docs/133 P0 — 합성 주문 오염 재현 (PostgreSQL)")
class SyntheticOrderPollutionIntegrationTest {

    private static final long REAL_CUSTOMER = 7L;
    private static final long SYNTHETIC_CUSTOMER = 9001L;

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

    @Autowired private OrderLedger ledger;
    @Autowired private OrderRepository orderRepository;
    @Autowired private PurchaseStatsService purchaseStats;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    /** 상품 100 + 배송 5 − 쿠폰 10 = 95, 포트원 — 합성 손님도 같은 PG 를 쓸 수밖에 없다. [JA] 商品 100 + 配送 5 − クーポン 10 = 95、ポートワン — 合成客も同じ PG を使うしかない。 */
    private void insertPaidOrder(long orderId, long customerId) {
        jdbc.update("INSERT INTO orders.orders (order_id, customer_id, tracking_id, order_status, payment_method, shipping_price,"
                + " total_before_discount, total, currency, charged_amount, version, created_at, provider_payment_id, payment_provider)"
                + " VALUES (?, ?, ?, 'PAID', 'portone', 5, 105, 95, 'USD', 95, 0, now(), ?, 'PORTONE')",
                orderId, customerId, "trk-p0-" + orderId, "imp_" + orderId);
    }

    private void payAndDeliver(long orderId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(s -> ledger.paid(orderRepository.findById(orderId).orElseThrow()));
        tx.executeWithoutResult(s -> ledger.delivered(orderRepository.findById(orderId).orElseThrow()));
    }

    private BigDecimal accountTotal(String account, long... orderIds) {
        BigDecimal sum = BigDecimal.ZERO;
        for (long id : orderIds) {
            BigDecimal b = jdbc.queryForObject("SELECT coalesce(sum(balance), 0) FROM orders.ledger_balance_by_order"
                    + " WHERE order_id = ? AND account_code = ?", BigDecimal.class, id, account);
            sum = sum.add(b);
        }
        return sum;
    }

    @Test
    @DisplayName("P0 ⑥ 합성 주문이 순매출(4100) · PG 미수금(1100-PORTONE) 에 진짜 주문과 같은 계정으로 쌓인다")
    void syntheticOrderLandsInRealRevenueAccounts() {
        long real = 987670001L;
        long synthetic = 987670002L;
        insertPaidOrder(real, REAL_CUSTOMER);
        insertPaidOrder(synthetic, SYNTHETIC_CUSTOMER);
        payAndDeliver(real);
        payAndDeliver(synthetic);

        assertThat(accountTotal("4100", real)).isEqualByComparingTo("100");
        assertThat(accountTotal("4100", real, synthetic))
                .as("순매출이 두 배 — 합성 주문을 뺄 계정이 없다").isEqualByComparingTo("200");
        assertThat(accountTotal("1100-PORTONE", real, synthetic))
                .as("PG 정산 대사(P3)에도 합성 금액이 섞인다").isEqualByComparingTo("190");
    }

    @Test
    @DisplayName("P0 ⑦ 구매 집계(등급 · PURCHASED 세그먼트의 입력)가 합성 손님을 진짜 구매자로 센다")
    void syntheticCustomerCountsAsPurchaser() {
        insertPaidOrder(987670011L, REAL_CUSTOMER);
        insertPaidOrder(987670012L, SYNTHETIC_CUSTOMER);

        List<PurchaseStatDto> stats = purchaseStats.recentStats(3, null, 100);

        assertThat(stats).extracting(PurchaseStatDto::customerId)
                .contains(REAL_CUSTOMER, SYNTHETIC_CUSTOMER);
    }

    @Test
    @DisplayName("⑧ 주문 표에 합성 표지(V32 synthetic)가 있다 — NOT NULL · 기본 false 라 열을 모르는 옛 이미지의 주문은 진짜 주문이다")
    void ordersTableHasTheSyntheticMarker() {
        // P0 에서는 이 열이 없어 집계마다 뺄 방법이 없었다(0 열) — P1-3 에서 뒤집었다. 집계가 이 열을 읽는 것은 P1-4.
        // [JA] P0 ではこの列が無かった(0 列) — P1-3 で反転した。集計がこの列を読むのは P1-4。
        java.util.Map<String, Object> column = jdbc.queryForMap("SELECT is_nullable, column_default, data_type FROM information_schema.columns"
                + " WHERE table_schema = 'orders' AND table_name = 'orders' AND column_name = 'synthetic'");
        assertThat(column.get("is_nullable")).isEqualTo("NO");
        assertThat(column.get("column_default")).isEqualTo("false");
        assertThat(column.get("data_type")).isEqualTo("boolean");
    }
}
