package com.project.order_service.payment.portone;

import java.util.Optional;

import tools.jackson.databind.JsonNode;
import com.project.order_service.payment.RefundingGateway;

/**
 * 포트원 게이트웨이의 계약 — 구현은 V2 하나다({@link PortOneV2PaymentGateway}, V1 은 2026-12-28 에 지웠다).
 *
 * <p>{@code PortOnePaymentService} 가 하는 일은 "참조 하나를 받아 포트원에 다시 물어보고 주문에 반영한다" 이고, 서비스는
 * 이 인터페이스만 본다. 같은 제공자({@code PORTONE})에 빈이 둘이면 레지스트리가 기동을 막는다.
 *
 * <p>[JA] PortOne ゲートウェイの契約 — 実装は V2 一つだけである(V1 は 2026-12-28 に削除した)。
 * {@code PortOnePaymentService} がすることは「参照を一つ受け取り、PortOne に再び問い合わせて注文に反映する」であり、
 * サービスはこのインタフェースだけを見る。同じプロバイダ({@code PORTONE})に Bean が二つあればレジストリが起動を止める。
 */
public interface PortOneGateway extends RefundingGateway {

    /**
     * 결제에 붙은 우리 주문 참조(trackingId). <b>포트원에 조회해서</b> 알아낸다 — 웹훅
     * 본문의 값을 믿지 않기 위해서다. {@code customData} 에 있다.
     *
     * <p>[JA] 決済に付いた当方の注文参照(trackingId)。<b>PortOne に照会して</b>知る — Webhook
     * 本文の値を信じないためである。{@code customData} にある。
     */
    String trackingIdOf(String paymentRef);

    /**
     * 웹훅 본문에서 <b>결제 완료</b>를 뜻하는 결제 참조를 뽑는다. 다른 종류의 알림
     * (취소·가상계좌 발급·실패)이면 비어 있다 — 호출자는 200 으로 끝낸다.
     *
     * <p>🔒 본문에서 취하는 것은 이 참조 <b>하나뿐</b>이다. 금액·상태·주문 참조는 전부
     * 버리고 포트원에 다시 물어본다(docs/49 §5).
     *
     * <p>[JA] Webhook 本文から<b>決済完了</b>を意味する決済参照を取り出す。別の種類の通知
     * (取消・仮想口座発行・失敗)なら空である — 呼び出し側は 200 で終える。
     * 🔒 本文から取るのはこの参照<b>一つだけ</b>である。金額・状態・注文参照はすべて
     * 捨てて PortOne に再び問い合わせる(docs/49 §5)。
     */
    Optional<String> paidPaymentRefOf(JsonNode webhookBody);

    /**
     * 가상계좌 <b>발급</b> 알림에서 결제 참조를 꺼낸다 — 무통장입금 상태 기계의 "입금 안내"
     * 가 PG 쪽에서 만들어졌다는 신호다(docs/49 §11). 발급 알림이 아니면 비어 있다.
     *
     * <p>[JA] 仮想口座<b>発行</b>通知から決済参照を取り出す — 銀行振込の状態機械の「入金案内」
     * が PG 側で作られたという合図である(docs/49 §11)。発行通知でなければ空である。
     */
    Optional<String> issuedPaymentRefOf(JsonNode webhookBody);

    /**
     * 이 결제가 <b>발급됐지만 아직 입금되지 않은 가상계좌</b>면 그 내용. 포트원에 다시
     * 조회해서 읽는다 — 본문을 믿지 않는 것은 결제 확인과 같다. 카드 결제·이미 입금된
     * 가상계좌·취소된 것은 비어 있다.
     *
     * <p>[JA] この決済が<b>発行済みだがまだ入金されていない仮想口座</b>ならその内容。PortOne に再び
     * 照会して読む — 本文を信じないのは決済確認と同じである。カード決済・入金済みの
     * 仮想口座・取消されたものは空である。
     */
    Optional<VirtualAccount> virtualAccountOf(String paymentRef);
}
