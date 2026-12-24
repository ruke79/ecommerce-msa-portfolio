package com.project.order_service.payment.synthetic;

import com.project.common.constants.PaymentProvider;
import com.project.order_service.domain.exception.OrderDomainException;
import com.project.order_service.model.Order;
import com.project.order_service.payment.PaymentVerificationException;

/**
 * 합성 결제의 규칙(docs/133 §5-2) — <b>합성 주문에는 {@code SYNTHETIC} 만 · {@code SYNTHETIC} 은 합성 주문에만</b>.
 *
 * <ul>
 *   <li>진짜 주문에 {@code SYNTHETIC} 이 붙으면 돈 없이 주문이 결제된다(게이트웨이가 늘 성공한다).</li>
 *   <li>합성 주문에 진짜 제공자가 붙으면 실제 돈 · 관리자의 입금 확인 · 바깥 호출이 여정에 섞인다.</li>
 * </ul>
 *
 * <p>거절 문구는 진짜 손님에게 이 수단이 있다는 것을 알려 주지 않는다 — 모르는 수단을 골랐을 때와 같다.
 *
 * <p>[JA] 合成決済の規則 — <b>合成注文には SYNTHETIC だけ · SYNTHETIC は合成注文にだけ</b>。本物の注文に付けば支払いなしに決済され、
 * 合成注文に本物の提供者が付けば実際のお金 · 管理者の入金確認が旅に混ざる。拒否の文言は未知の手段を選んだときと同じ。
 */
public final class SyntheticPayments {

    /** 결제 참조의 접두사 — 뒤는 주문의 trackingId. [JA] 決済参照の接頭辞 — 後ろは注文の trackingId。 */
    static final String REFERENCE_PREFIX = "synthetic-";

    public static final String UNSUPPORTED_MESSAGE = "지원하지 않는 결제수단입니다.";

    private SyntheticPayments() {
    }

    /** 이 주문의 합성 결제 참조 — 서버가 만든다(본문에서 받지 않는다). [JA] この注文の合成決済参照 — サーバーが作る。 */
    public static String referenceFor(String trackingId) {
        return REFERENCE_PREFIX + trackingId;
    }

    /** 참조가 가리키는 주문. 합성 결제 참조가 아니면 null. [JA] 参照が指す注文。合成決済の参照でなければ null。 */
    static String trackingIdOf(String providerPaymentId) {
        if (providerPaymentId == null || !providerPaymentId.startsWith(REFERENCE_PREFIX)
                || providerPaymentId.length() == REFERENCE_PREFIX.length()) {
            return null;
        }
        return providerPaymentId.substring(REFERENCE_PREFIX.length());
    }

    /** 고른 수단이 합성 결제인가(주문의 {@code paymentMethod}). [JA] 選んだ手段が合成決済か。 */
    public static boolean isSyntheticMethod(String paymentMethod) {
        return PaymentProvider.from(paymentMethod) == PaymentProvider.SYNTHETIC;
    }

    /**
     * 주문을 만들 때 — 합성 손님은 합성 결제만, 진짜 손님은 합성 결제를 고를 수 없다.
     * [JA] 注文を作るとき — 合成顧客は合成決済だけ、本物の顧客は合成決済を選べない。
     */
    public static void requireMatchingMethod(String paymentMethod, boolean syntheticCaller) {
        if (isSyntheticMethod(paymentMethod) != syntheticCaller) {
            throw new OrderDomainException(UNSUPPORTED_MESSAGE);
        }
    }

    /**
     * 결제를 붙일 때(결제 기록 · 입금 안내 · 입금 확인) — 주문의 표지와 제공자가 맞아야 한다.
     * [JA] 決済を付けるとき(決済記録 · 入金案内 · 入金確認) — 注文の印と提供者が合っていなければならない。
     */
    public static void requireMatch(Order order, PaymentProvider provider) {
        if (order.isSynthetic() != (provider == PaymentProvider.SYNTHETIC)) {
            throw new PaymentVerificationException(UNSUPPORTED_MESSAGE);
        }
    }
}
