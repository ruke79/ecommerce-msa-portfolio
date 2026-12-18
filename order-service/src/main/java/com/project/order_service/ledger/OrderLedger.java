package com.project.order_service.ledger;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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
        if (!hasPayment(order)) {
            log.info("원장 — 결제 분개가 없는 주문의 매출 인식은 채우기에 맡긴다: orderId={}", order.getOrderId());
            return false;
        }
        return post(LedgerRules.recognize(order, storeCurrency()));
    }

    private boolean hasPayment(Order order) {
        return order.getOrderId() != null && exists(LedgerRules.paymentKey(order.getOrderId()));
    }

    private boolean exists(String sourceKey) {
        return !jdbc.queryForList("SELECT 1 FROM orders.ledger_transaction WHERE source_key = ?", sourceKey).isEmpty();
    }

    private boolean post(LedgerTransaction tx) {
        if (tx == null) {
            return false;
        }
        List<Long> ids = jdbc.query("INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at)"
                + " VALUES (?, ?, ?, ?, now()) ON CONFLICT (source_key) DO NOTHING RETURNING transaction_id",
                (rs, i) -> rs.getLong(1), tx.sourceKey(), tx.kind(), tx.orderId(), tx.currency());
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
