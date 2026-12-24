package com.project.order_service.payment.synthetic;

import java.math.BigDecimal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.project.common.constants.PaymentProvider;
import com.project.order_service.payment.PaymentVerificationException;
import com.project.order_service.payment.RefundResult;
import com.project.order_service.payment.RefundingGateway;
import com.project.order_service.payment.VerifiedPayment;

import lombok.extern.slf4j.Slf4j;

/**
 * 합성 고객 여정(docs/133 §5-2)의 결제 — 물어볼 바깥 제공자가 없고 <b>돈이 움직이지 않는다</b>.
 *
 * <p>결제 확인은 늘 성공 · 환불도 늘 받아들인다. 그래서 진짜 카드 결제와 같은 길({@code recordPayment} → 원장 → pay-service → 사가 ·
 * 셀프 환불)을 그대로 탄다 — 매일 그 길이 운영에서 도는지 보는 것이 목적이다.
 *
 * <p>이 게이트웨이가 위험한 까닭은 "늘 성공" 이다. 진짜 주문에 붙으면 돈 없이 주문이 결제된다. 막는 곳은 여기가 아니라
 * {@link SyntheticPayments#requireMatch} 다(합성 주문에만 · 합성 주문은 이 제공자만) — 결제 기록의 공통 규칙에 있어 어느 경로로 와도 거친다.
 * 여기서는 스위치({@code SYNTHETIC_JOURNEY_ENABLED})가 꺼져 있으면 확인을 거절하고, 결제 참조가 어느 주문의 것인지 돌려준다.
 *
 * <p>[JA] 合成顧客の旅(docs/133 §5-2)の決済 — 問い合わせる外部の提供者がなく<b>お金は動かない</b>。確認も返金も常に成功するので、
 * 本物のカード決済と同じ道をそのまま通る。危険なのは「常に成功」で、本物の注文に付けば支払いなしに注文が決済される —
 * 止めるのは {@link SyntheticPayments#requireMatch}(合成注文にだけ · 合成注文はこの提供者だけ)。スイッチが切れていれば確認を拒否する。
 */
@Slf4j
@Component
public class SyntheticPaymentGateway implements RefundingGateway {

    private final boolean enabled;

    public SyntheticPaymentGateway(@Value("${SYNTHETIC_JOURNEY_ENABLED:false}") boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    public PaymentProvider provider() {
        return PaymentProvider.SYNTHETIC;
    }

    /**
     * 금액은 돌려주지 않는다(null — 대조할 바깥 값이 없다). 대신 참조에서 주문 참조를 꺼내 돌려준다 — {@code recordPayment} 가 그
     * 주문의 것인지 대조하므로, 한 주문의 참조를 다른 주문에 붙일 수 없다.
     * [JA] 金額は返さない(照合する外部の値がない)。参照から注文参照を取り出して返す — recordPayment がその注文のものか照合する。
     */
    @Override
    public VerifiedPayment verify(String providerPaymentId) {
        if (!enabled) {
            throw new PaymentVerificationException("지원하지 않는 결제수단입니다: " + PaymentProvider.SYNTHETIC);
        }
        String trackingId = SyntheticPayments.trackingIdOf(providerPaymentId);
        if (trackingId == null) {
            throw new PaymentVerificationException("지원하지 않는 결제수단입니다: " + PaymentProvider.SYNTHETIC);
        }
        return new VerifiedPayment(PaymentProvider.SYNTHETIC, providerPaymentId, true, "SYNTHETIC", null, null, trackingId);
    }

    /** 돈이 나간 적이 없으니 돌려줄 것도 없다 — 받아들였다고 답하고 참조는 환불 키에서 만든다(부분 환불마다 다르다). */
    // [JA] お金が出ていないので返すものもない — 受け付けたと答え、参照は返金キーから作る。
    @Override
    public RefundResult refund(String providerPaymentId, BigDecimal amount, String currency, String reason,
            String refundKey) {
        String ref = "synthetic-refund-" + (refundKey == null || refundKey.isBlank() ? providerPaymentId : refundKey);
        log.info("합성 결제 환불 기록: paymentRef={} amount={} {} ref={}", providerPaymentId, amount, currency, ref);
        return new RefundResult(PaymentProvider.SYNTHETIC, ref, true, "SYNTHETIC", amount, currency);
    }
}
