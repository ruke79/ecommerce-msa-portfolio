package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.springframework.transaction.IllegalTransactionStateException;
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
 * 복식부기 원장(V31) — 실제 PostgreSQL · 스프링 트랜잭션에서. §4-3 의 주문 하나가 닫히고, 같은 키는 한 번, 트랜잭션 밖 호출 ·
 * 균형이 깨진 거래 · 고치기 · 지우기는 거절된다.
 *
 * <p>[JA] 複式簿記の元帳 — 本物の PostgreSQL とトランザクションで。§4-3 の注文一つが閉じ、同じキーは一度、トランザクション外の呼び出し ·
 * 貸借の合わない取引 · 更新 · 削除は拒否される。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("복식부기 원장 (V31, PostgreSQL · 트랜잭션)")
class OrderLedgerIntegrationTest {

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

    @Autowired
    private OrderLedger ledger;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    private boolean inTx(java.util.function.Supplier<Boolean> work) {
        return Boolean.TRUE.equals(tx().execute(s -> work.get()));
    }

    /** 상품 100 + 배송 5 − 쿠폰 10 = 95, 포트원. [JA] 商品 100 + 配送 5 − クーポン 10 = 95。 */
    private void insertOrder(long orderId, String tracking) {
        jdbc.update("INSERT INTO orders.orders (order_id, customer_id, tracking_id, order_status, payment_method, shipping_price,"
                + " total_before_discount, total, currency, charged_amount, version, created_at, provider_payment_id, payment_provider)"
                + " VALUES (?, 7, ?, 'PAID', 'portone', 5, 105, 95, 'USD', 95, 0, now(), ?, 'PORTONE')",
                orderId, tracking, "imp_" + orderId);
    }

    private Map<String, BigDecimal> balances(long orderId) {
        return jdbc.queryForList("SELECT account_code, balance FROM orders.ledger_balance_by_order WHERE order_id = ?", orderId)
                .stream().collect(Collectors.toMap(r -> (String) r.get("account_code"), r -> (BigDecimal) r.get("balance")));
    }

    @Test
    @DisplayName("🔴 §4-3 — 결제 95 → 배송 전 환불 30 → 배송 완료: PG 미수금 65 · 선수금 0 · 순매출 65, 같은 키는 한 번")
    void orderLifecycleCloses() {
        long orderId = 987660001L;
        insertOrder(orderId, "trk-ledger-1");

        assertThat(inTx(() -> ledger.paid(orderRepository.findById(orderId).orElseThrow()))).isTrue();
        assertThat(inTx(() -> ledger.paid(orderRepository.findById(orderId).orElseThrow())))
                .as("웹훅 재전달 — 같은 키는 한 번").isFalse();

        tx().executeWithoutResult(s -> {
            Order order = orderRepository.findById(orderId).orElseThrow();
            OrderRefund refund = OrderRefund.builder().order(order).refundRef("re_1")
                    .amount(new BigDecimal("30")).chargedAmount(new BigDecimal("30")).currency("USD").build();
            order.getRefunds().add(refund);
            order.setRefundedAmount(new BigDecimal("30"));
            orderRepository.saveAndFlush(order);
            // 운영 코드처럼 저장 전에 만든 객체를 넘긴다 — merge 는 복사본을 저장해 이 객체에는 id 가 없다(원장이 저장된 것을 찾는다).
            // [JA] 本番コードと同じく保存前に作ったオブジェクトを渡す — merge はコピーを保存し、このオブジェクトには id がない(元帳が保存済みのものを探す)。
            assertThat(refund.getOrderRefundId()).as("merge 의 복사본 — 원래 객체는 id 가 비어 있다").isNull();
            assertThat(ledger.refunded(order, refund)).isTrue();
        });
        assertThat(inTx(() -> ledger.delivered(orderRepository.findById(orderId).orElseThrow()))).isTrue();

        Map<String, BigDecimal> b = balances(orderId);
        assertThat(b.get("1100-PORTONE")).isEqualByComparingTo("65");
        assertThat(b.get("2100")).isEqualByComparingTo("0");
        assertThat(b.get("4100")).isEqualByComparingTo("66.67");
        assertThat(b.get("4200")).isEqualByComparingTo("5");
        assertThat(b.get("4900")).isEqualByComparingTo("6.67");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction WHERE order_id = ?", Integer.class, orderId))
                .isEqualTo(3);
    }

    @Test
    @DisplayName("🔒 트랜잭션 밖에서 부르면 바로 실패한다(MANDATORY) — 주문 저장과 원장이 갈리지 않는다")
    void outsideTransactionFails() {
        long orderId = 987660002L;
        insertOrder(orderId, "trk-ledger-2");
        Order order = tx().execute(s -> orderRepository.findById(orderId).orElseThrow());

        assertThatThrownBy(() -> ledger.paid(order)).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(balances(orderId)).isEmpty();
    }

    @Test
    @DisplayName("결제 분개가 없는 주문(원장 전 결제)의 환불 · 매출 인식은 건너뛴다 — 채우기가 처음부터 만든다")
    void ordersWithoutPaymentEntryAreLeftForBackfill() {
        long orderId = 987660003L;
        insertOrder(orderId, "trk-ledger-3");

        assertThat(inTx(() -> ledger.delivered(orderRepository.findById(orderId).orElseThrow()))).isFalse();
        assertThat(balances(orderId)).isEmpty();
    }

    @Test
    @DisplayName("🔒 DB 가 막는다 — 균형이 깨진 거래는 커밋에서 거절, 고치기 · 지우기는 거절")
    void databaseEnforcesBalanceAndAppendOnly() {
        assertThatThrownBy(() -> tx().executeWithoutResult(s -> {
            Long id = jdbc.queryForObject("INSERT INTO orders.ledger_transaction (source_key, kind, currency, occurred_at)"
                    + " VALUES ('test:unbalanced', 'PAYMENT', 'USD', now()) RETURNING transaction_id", Long.class);
            jdbc.update("INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount) VALUES (?, '1110', 'D', 10)", id);
            jdbc.update("INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount) VALUES (?, '2100', 'C', 9)", id);
        })).hasStackTraceContaining("not balanced");
        assertThatThrownBy(() -> tx().executeWithoutResult(s -> jdbc.queryForObject(
                "INSERT INTO orders.ledger_transaction (source_key, kind, currency, occurred_at)"
                        + " VALUES ('test:empty', 'PAYMENT', 'USD', now()) RETURNING transaction_id", Long.class)))
                .hasStackTraceContaining("not balanced");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders.ledger_transaction WHERE source_key LIKE 'test:%'", Integer.class))
                .isZero();

        long orderId = 987660004L;
        insertOrder(orderId, "trk-ledger-4");
        inTx(() -> ledger.paid(orderRepository.findById(orderId).orElseThrow()));
        assertThatThrownBy(() -> jdbc.update("UPDATE orders.ledger_entry SET amount = 1 WHERE transaction_id IN"
                + " (SELECT transaction_id FROM orders.ledger_transaction WHERE order_id = ?)", orderId))
                .hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM orders.ledger_transaction WHERE order_id = ?", orderId))
                .hasStackTraceContaining("append-only");
    }
}
