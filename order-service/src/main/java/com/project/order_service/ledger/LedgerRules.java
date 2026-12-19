package com.project.order_service.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

import com.project.order_service.model.Order;
import com.project.order_service.model.OrderRefund;

/**
 * 사건마다 분개를 만드는 규칙(docs/127 §4-2) — 순수 함수. 금액은 다시 계산하지 않고 주문 · 환불이 저장한 값을 그대로 쓴다.
 *
 * <ul>
 *   <li>결제(E1 · E2 · E2'): 차변 돈이 들어온 곳 {@code T} / 대변 선수금 {@code T}</li>
 *   <li>환불(E4 · E5 · E6 · E7): 차변 선수금(매출 인식 전) 또는 매출 환입(뒤) {@code r} / 대변 돈이 들어온 곳 {@code r}</li>
 *   <li>매출 인식(E3, 배송 완료): 차변 선수금 {@code T − 환불액} · 매출 할인 / 대변 상품 매출 · 배송비 수익 —
 *       배송비를 먼저, 남은 순상품분을 원래 비율(상품 {@code M} : 순상품 {@code T − S})로 되돌려 상품 · 할인을 나눈다(§8 ④)</li>
 * </ul>
 * 돈이 0 이면(쿠폰이 전부 덮은 주문 · 이미 전부 환불된 주문) 거래를 만들지 않는다 — {@code null}.
 *
 * <p>[JA] 出来事ごとに仕訳を作るルール(docs/127 §4-2) — 純粋関数。金額は計算し直さず注文 · 返金が保存した値を使う。売上認識は配送料が先、
 * 残りの純商品分を元の比率で商品 · 割引に戻す。お金が 0 なら取引を作らない(null)。
 */
public final class LedgerRules {

    static final int SCALE = 2;

    private LedgerRules() {
    }

    /** 결제 확인. [JA] 決済確認。 */
    public static LedgerTransaction payment(Order order, String storeCurrency) {
        BigDecimal total = amount(order.getTotal());
        if (total.signum() <= 0) {
            return null;
        }
        String cash = LedgerAccounts.cash(order.getPaymentProvider());
        return new LedgerTransaction(paymentKey(order.getOrderId()), "PAYMENT", order.getOrderId(), storeCurrency, List.of(
                LedgerLine.debit(cash, total).charged(order.getChargedAmount(), order.getCurrency(), order.getFxRate()),
                LedgerLine.credit(LedgerAccounts.DEFERRED_REVENUE, total)));
    }

    /**
     * 환불 한 건. {@code recognized} — 이 주문의 매출이 이미 인식됐는가(배송 완료 뒤 환불 = 반품).
     * [JA] 返金一件。recognized — この注文の売上が既に認識されたか(配送完了後の返金 = 返品)。
     */
    public static LedgerTransaction refund(Order order, OrderRefund refund, boolean recognized, String storeCurrency) {
        if (refund.getOrderRefundId() == null) {
            throw new IllegalStateException("저장 전 환불은 분개할 수 없다(멱등 키가 환불 id) — 저장 뒤에 부를 것: orderId=" + order.getOrderId());
        }
        BigDecimal amount = amount(refund.getAmount());
        if (amount.signum() <= 0) {
            return null;
        }
        String debit = recognized ? LedgerAccounts.SALES_RETURNS : LedgerAccounts.DEFERRED_REVENUE;
        String cash = LedgerAccounts.cash(order.getPaymentProvider());
        return new LedgerTransaction("refund:" + refund.getOrderRefundId(), "REFUND", order.getOrderId(), storeCurrency, List.of(
                LedgerLine.debit(debit, amount),
                LedgerLine.credit(cash, amount).charged(refund.getChargedAmount(), refund.getCurrency(), order.getFxRate())));
    }

    /** 매출 인식(배송 완료) — 지금까지의 환불을 뺀 나머지. [JA] 売上認識(配送完了)— ここまでの返金を引いた残り。 */
    public static LedgerTransaction recognize(Order order, String storeCurrency) {
        return recognize(order, order.getRefundedAmount(), storeCurrency);
    }

    /**
     * 매출 인식 — {@code refundedBefore} 는 <b>배송 완료 시점까지</b>의 환불액. 실시간 분개는 그 순간의 누적 환불액이 곧 그 값이지만,
     * 채우기(P1-1)는 배송 뒤 반품까지 끝난 주문을 다루므로 지금의 누적액을 쓰면 반품이 두 번 빠진다(인식에서 한 번 · 매출 환입에서 한 번).
     * [JA] 売上認識 — refundedBefore は<b>配送完了時点まで</b>の返金額。埋め戻しは返品まで済んだ注文を扱うので、今の累計を使うと返品が二度引かれる。
     */
    public static LedgerTransaction recognize(Order order, BigDecimal refundedBefore, String storeCurrency) {
        BigDecimal total = amount(order.getTotal());
        BigDecimal remaining = total.subtract(amount(refundedBefore));
        if (remaining.signum() <= 0) {
            return null;
        }
        BigDecimal shipping = amount(order.getShippingPrice()).max(BigDecimal.ZERO).min(remaining);
        BigDecimal netMerchandise = remaining.subtract(shipping);
        BigDecimal merchandise = netMerchandise;
        BigDecimal discount = BigDecimal.ZERO;
        BigDecimal grossMerchandise = amount(order.getTotalBeforeDiscount()).subtract(amount(order.getShippingPrice()));
        BigDecimal originalNet = total.subtract(amount(order.getShippingPrice()));
        if (netMerchandise.signum() > 0 && originalNet.signum() > 0 && grossMerchandise.compareTo(originalNet) > 0) {
            merchandise = netMerchandise.multiply(grossMerchandise).divide(originalNet, SCALE, RoundingMode.HALF_UP);
            discount = merchandise.subtract(netMerchandise);
        }
        List<LedgerLine> lines = new ArrayList<>(4);
        lines.add(LedgerLine.debit(LedgerAccounts.DEFERRED_REVENUE, remaining));
        if (discount.signum() > 0) {
            lines.add(LedgerLine.debit(LedgerAccounts.SALES_DISCOUNT, discount));
        }
        if (merchandise.signum() > 0) {
            lines.add(LedgerLine.credit(LedgerAccounts.MERCHANDISE_REVENUE, merchandise));
        }
        if (shipping.signum() > 0) {
            lines.add(LedgerLine.credit(LedgerAccounts.SHIPPING_REVENUE, shipping));
        }
        return new LedgerTransaction(recognitionKey(order.getOrderId()), "RECOGNIZE", order.getOrderId(), storeCurrency, lines);
    }

    /**
     * 환불 행이 없는 옛 환불(V9 이전 — 누적 환불액만 남았다)의 차액 한 건. 키는 주문마다 하나({@code refund:legacy:<주문>}).
     * [JA] 返金行のない古い返金(V9 以前 — 累計だけが残った)の差額一件。キーは注文ごとに一つ。
     */
    public static LedgerTransaction legacyRefund(Order order, BigDecimal amount, boolean recognized, String storeCurrency) {
        BigDecimal value = amount(amount);
        if (value.signum() <= 0) {
            return null;
        }
        String debit = recognized ? LedgerAccounts.SALES_RETURNS : LedgerAccounts.DEFERRED_REVENUE;
        String cash = LedgerAccounts.cash(order.getPaymentProvider());
        return new LedgerTransaction(legacyRefundKey(requireId(order.getOrderId())), "REFUND", order.getOrderId(), storeCurrency, List.of(
                LedgerLine.debit(debit, value),
                LedgerLine.credit(cash, value)));
    }

    public static String legacyRefundKey(Long orderId) {
        return "refund:legacy:" + requireId(orderId);
    }

    public static String paymentKey(Long orderId) {
        return "pay:" + requireId(orderId);
    }

    public static String recognitionKey(Long orderId) {
        return "deliver:" + requireId(orderId);
    }

    private static Long requireId(Long orderId) {
        if (orderId == null) {
            throw new IllegalStateException("저장 전 주문은 분개할 수 없다(멱등 키가 주문 id)");
        }
        return orderId;
    }

    private static BigDecimal amount(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(SCALE, RoundingMode.HALF_UP);
    }

}
