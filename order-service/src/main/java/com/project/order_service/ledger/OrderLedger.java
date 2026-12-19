package com.project.order_service.ledger;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.project.common.constants.OrderStatus;
import com.project.order_service.model.Order;
import com.project.order_service.model.OrderRefund;
import com.project.order_service.payment.PaymentCurrencyPolicy;

import lombok.extern.slf4j.Slf4j;

/**
 * 복식부기 원장(docs/127, V31) — 돈이 움직인 <b>바로 그 트랜잭션</b>에서 분개를 쌓는다.
 *
 * <ul>
 *   <li>부르는 쪽 트랜잭션 밖에서 부르면 바로 실패한다({@link Propagation#MANDATORY}) — "주문은 바뀌었는데 원장에는 없다" 를 만들지 않는다.</li>
 *   <li>같은 멱등 키(pay:주문 · refund:환불 · deliver:주문)는 한 번만 쌓인다 — 웹훅 재전달 · 재시도.</li>
 *   <li>결제 분개가 없는 주문(원장 전에 결제된 주문)의 환불 · 매출 인식은 건너뛴다 — 그 주문은 채우기(docs/127 P1-1)가 처음부터 만든다.
 *       한 주문은 실시간 분개거나 채우기거나 둘 중 하나다.</li>
 *   <li>이 클래스와 {@code ledger} 패키지 밖에서 {@code ledger_} 표를 쓰지 않는다(가드 B-125).</li>
 * </ul>
 *
 * <p>[JA] 複式簿記の元帳 — お金が動いた<b>まさにその</b>トランザクションで仕訳を積む。呼び出し側のトランザクション外では即失敗(MANDATORY)。
 * 同じ冪等キーは一度だけ。決済仕訳のない注文(元帳以前の決済)の返金 · 売上認識は飛ばす — その注文は埋め戻しが最初から作る。
 */
@Slf4j
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class OrderLedger {

    /** 원장을 쓰지 않는다 — 생성자로 만드는 단위 테스트의 기본값. [JA] 元帳を書かない — 単体テストの既定値。 */
    public static final OrderLedger NONE = new OrderLedger(null, null) {
        @Override
        public boolean paid(Order order) {
            return false;
        }

        @Override
        public boolean refunded(Order order, OrderRefund refund) {
            return false;
        }

        @Override
        public boolean delivered(Order order) {
            return false;
        }
    };

    /** JPA 트랜잭션 관리자가 같은 커넥션을 내준다 — 주문 저장과 한 트랜잭션. [JA] JPA の同じ接続 — 注文の保存と一つのトランザクション。 */
    private final JdbcTemplate jdbc;

    private final PaymentCurrencyPolicy currencyPolicy;

    public OrderLedger(JdbcTemplate jdbc, PaymentCurrencyPolicy currencyPolicy) {
        this.jdbc = jdbc;
        this.currencyPolicy = currencyPolicy;
    }

    /** 결제 확인(카드 · PG · 가상계좌 · 무통장 입금). 쌓았으면 true. [JA] 決済確認。積んだら true。 */
    public boolean paid(Order order) {
        return post(LedgerRules.payment(order, storeCurrency()));
    }

    /** 환불 한 건 — 저장(flush) 뒤에 부른다(멱등 키가 환불 id). [JA] 返金一件 — 保存後に呼ぶ。 */
    public boolean refunded(Order order, OrderRefund refund) {
        lockOrder(order);
        if (!hasPayment(order)) {
            log.info("원장 — 결제 분개가 없는 주문의 환불은 채우기에 맡긴다: orderId={}", order.getOrderId());
            return false;
        }
        boolean recognized = exists(LedgerRules.recognitionKey(order.getOrderId()));
        return post(LedgerRules.refund(order, persisted(order, refund), recognized, storeCurrency()));
    }

    /**
     * 저장된 환불 — 이미 관리 중인 주문을 저장하면(merge) Hibernate 는 새 환불의 <b>복사본</b>을 저장하고 원래 객체에는 id 를 채우지 않는다.
     * 주문의 환불 목록에서 같은 참조 · 금액의 저장된 것을 찾는다(뒤에서부터 — 방금 더한 것).
     * [JA] 保存された返金 — 管理中の注文を保存すると(merge)Hibernate は新しい返金の<b>コピー</b>を保存し、元のオブジェクトに id を入れない。
     */
    static OrderRefund persisted(Order order, OrderRefund refund) {
        if (refund.getOrderRefundId() != null) {
            return refund;
        }
        List<OrderRefund> refunds = order.getRefunds();
        for (int i = refunds.size() - 1; i >= 0; i--) {
            OrderRefund r = refunds.get(i);
            if (r.getOrderRefundId() != null && java.util.Objects.equals(r.getRefundRef(), refund.getRefundRef())
                    && r.getAmount() != null && refund.getAmount() != null && r.getAmount().compareTo(refund.getAmount()) == 0) {
                return r;
            }
        }
        return refund;
    }

    /** 매출 인식 — 배송 완료(또는 배송 완료를 건너뛴 구매 확정). [JA] 売上認識 — 配送完了。 */
    public boolean delivered(Order order) {
        lockOrder(order);
        if (!hasPayment(order)) {
            log.info("원장 — 결제 분개가 없는 주문의 매출 인식은 채우기에 맡긴다: orderId={}", order.getOrderId());
            return false;
        }
        return post(LedgerRules.recognize(order, storeCurrency()));
    }

    /** 채우기(P1-1)의 결과. [JA] 埋め戻しの結果。 */
    public enum Backfill { FILLED, ALREADY, NOT_PAID, NO_PROVIDER }

    /** 결제가 있었다고 보는 상태 — 결제 시각이 비어 있는 옛 주문도. [JA] 決済があったとみなす状態。 */
    static final Set<OrderStatus> PAID_STATES = Set.copyOf(EnumSet.of(OrderStatus.PAID, OrderStatus.PROCESSING,
            OrderStatus.DISPATCHED, OrderStatus.DELIVERED, OrderStatus.COMPLETED));

    /**
     * 원장 이전 주문 하나를 처음부터 채운다(docs/127 P1-1) — 결제 → 배송 전 환불(선수금) → 매출 인식(그 시점까지의 환불만 뺌) →
     * 배송 뒤 환불(매출 환입), 거래마다 원래 시각 · 종류 {@code BACKFILL} · 실시간과 같은 모양의 멱등 키. 부르는 쪽이 주문 행을 잠근
     * 트랜잭션에서 부른다({@link LedgerBackfillJob}) — 실시간 환불 · 배송 완료도 같은 행을 먼저 잠그므로({@link #lockOrder}) 둘이 엇갈려
     * 한쪽이 빠지지 않는다.
     *
     * <p>[JA] 元帳以前の注文一つを最初から埋める — 決済 → 配送前の返金(前受金)→ 売上認識(その時点までの返金だけを引く)→ 配送後の返金
     * (売上戻り)。取引ごとに元の時刻 · 種類 BACKFILL · リアルタイムと同じ形の冪等キー。呼び出し側が注文行をロックしたトランザクションで。
     */
    public Backfill backfill(Order order) {
        if (hasPayment(order)) {
            return Backfill.ALREADY;
        }
        BigDecimal refunded = order.getRefundedAmount() == null ? BigDecimal.ZERO : order.getRefundedAmount();
        boolean paid = order.getPaidCreatedAt() != null || PAID_STATES.contains(order.getOrderStatus()) || refunded.signum() > 0;
        if (!paid) {
            return Backfill.NOT_PAID;
        }
        if (order.getPaymentProvider() == null) {
            log.warn("원장 채우기 — 결제 제공자가 없는 주문은 건너뛴다(대사에서 '원장 없음' 으로 남는다): orderId={}", order.getOrderId());
            return Backfill.NO_PROVIDER;
        }
        String currency = storeCurrency();
        LocalDateTime paidAt = first(order.getPaidCreatedAt(), order.getCreatedAt());
        post(LedgerRules.payment(order, currency), "BACKFILL", paidAt);

        LocalDateTime deliveredAt = order.getDeliveredCreatedAt() != null ? order.getDeliveredCreatedAt()
                : order.getCompletedAt() != null ? order.getCompletedAt()
                : (order.getOrderStatus() == OrderStatus.DELIVERED || order.getOrderStatus() == OrderStatus.COMPLETED)
                        ? first(order.getUpdatedAt(), paidAt) : null;
        BigDecimal refundedBefore = BigDecimal.ZERO;
        BigDecimal rowsTotal = BigDecimal.ZERO;
        List<OrderRefund> refunds = order.getRefunds().stream()
                .sorted(Comparator.comparing(r -> first(r.getCreatedAt(), paidAt))).toList();
        for (OrderRefund r : refunds) {
            LocalDateTime at = first(r.getCreatedAt(), paidAt);
            boolean after = deliveredAt != null && at.isAfter(deliveredAt);
            BigDecimal amount = r.getAmount() == null ? BigDecimal.ZERO : r.getAmount();
            rowsTotal = rowsTotal.add(amount);
            if (!after) {
                refundedBefore = refundedBefore.add(amount);
            }
            post(LedgerRules.refund(order, r, after, currency), "BACKFILL", at);
        }
        BigDecimal legacy = refunded.subtract(rowsTotal);
        if (legacy.signum() > 0) {
            LocalDateTime at = first(order.getRefundedAt(), first(order.getUpdatedAt(), paidAt));
            boolean after = deliveredAt != null && at.isAfter(deliveredAt);
            if (!after) {
                refundedBefore = refundedBefore.add(legacy);
            }
            post(LedgerRules.legacyRefund(order, legacy, after, currency), "BACKFILL", at);
        }
        if (deliveredAt != null) {
            post(LedgerRules.recognize(order, refundedBefore, currency), "BACKFILL", deliveredAt);
        }
        return Backfill.FILLED;
    }

    private static LocalDateTime first(LocalDateTime a, LocalDateTime b) {
        return a != null ? a : b;
    }

    /**
     * 주문 행을 잠근다 — 실시간 환불 · 배송 완료가 '결제 분개가 있나' 를 보기 전에. 채우기와 엇갈리면(채우기가 환불을 못 봤는데 실시간은
     * 채우기 전이라 건너뜀) 그 환불 · 인식이 원장에서 빠진다. 이 트랜잭션은 어차피 그 행을 고치므로 잠금을 조금 앞당길 뿐이다.
     * [JA] 注文行をロックする — リアルタイムの返金 · 配送完了が「決済仕訳があるか」を見る前に。埋め戻しとすれ違うと片方が漏れる。
     */
    private void lockOrder(Order order) {
        if (order.getOrderId() != null) {
            jdbc.queryForList("SELECT 1 FROM orders.orders WHERE order_id = ? FOR UPDATE", order.getOrderId());
        }
    }

    private boolean hasPayment(Order order) {
        return order.getOrderId() != null && exists(LedgerRules.paymentKey(order.getOrderId()));
    }

    private boolean exists(String sourceKey) {
        return !jdbc.queryForList("SELECT 1 FROM orders.ledger_transaction WHERE source_key = ?", sourceKey).isEmpty();
    }

    private boolean post(LedgerTransaction tx) {
        return post(tx, null, null);
    }

    /** {@code kind} · {@code occurredAt}(UTC) 가 null 이면 거래의 종류 · 지금. [JA] null なら取引の種類 · 現在。 */
    private boolean post(LedgerTransaction tx, String kind, LocalDateTime occurredAt) {
        if (tx == null) {
            return false;
        }
        java.time.OffsetDateTime at = occurredAt == null ? null : occurredAt.atOffset(ZoneOffset.UTC);
        List<Long> ids = jdbc.query("INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at)"
                + " VALUES (?, ?, ?, ?, coalesce(?::timestamptz, now())) ON CONFLICT (source_key) DO NOTHING RETURNING transaction_id",
                (rs, i) -> rs.getLong(1), tx.sourceKey(), kind == null ? tx.kind() : kind, tx.orderId(), tx.currency(), at);
        if (ids.isEmpty()) {
            log.debug("원장 — 이미 쌓인 거래: {}", tx.sourceKey());
            return false;
        }
        long id = ids.get(0);
        for (LedgerLine line : tx.lines()) {
            jdbc.update("INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount, charged_amount, charged_currency, fx_rate)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)", id, line.account(), String.valueOf(line.side()), line.amount(),
                    line.chargedAmount(), line.chargedCurrency(), line.fxRate());
        }
        log.info("원장 — {} orderId={} 금액={} {}", tx.sourceKey(), tx.orderId(), tx.debitTotal(), tx.currency());
        return true;
    }

    private String storeCurrency() {
        return currencyPolicy.baseCurrency();
    }
}
