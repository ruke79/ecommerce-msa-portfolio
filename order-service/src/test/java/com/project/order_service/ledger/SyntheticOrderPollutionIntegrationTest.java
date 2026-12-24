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
 * <p>진짜 손님(7) 하나 · 합성 손님(9001) 하나가 같은 95 짜리 주문을 결제하고 배송 완료까지 간다. P0(2026-12-24)에서는
 * 주문 · 원장 어디에도 둘을 가를 열이 없어 매출이 두 배로 보이고 구매 집계에 합성 손님이 섞였다. P1-3(표지 V32) · P1-4(합성 결제 ·
 * 계정 1100-SYNTHETIC · 집계가 표지를 읽음)에서 기대값을 뒤집었다 — 지금은 갈라지는 것을 지킨다.
 * [JA] P0 では両者を分ける列が無く売上が二倍に見えた。P1-3 · P1-4 で期待値を反転した — 今は分かれることを守る。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("docs/133 — 합성 주문이 매출 · 원장 · 구매 집계를 오염시키지 않는다 (PostgreSQL)")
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
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private OrderRepository orderRepository;
    @Autowired private PurchaseStatsService purchaseStats;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    /** 상품 100 + 배송 5 − 쿠폰 10 = 95 — 진짜 손님은 포트원, 합성 손님은 합성 결제(P1-4)와 표지(V32). ／ [JA] 本物の客はポートワン、合成の客は合成決済と標識 */
    private void insertPaidOrder(long orderId, long customerId) {
        boolean synthetic = customerId == SYNTHETIC_CUSTOMER;
        jdbc.update("INSERT INTO orders.orders (order_id, customer_id, tracking_id, order_status, payment_method, shipping_price,"
                + " total_before_discount, total, currency, charged_amount, version, created_at, provider_payment_id, payment_provider,"
                + " synthetic) VALUES (?, ?, ?, 'PAID', ?, 5, 105, 95, 'USD', 95, 0, now(), ?, ?, ?)",
                orderId, customerId, "trk-p0-" + orderId, synthetic ? "synthetic" : "portone",
                synthetic ? "synthetic-trk-p0-" + orderId : "imp_" + orderId, synthetic ? "SYNTHETIC" : "PORTONE", synthetic);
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
    @DisplayName("⑥ 합성 주문은 진짜 주문과 똑같이 분개하되 돈 들어온 곳은 1100-SYNTHETIC — 매출 보고는 합성 몫을 따로 준다")
    void syntheticOrderIsBookedApartFromRealMoney() {
        // P0 에서는 두 주문이 같은 1100-PORTONE 에 190 으로 쌓이고, 순매출 200 에서 합성을 뺄 방법이 없었다 — P1-4 에서 뒤집었다.
        // [JA] P0 では二つの注文が同じ 1100-PORTONE に 190 で積まれ、純売上 200 から合成を引く方法が無かった — P1-4 で反転した。
        long real = 987670001L;
        long synthetic = 987670002L;
        insertPaidOrder(real, REAL_CUSTOMER);
        insertPaidOrder(synthetic, SYNTHETIC_CUSTOMER);
        payAndDeliver(real);
        payAndDeliver(synthetic);

        assertThat(accountTotal("1100-PORTONE", real, synthetic))
                .as("PG 정산 대사(P3)에는 진짜 돈만").isEqualByComparingTo("95");
        assertThat(accountTotal("1100-SYNTHETIC", real, synthetic)).isEqualByComparingTo("95");
        assertThat(accountTotal("4100", real, synthetic))
                .as("분개는 똑같다 — 원장의 균형 · 멱등을 합성 주문으로도 매일 본다").isEqualByComparingTo("200");

        java.util.Map<String, Object> revenue = reconciliation.accountBalances().stream()
                .filter(r -> "4100".equals(r.get("code"))).findFirst().orElseThrow();
        BigDecimal balance = (BigDecimal) revenue.get("balance");
        BigDecimal syntheticPart = (BigDecimal) revenue.get("synthetic_balance");
        assertThat(syntheticPart).as("합성 몫 — 다른 시험의 주문이 섞여도 합성은 이 한 건뿐이다").isEqualByComparingTo("100");
        assertThat(balance.subtract(syntheticPart)).as("손님 매출 = 잔액 − 합성 몫")
                .isEqualByComparingTo(accountTotal("4100", real).add(otherRealRevenue(real, synthetic)));
        java.util.Map<String, Object> portone = reconciliation.accountBalances().stream()
                .filter(r -> "1100-PORTONE".equals(r.get("code"))).findFirst().orElseThrow();
        assertThat((BigDecimal) portone.get("synthetic_balance")).isEqualByComparingTo("0");

        // 대사는 주문 행의 상태와 원장을 맞춰 본다 — 이 시험은 원장만 직접 불렀으므로 배송 완료를 행에도 적는다. ／ [JA] 突合は注文行の状態と元帳を照らす — このテストは元帳だけ直接呼んだので配送完了を行にも書く
        jdbc.update("UPDATE orders.orders SET order_status = 'DELIVERED' WHERE order_id IN (?, ?)", real, synthetic);
        assertThat(jdbc.queryForList(LedgerReconciliation.MISMATCHES, 10_000)).extracting(r -> ((Number) r.get("order_id")).longValue())
                .as("합성 주문도 매일 대사(1100-% · 선수금)가 맞는다").doesNotContain(real, synthetic);
    }

    /** 이 시험 밖의 주문이 4100 에 남긴 잔액(컨텍스트 · DB 를 다른 시험과 함께 쓸 때). ／ [JA] このテスト以外の注文が 4100 に残した残高 */
    private BigDecimal otherRealRevenue(long... mine) {
        String in = java.util.Arrays.stream(mine).mapToObj(Long::toString).collect(java.util.stream.Collectors.joining(","));
        return jdbc.queryForObject("SELECT coalesce(sum(balance), 0) FROM orders.ledger_balance_by_order"
                + " WHERE account_code = '4100' AND order_id NOT IN (" + in + ")", BigDecimal.class);
    }

    @Test
    @DisplayName("⑦ 구매 집계(등급 · PURCHASED 세그먼트의 입력)는 합성 손님을 세지 않는다 — 진짜 손님은 그대로")
    void syntheticCustomerIsNotAPurchaser() {
        // P0 에서는 합성 손님(9001)이 진짜 구매자와 함께 나왔다 — P1-4 에서 뒤집었다(orders.synthetic 을 읽는다).
        // [JA] P0 では合成顧客が本物の購入者と一緒に出た — P1-4 で反転した。
        insertPaidOrder(987670011L, REAL_CUSTOMER);
        insertPaidOrder(987670012L, SYNTHETIC_CUSTOMER);

        List<PurchaseStatDto> stats = purchaseStats.recentStats(3, null, 100);

        assertThat(stats).extracting(PurchaseStatDto::customerId)
                .contains(REAL_CUSTOMER).doesNotContain(SYNTHETIC_CUSTOMER);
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
