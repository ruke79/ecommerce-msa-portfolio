package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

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


/**
 * 매일 대사 · 균형 점검(docs/127 P2) — 맞는 원장에서 0 으로 시작해, 일부러 어긋낸 것(주문 표 금액 바꾸기 · 줄 없는 거래 · 트리거를 끄고
 * 넣은 한쪽 줄 · 배송 완료인데 선수금이 남음)을 하나씩 찾는지, 게이지 · 관리자 API 가 같은 수를 내는지.
 *
 * <p>[JA] 毎日の照合 · 均衡点検 — 正しい元帳で 0 から始め、わざとずらしたもの(注文表の金額 · 行のない取引 · トリガーを切って入れた片側の行 ·
 * 配送完了なのに前受金が残る)を一つずつ見つけるか、ゲージ · 管理者 API が同じ数を出すか。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("원장 매일 대사 P2 (PostgreSQL) — 일부러 어긋낸 행을 찾는다")
class LedgerReconcileIntegrationTest {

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
    private LedgerBackfillJob backfill;

    @Autowired
    private LedgerReconcileJob job;

    @Autowired
    private LedgerReconciliation reconciliation;

    @Autowired
    private LedgerAdminController admin;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private static final long BASE = 987780000L;

    private void order(long id, String status, String paidAt, String deliveredAt) {
        jdbc.update("INSERT INTO orders.orders (order_id, customer_id, tracking_id, order_status, payment_method, shipping_price,"
                + " total_before_discount, total, currency, charged_amount, version, created_at, provider_payment_id, payment_provider,"
                + " paid_created_at, delivered_created_at, refunded_amount)"
                + " VALUES (?, 7, ?, ?, 'card', 5, 105, 95, 'USD', 95, 0, '2026-06-01 09:00', ?, 'STRIPE', ?::timestamp, ?::timestamp, 0)",
                id, "trk-rc-" + id, status, "pr_" + id, paidAt, deliveredAt);
    }

    /** 이 시험 주문들만 — 다른 시험이 같은 DB 에 남긴 주문은 뺀다. [JA] このテストの注文だけ。 */
    private java.util.List<Long> mine() {
        return reconciliation.mismatches(10_000).stream().map(LedgerReconciliation.Mismatch::orderId)
                .filter(id -> id >= BASE && id < BASE + 100).toList();
    }

    /** 트리거를 끄고(세션 복제 역할 — 시험 DB 의 슈퍼유저만) 날 것을 넣는다. [JA] トリガーを切って生のものを入れる。 */
    private void raw(String sql, Object... args) {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update(sql, args);
        });
    }

    @Test
    @DisplayName("🔴 맞는 원장은 0 — 금액을 바꾼 주문 · 배송 완료인데 선수금이 남은 주문 · 원장 없는 주문을 각각 찾는다")
    void findsEachKindOfMismatch() {
        long ok = BASE + 1, changed = BASE + 2, notRecognized = BASE + 3, missing = BASE + 4;
        order(ok, "DELIVERED", "2026-06-01 09:05", "2026-06-03 09:00");
        // 배송 완료 — 선수금은 0 이라 맞고, 입금 계정 금액만 다르다(금액 비교만이 잡는다)
        // [JA] 配送完了 — 前受金は 0 で合い、入金勘定の金額だけが違う(金額比較だけが捕まえる)
        order(changed, "DELIVERED", "2026-06-01 09:05", "2026-06-03 09:00");
        order(notRecognized, "PAID", "2026-06-01 09:05", null);
        backfill.runOnce();
        assertThat(mine()).as("채운 직후 — 모두 맞다").isEmpty();

        // ① 주문 표에서만 돈이 바뀌었다(원장을 거치지 않은 환불 · 금액 수정)
        // [JA] ① 注文表でだけお金が変わった(元帳を通らない返金 · 金額修正)
        jdbc.update("UPDATE orders.orders SET refunded_amount = 10 WHERE order_id = ?", changed);
        // ② 배송 완료로 바뀌었는데 매출 인식이 없다(돈 경로가 원장을 부르지 않았다)
        // [JA] ② 配送完了になったのに売上認識がない(お金の経路が元帳を呼ばなかった)
        jdbc.update("UPDATE orders.orders SET order_status = 'DELIVERED', delivered_created_at = '2026-06-04 09:00' WHERE order_id = ?", notRecognized);
        // ③ 채운 뒤 생긴 결제 주문인데 원장이 없다
        // [JA] ③ 埋めた後にできた決済済み注文なのに元帳がない
        order(missing, "PAID", "2026-06-05 09:05", null);

        java.util.Map<Long, LedgerReconciliation.Mismatch> found = reconciliation.mismatches(10_000).stream()
                .filter(m -> m.orderId() >= BASE && m.orderId() < BASE + 100)
                .collect(java.util.stream.Collectors.toMap(LedgerReconciliation.Mismatch::orderId, m -> m));
        assertThat(found.keySet()).containsExactlyInAnyOrder(changed, notRecognized, missing);
        assertThat(found.get(changed).expected()).isEqualByComparingTo("85");
        assertThat(found.get(changed).cash()).isEqualByComparingTo("95");
        assertThat(found.get(notRecognized).delivered()).isTrue();
        assertThat(found.get(notRecognized).deferred()).isEqualByComparingTo("95");
        assertThat(found.get(missing).missing()).isTrue();
    }

    @Test
    @DisplayName("🔴 균형 점검 — 줄 없는 거래 · 트리거를 끄고 넣은 한쪽 줄을 찾고, 게이지 · 관리자 API 가 같은 수를 낸다")
    void balanceCheckFindsTamperedRows() {
        job.run();
        double before = job.unbalanced();
        assertThat(before).as("기동 시험 데이터만 — 균형").isZero();
        assertThat(job.lastSuccess()).isPositive();

        // 트리거(V31 — 거래 · 줄 모두에 지연 균형 검사)가 막으므로 끄고 넣는다: 줄 없는 거래 · 한쪽 줄만 있는 거래
        // [JA] トリガー(V31 — 取引 · 行の両方に遅延均衡検査)が防ぐので切って入れる: 行のない取引 · 片側の行だけの取引
        raw("INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at)"
                + " VALUES ('test:empty', 'REVERSAL', ?, 'USD', now())", BASE + 50);
        raw("INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at)"
                + " VALUES ('test:oneside', 'REVERSAL', ?, 'USD', now())", BASE + 51);
        long tx = jdbc.queryForObject("SELECT transaction_id FROM orders.ledger_transaction WHERE source_key = 'test:oneside'", Long.class);
        raw("INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount) VALUES (?, '1110', 'D', 7)", tx);

        LedgerReconciliation.Balance b = reconciliation.balance();
        assertThat(b.empty()).isEqualTo(1);
        assertThat(b.unbalanced()).isEqualTo(1);
        assertThat(b.debit().subtract(b.credit())).isEqualByComparingTo("7");
        assertThat(b.problems()).as("빈 거래 1 + 한쪽 줄 1 + 전체 합 다름 1").isEqualTo(3);

        job.run();
        assertThat(job.unbalanced()).isEqualTo(3);

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> body = (java.util.Map<String, Object>) admin.reconcile("ADMIN").getBody();
        assertThat(((LedgerReconciliation.Balance) body.get("balance")).problems()).isEqualTo(3);
        assertThat(admin.reconcile("USER").getStatusCode().value()).isEqualTo(403);
        assertThat(admin.accounts(null).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("관리자 조회 — 계정 잔액은 정상 쪽이 양수(선수금 · 매출도 +), 주문 분개는 시간 순")
    void adminViews() {
        long id = BASE + 61;
        order(id, "DELIVERED", "2026-06-01 09:05", "2026-06-03 09:00");
        backfill.runOnce();

        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> rows = (java.util.List<java.util.Map<String, Object>>) admin.order(id, "ROLE_ADMIN").getBody();
        assertThat(rows).extracting(r -> r.get("source_key")).startsWith("pay:" + id).contains("deliver:" + id);
        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> accounts = (java.util.List<java.util.Map<String, Object>>) admin.accounts("ADMIN").getBody();
        java.util.Map<Object, Object> bal = accounts.stream().collect(java.util.stream.Collectors.toMap(r -> r.get("code"), r -> r.get("balance")));
        assertThat((BigDecimal) bal.get("4200")).as("배송비 수익은 대변 정상 — 양수").isPositive();
        assertThat((BigDecimal) bal.get("1100-STRIPE")).as("PG 미수금은 차변 정상 — 양수").isPositive();
    }
}
