package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.order_service.model.Order;
import com.project.order_service.model.OrderRefund;
import com.project.order_service.repository.jpa.OrderRepository;

/**
 * 원장 이전 주문 채우기(docs/127 P1-1) — 옛 모양의 주문(결제만 · 배송 전 환불 · 배송 뒤 반품 · V9 이전 전액 환불 · 미결제 · 제공자 없음)을
 * SQL 로 심고, 채우기 → 대사({@link LedgerReconciliation}) 어긋남 0 · 다시 돌려도 그대로 · 원래 시각 · 채운 뒤 실시간 분개가 이어진다.
 *
 * <p>[JA] 元帳以前の注文の埋め戻し — 古い形の注文を SQL で入れ、埋め戻し → 照合のずれ 0 · 二度目も同じ · 元の時刻 · 埋めた後に
 * リアルタイムの仕訳が続く。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("원장 채우기 P1-1 (PostgreSQL) — 채운 뒤 대사 0")
class LedgerBackfillIntegrationTest {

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
        registry.add("ledger.backfill.enabled", () -> true);
        registry.add("ledger.backfill.initial-delay-ms", () -> 3_600_000);
        registry.add("ledger.backfill.batch-size", () -> 2);   // 여러 묶음을 돌게 [JA] 複数のバッチを回るように
    }

    @Autowired
    private LedgerBackfillJob job;

    @Autowired
    private LedgerReconciliation reconciliation;

    @Autowired
    private OrderLedger ledger;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private static final long BASE = 987770000L;

    /** 상품 100 + 배송 5 − 쿠폰 10 = 95. [JA] 商品 100 + 配送 5 − クーポン 10 = 95。 */
    private void order(long id, String status, String provider, String paidAt, String deliveredAt, String refunded, String refundedAt) {
        jdbc.update("INSERT INTO orders.orders (order_id, customer_id, tracking_id, order_status, payment_method, shipping_price,"
                + " total_before_discount, total, currency, charged_amount, version, created_at, provider_payment_id, payment_provider,"
                + " paid_created_at, delivered_created_at, refunded_amount, refunded_at)"
                + " VALUES (?, 7, ?, ?, 'card', 5, 105, 95, 'USD', 95, 0, '2026-06-01 09:00', ?, ?,"
                + " ?::timestamp, ?::timestamp, ?::numeric, ?::timestamp)",
                id, "trk-bf-" + id, status, "pp_" + id, provider, paidAt, deliveredAt, refunded, refundedAt);
    }

    private void refund(long id, long orderId, String amount, String at) {
        jdbc.update("INSERT INTO orders.order_refund (order_refund_id, order_id, refund_ref, amount, charged_amount, currency, version, created_at)"
                + " VALUES (?, ?, ?, ?::numeric, ?::numeric, 'USD', 0, ?::timestamp)", id, orderId, "re_" + id, amount, amount, at);
    }

    private Map<String, BigDecimal> balances(long orderId) {
        return jdbc.queryForList("SELECT account_code, balance FROM orders.ledger_balance_by_order WHERE order_id = ?", orderId)
                .stream().collect(Collectors.toMap(r -> (String) r.get("account_code"), r -> (BigDecimal) r.get("balance")));
    }

    private java.util.List<Long> mismatchIds() {
        return reconciliation.mismatches(1000).stream().map(LedgerReconciliation.Mismatch::orderId)
                .filter(id -> id >= BASE && id < BASE + 100).toList();
    }

    @Test
    @DisplayName("🔴 옛 주문 여섯 — 채우기 전 대사에 다섯이 걸리고, 채운 뒤 0(제공자 없는 하나만 남는다) · 다시 돌려도 그대로")
    void backfillClosesReconciliation() {
        long paidOnly = BASE + 1, returned = BASE + 2, legacy = BASE + 3, unpaid = BASE + 4, noProvider = BASE + 5, refundedRows = BASE + 6;
        order(paidOnly, "PAID", "PORTONE", "2026-06-01 09:05", null, "0", null);
        // 배송 전 30 환불 → 배송 완료 → 반품 20
        // [JA] 配送前に 30 返金 → 配送完了 → 返品 20
        order(returned, "DELIVERED", "STRIPE", "2026-06-02 10:00", "2026-06-05 12:00", "50", "2026-06-07 08:00");
        refund(BASE + 51, returned, "30", "2026-06-03 11:00");
        refund(BASE + 52, returned, "20", "2026-06-07 08:00");
        // V9 이전 전액 환불 — 환불 행 없이 누적액만(V9 가 total 로 채웠다), 결제 시각도 비었다
        // [JA] V9 以前の全額返金 — 返金行なしで累計額だけ(V9 が total で埋めた)、決済時刻も空
        order(legacy, "REFUNDED", "PAYPAL", null, null, "95", "2026-06-01 10:00");
        order(unpaid, "NOT_PROCESSED", "PORTONE", null, null, "0", null);
        order(noProvider, "PAID", null, "2026-06-01 09:30", null, "0", null);
        // 환불 행 둘로 전액
        // [JA] 返金行二つで全額
        order(refundedRows, "REFUNDED", "PORTONE", "2026-06-01 10:00", null, "95", "2026-06-02 10:00");
        refund(BASE + 61, refundedRows, "45", "2026-06-01 12:00");
        refund(BASE + 62, refundedRows, "50", "2026-06-02 10:00");

        assertThat(mismatchIds()).as("채우기 전 — 돈이 오간 주문은 모두 '원장 없음'(전액 환불돼 순액이 0 인 것도)")
                .containsExactlyInAnyOrder(paidOnly, returned, legacy, noProvider, refundedRows);

        Map<OrderLedger.Backfill, Integer> first = job.runOnce();
        assertThat(first.get(OrderLedger.Backfill.FILLED)).isGreaterThanOrEqualTo(4);

        assertThat(mismatchIds()).as("채운 뒤 — 제공자 없는 주문만 '원장 없음' 으로 남는다").containsExactly(noProvider);
        assertThat(balances(unpaid)).as("미결제는 손대지 않는다").isEmpty();

        assertThat(balances(paidOnly)).containsEntry("1100-PORTONE", new BigDecimal("95.00")).containsEntry("2100", new BigDecimal("95.00"));
        Map<String, BigDecimal> r = balances(returned);
        assertThat(r.get("1100-STRIPE")).as("95 − 30 − 20").isEqualByComparingTo("45");
        assertThat(r.get("2100")).as("배송 완료 — 선수금 0").isEqualByComparingTo("0");
        assertThat(r.get("4200")).as("배송비 5").isEqualByComparingTo("5");
        assertThat(r.get("4100").subtract(r.get("4900"))).as("순상품 매출 = 95 − 30 − 5 = 60 (반품은 매출에서 한 번만)").isEqualByComparingTo("60");
        assertThat(r.get("4950")).as("배송 뒤 반품은 매출 환입").isEqualByComparingTo("20");
        assertThat(balances(legacy).get("1100-PAYPAL")).isEqualByComparingTo("0");
        assertThat(balances(refundedRows).get("2100")).isEqualByComparingTo("0");

        assertThat(jdbc.queryForObject("SELECT occurred_at AT TIME ZONE 'UTC' FROM orders.ledger_transaction WHERE source_key = ?",
                java.time.LocalDateTime.class, "deliver:" + returned)).as("원래 시각(배송 완료)").isEqualTo("2026-06-05T12:00");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction WHERE order_id = ? AND kind <> 'BACKFILL'",
                Integer.class, returned)).as("채운 거래는 모두 BACKFILL").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction WHERE source_key = ?", Integer.class,
                "refund:legacy:" + legacy)).isEqualTo(1);

        long rows = jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction", Long.class);
        Map<OrderLedger.Backfill, Integer> second = job.runOnce();
        assertThat(second.getOrDefault(OrderLedger.Backfill.FILLED, 0)).as("다시 돌려도 채울 것이 없다").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction", Long.class)).isEqualTo(rows);
    }

    @Test
    @DisplayName("채운 주문의 새 환불은 실시간 분개로 이어진다 — 채우기 전에는 건너뛰던 것")
    void liveRefundAfterBackfill() {
        long id = BASE + 21;
        order(id, "PAID", "PORTONE", "2026-06-01 09:05", null, "0", null);
        job.runOnce();

        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            Order o = orderRepository.findById(id).orElseThrow();
            OrderRefund refund = OrderRefund.builder().order(o).refundRef("re_live").amount(new BigDecimal("10"))
                    .chargedAmount(new BigDecimal("10")).currency("USD").build();
            o.getRefunds().add(refund);
            o.setRefundedAmount(new BigDecimal("10"));
            orderRepository.saveAndFlush(o);
            assertThat(ledger.refunded(o, refund)).isTrue();
        });
        assertThat(balances(id).get("1100-PORTONE")).isEqualByComparingTo("85");
        assertThat(mismatchIds()).doesNotContain(id);
    }

    @Test
    @DisplayName("두 파드가 같은 주문을 잡아도 — 이미 채운 주문에 다시 부르면 ALREADY, 거래가 늘지 않는다")
    void backfillTwiceIsAlready() {
        long id = BASE + 31;
        order(id, "DELIVERED", "PAYPAL", "2026-06-01 09:05", "2026-06-03 09:00", "0", null);
        job.runOnce();
        long rows = jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction WHERE order_id = ?", Long.class, id);

        OrderLedger.Backfill again = new TransactionTemplate(transactionManager)
                .execute(s -> ledger.backfill(orderRepository.findById(id).orElseThrow()));

        assertThat(again).isEqualTo(OrderLedger.Backfill.ALREADY);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction WHERE order_id = ?", Long.class, id))
                .isEqualTo(rows);
    }

    @Test
    @DisplayName("🔒 실시간 환불 · 배송 완료는 주문 행을 먼저 잠근다 — 채우기가 그 행을 쥐고 있으면 기다린다(엇갈려 한쪽이 빠지지 않게)")
    void liveLedgerWaitsForOrderLock() throws Exception {
        long id = BASE + 41;
        order(id, "PAID", "PORTONE", "2026-06-01 09:05", null, "0", null);
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.queryForList("SELECT 1 FROM orders.orders WHERE order_id = ? FOR UPDATE", id);
            locked.countDown();
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        holder.start();
        assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        try {
            for (String path : java.util.List.of("delivered", "refunded")) {
                Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() ->
                        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                            jdbc.execute("SET LOCAL lock_timeout = '500ms'");
                            Order o = orderRepository.findById(id).orElseThrow();
                            if (path.equals("delivered")) {
                                ledger.delivered(o);
                            } else {
                                ledger.refunded(o, OrderRefund.builder().orderRefundId(1L).amount(BigDecimal.ONE).build());
                            }
                        }));
                assertThat(thrown).as(path + " — 잠금을 기다리다 시간 초과여야 한다(기다리지 않으면 '결제 분개 없음' 으로 그냥 지나간다)")
                        .isNotNull();
                assertThat(org.assertj.core.util.Throwables.getRootCause(thrown).getMessage()).contains("lock timeout");
            }
        } finally {
            release.countDown();
            holder.join();
        }
    }
}
