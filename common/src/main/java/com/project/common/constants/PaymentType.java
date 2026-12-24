package com.project.common.constants;

/**
 * 사용자가 고른 결제 수단.
 *
 * <p>"누구에게 결제를 확인하러 가는가" 는 {@link PaymentProvider} 다 — 지금은 1:1 로
 * 보이지만 같은 값이 아니다. 카드 결제를 Stripe 로 받을 수도 PayPal 로 받을 수도 있다.
 *
 * <p>[JA] 利用者が選んだ決済手段。
 * 「誰に決済を確認しに行くか」は {@link PaymentProvider} である — 今は 1:1 に見えるが同じ値ではない。カード決済を Stripe で受けることも PayPal で受けることもできる。
 */
public enum PaymentType {
    PAYPAL, STRIPE, PORTONE, CREDIT_CARD, CASH,
    /** 합성 고객 여정(docs/133 §5-2). [JA] 合成顧客の旅。 */
    SYNTHETIC
}
