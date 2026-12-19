package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.constants.PaymentProvider;
import com.project.order_service.model.Order;
import com.project.order_service.model.OrderRefund;

/**
 * 분개 규칙(docs/127 §4) — 사건마다 균형 · 계정 · 금액. §4-3 의 예(상품 100 + 배송 5 − 쿠폰 10 = 95, 배송 전 30 환불, 배송 완료)를 그대로.
 * [JA] 仕訳ルール — 出来事ごとの貸借一致 · 勘定 · 金額。§4-3 の例をそのまま。
 */
@DisplayName("복식부기 분개 규칙 (docs/127)")
class LedgerRulesTest {

    private static Order order(String total, String beforeDiscount, String shipping, PaymentProvider provider) {
        return Order.builder().orderId(1L).customerId(7L)
                .total(new BigDecimal(total)).totalBeforeDiscount(new BigDecimal(beforeDiscount))
                .shippingPrice(new BigDecimal(shipping)).paymentProvider(provider).build();
    }

    private static OrderRefund refund(long id, String amount) {
        return OrderRefund.builder().orderRefundId(id).amount(new BigDecimal(amount)).chargedAmount(new BigDecimal(amount))
                .currency("USD").build();
    }

    /** 계정 → 부호 붙은 금액(차변 +, 대변 −). [JA] 勘定 → 符号付き金額。 */
    private static Map<String, BigDecimal> signed(LedgerTransaction tx) {
        return tx.lines().stream().collect(Collectors.toMap(LedgerLine::account,
                l -> l.side() == 'D' ? l.amount() : l.amount().negate(), BigDecimal::add));
    }

    @Test
    @DisplayName("🔴 결제 — 차변 PG 미수금(제공자) / 대변 선수금, 청구 통화는 참고 열")
    void payment() {
        Order o = order("95", "105", "5", PaymentProvider.PORTONE);
        o.setCurrency("KRW");
        o.setChargedAmount(new BigDecimal("128250"));
        o.setFxRate(new BigDecimal("1350"));

        LedgerTransaction tx = LedgerRules.payment(o, "USD");

        assertThat(tx.sourceKey()).isEqualTo("pay:1");
        assertThat(signed(tx)).containsOnlyKeys("1100-PORTONE", "2100");
        assertThat(signed(tx).get("1100-PORTONE")).isEqualByComparingTo("95");
        assertThat(signed(tx).get("2100")).isEqualByComparingTo("-95");
        assertThat(tx.lines().get(0).chargedCurrency()).isEqualTo("KRW");
        assertThat(tx.lines().get(0).chargedAmount()).isEqualByComparingTo("128250");
    }

    @Test
    @DisplayName("무통장 입금은 우리 계좌(1110)로 들어온다 · 쿠폰이 전부 덮은 주문(0)은 거래가 없다")
    void bankTransferAndZero() {
        assertThat(signed(LedgerRules.payment(order("95", "105", "5", PaymentProvider.BANK_TRANSFER), "USD")))
                .containsOnlyKeys("1110", "2100");
        assertThat(LedgerRules.payment(order("0", "105", "5", PaymentProvider.STRIPE), "USD")).isNull();
    }

    @Test
    @DisplayName("🔴 §4-3 — 배송 전 30 환불은 선수금에서, 배송 완료 때 남은 65 를 배송비 5 먼저 · 상품 66.67 · 할인 6.67 로")
    void lifecycleOfSection43() {
        Order o = order("95", "105", "5", PaymentProvider.PORTONE);

        LedgerTransaction refundTx = LedgerRules.refund(o, refund(11L, "30"), false, "USD");
        assertThat(refundTx.sourceKey()).isEqualTo("refund:11");
        assertThat(signed(refundTx).get("2100")).isEqualByComparingTo("30");
        assertThat(signed(refundTx).get("1100-PORTONE")).isEqualByComparingTo("-30");

        o.setRefundedAmount(new BigDecimal("30"));
        LedgerTransaction recognized = LedgerRules.recognize(o, "USD");
        Map<String, BigDecimal> s = signed(recognized);
        assertThat(recognized.sourceKey()).isEqualTo("deliver:1");
        assertThat(s.get("2100")).isEqualByComparingTo("65");
        assertThat(s.get("4900")).isEqualByComparingTo("6.67");
        assertThat(s.get("4100")).isEqualByComparingTo("-66.67");
        assertThat(s.get("4200")).isEqualByComparingTo("-5");
    }

    @Test
    @DisplayName("🔴 배송 완료 뒤 환불(반품)은 매출 환입(4950)에서 — 선수금이 아니다")
    void refundAfterRecognitionIsSalesReturn() {
        LedgerTransaction tx = LedgerRules.refund(order("95", "105", "5", PaymentProvider.STRIPE), refund(12L, "40"), true, "USD");
        assertThat(signed(tx)).containsOnlyKeys("4950", "1100-STRIPE");
        assertThat(signed(tx).get("4950")).isEqualByComparingTo("40");
    }

    @Test
    @DisplayName("할인 없는 주문 · 쿠폰이 상품보다 큰 주문 · 전액 환불된 주문 — 균형은 늘 맞고, 남은 돈이 없으면 인식하지 않는다")
    void recognitionEdges() {
        Map<String, BigDecimal> plain = signed(LedgerRules.recognize(order("105", "105", "5", PaymentProvider.STRIPE), "USD"));
        assertThat(plain).containsOnlyKeys("2100", "4100", "4200");
        assertThat(plain.get("4100")).isEqualByComparingTo("-100");

        Map<String, BigDecimal> coupon = signed(LedgerRules.recognize(order("3", "105", "5", PaymentProvider.STRIPE), "USD"));
        assertThat(coupon).containsOnlyKeys("2100", "4200");
        assertThat(coupon.get("4200")).isEqualByComparingTo("-3");

        Order refunded = order("95", "105", "5", PaymentProvider.STRIPE);
        refunded.setRefundedAmount(new BigDecimal("95"));
        assertThat(LedgerRules.recognize(refunded, "USD")).isNull();
    }

    @Test
    @DisplayName("반올림 — 1/3 로 나뉘는 금액도 차변 = 대변(할인이 찌꺼기를 받는다)")
    void roundingStaysBalanced() {
        Order o = order("10", "11", "1", PaymentProvider.PAYPAL);  // 상품 10 · 할인 1 · 순상품 9 [JA] 商品 10 · 割引 1 · 純商品 9
        o.setRefundedAmount(new BigDecimal("2"));                  // 남은 순상품 7 → 상품 7.78 · 할인 0.78 [JA] 残りの純商品 7 → 商品 7.78 · 割引 0.78
        LedgerTransaction tx = LedgerRules.recognize(o, "USD");
        assertThat(signed(tx).values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("0");
        assertThat(signed(tx).get("4100")).isEqualByComparingTo("-7.78");
    }

    @Test
    @DisplayName("🔒 균형이 맞지 않는 거래 · 줄이 없는 거래 · 저장 전 환불은 만들 수 없다")
    void invariants() {
        assertThatThrownBy(() -> new LedgerTransaction("x", "PAYMENT", 1L, "USD", java.util.List.of(
                LedgerLine.debit("1110", BigDecimal.TEN), LedgerLine.credit("2100", BigDecimal.ONE))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LedgerTransaction("x", "PAYMENT", 1L, "USD", java.util.List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LedgerLine.debit("1110", BigDecimal.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LedgerRules.refund(order("95", "105", "5", PaymentProvider.STRIPE),
                OrderRefund.builder().amount(BigDecimal.TEN).build(), false, "USD"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("🔴 채우기 — 매출 인식은 '배송 완료까지의 환불' 만 뺀다: 배송 뒤 반품 20 이 인식에서 또 빠지면 매출이 두 번 깎인다")
    void recognitionUsesRefundsBeforeDelivery() {
        Order o = order("95", "105", "5", PaymentProvider.PORTONE);
        o.setRefundedAmount(new BigDecimal("50"));                       // 배송 전 30 + 배송 뒤 반품 20 [JA] 配送前 30 + 配送後の返品 20
        LedgerTransaction tx = LedgerRules.recognize(o, new BigDecimal("30"), "USD");
        assertThat(signed(tx).get("2100")).as("선수금에서 꺼내는 양 = 95 − 30").isEqualByComparingTo("65");
        assertThat(signed(tx).get("4200")).isEqualByComparingTo("-5");
        assertThat(LedgerRules.recognize(o, "USD")).as("실시간 판(누적 환불)은 지금 값을 쓴다 — 45")
                .satisfies(t -> assertThat(signed(t).get("2100")).isEqualByComparingTo("45"));
    }

    @Test
    @DisplayName("옛 환불(V9 이전 — 환불 행 없이 누적액만) — 주문마다 한 키, 배송 전이면 선수금 · 뒤면 매출 환입에서")
    void legacyRefund() {
        Order o = order("95", "105", "5", PaymentProvider.PAYPAL);
        LedgerTransaction before = LedgerRules.legacyRefund(o, new BigDecimal("95"), false, "USD");
        assertThat(before.sourceKey()).isEqualTo("refund:legacy:1");
        assertThat(signed(before)).containsEntry("2100", new BigDecimal("95.00")).containsEntry("1100-PAYPAL", new BigDecimal("-95.00"));
        assertThat(signed(LedgerRules.legacyRefund(o, new BigDecimal("20"), true, "USD"))).containsKey("4950");
        assertThat(LedgerRules.legacyRefund(o, BigDecimal.ZERO, false, "USD")).isNull();
    }
}
