package com.project.order_service.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.project.common.constants.PaymentProvider;
import com.project.order_service.model.Order;
import com.project.order_service.payment.PaymentVerificationException;
import com.project.order_service.payment.portone.PortOneGateway;
import com.project.order_service.payment.portone.PortOneV2WebhookVerifier;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 포트원 결제의 확정.
 *
 * <p>시작 단계가 없다 — 결제창은 <b>브라우저가</b> 연다({@code PortOne.requestPayment}).
 * 서버가 하는 일은 브라우저나 포트원이 알려 준 {@code paymentId} 를 <b>포트원에 다시
 * 물어 확인</b>하고 주문에 반영하는 것뿐이다.
 *
 * <h3>🔒 웹훅 — 서명을 확인하고도 본문은 단서로만 쓴다</h3>
 *
 * <p>웹훅은 인증 없이 열린 경로다. 발신자는 Standard Webhooks 서명({@link PortOneV2WebhookVerifier})이 증명하고, 서명이
 * 틀리면 본문을 읽지도 않는다. 그래도 서명은 "포트원이 보냈다" 를 말할 뿐이라 "이 결제가 이 주문의 것이고 금액이 맞다" 는
 * 다시 조회해서 확인한다:
 *
 * <ol>
 *   <li>본문에서 취하는 것은 {@code paymentId} <b>하나뿐</b>이다. 금액·상태·주문 참조는
 *       <b>전부 버린다.</b></li>
 *   <li>그 값을 <b>포트원 API 에 다시 조회</b>한다 — 결제 상태·금액·주문 참조({@code customData})는
 *       전부 그 응답에서 온다.</li>
 *   <li>주문 참조는 <b>우리가 만든 trackingId</b> 다. 남의 결제면 우리 주문을 가리키지 않아 거기서 끝난다.</li>
 *   <li>금액을 DB 의 주문 총액과 대조한다({@code recordPayment}).</li>
 *   <li>같은 결제를 두 주문에 붙이는 것은 유니크 제약이 막는다.</li>
 * </ol>
 *
 * <p>서명 없는 V1 웹훅은 2026-12-28 에 경로째 지웠다(보안 감사 D9).
 * [JA] 署名のない V1 のウェブフックは経路ごと削除した。
 *
 * <p>{@code portone.enabled=false} 면 이 빈도 없다 — 게이트웨이가 그 조건으로만 생기므로,
 * 조건 없이 두면 포트원을 끈 환경에서 기동이 실패한다({@code StripePaymentService} 주석).
 *
 * <p>[JA] PortOne 決済の確定。
 *
 * <p>開始段階がない — 決済画面は<b>ブラウザが</b>開く({@code IMP.request_pay})。サーバーがすることは、
 * ブラウザや PortOne が知らせた {@code imp_uid} を<b>PortOne に問い直して確認</b>し、
 * 注文に反映することだけである。
 *
 * <h3>🔒 PortOne V1 の Webhook には署名がない — それでも安全な理由</h3>
 *
 * <p>Stripe の Webhook は HMAC 署名で送信者を証明する。<b>PortOne V1 にはそれがない。</b>
 * そのためこのエンドポイントは誰でも呼べる。それでも決済を操作できないのは本文を<b>手がかりとしてのみ</b>使うからである: ①
 * 本文から取るのは {@code imp_uid} <b>一つだけ</b>。金額・状態・注文参照は<b>すべて捨てる。</b> ② その
 * {@code imp_uid} を<b>PortOne API に再照会</b>する — 決済状態・金額・{@code
 * merchant_uid} はすべてその応答から来る。③ {@code merchant_uid} は<b>こちらが作った
 * trackingId</b> である。他人の決済を送っても、こちらの注文を指さなければそこで終わる。④ 金額を DB
 * の注文総額と照合する({@code recordPayment})。⑤ 同じ決済を二つの注文に付けることはユニーク制約が防ぐ。
 *
 * <p>つまり攻撃者にできる最大限は<b>既に正常に存在する決済をもう一度確認させること</b>であり、反映は冪等なので何も起きない。
 * <b>本文をそのまま信じた瞬間にこの論理はすべて崩れる</b> — だから上の 1 番がこのクラスの核心である。
 *
 * <p>V2 は Standard Webhooks 署名があり({@link PortOneV2WebhookVerifier})
 * 送信者を証明する。それでも上の五つのルールはそのまま残す — 署名は「PortOne が送った」を言うだけで、
 * 「この決済がこの注文のもので金額が合う」は依然として再照会で確認する。
 *
 * <p>{@code portone.enabled=false} ならこの Bean もない — ゲートウェイがその条件でのみ生成されるので、
 * 条件なしに置くと PortOne を切った環境で起動が失敗する({@code StripePaymentService} のコメント)。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "portone.enabled", havingValue = "true")
@RequiredArgsConstructor
public class PortOnePaymentService {

    private final OrderCacheService cahcedOrderService;
    private final OrderDataService orderDataService;
    private final PortOneGateway gateway;
    /** 🔒 필수다(Optional 이 아니다) — 없으면 기동이 실패한다. [JA] 必須(Optional ではない)— なければ起動しない。 */
    private final PortOneV2WebhookVerifier webhookVerifier;
    private final JsonMapper objectMapper;
    private final BankTransferService bankTransferService;

    /** 브라우저 복귀의 결과 — 결제가 붙었는가, 가상계좌가 붙었는가. */
    // [JA] ブラウザ復帰の結果 — 決済が付いたか、仮想口座が付いたか。
    public enum Outcome { PAID, VIRTUAL_ACCOUNT_ISSUED }

    /**
     * 복귀 확인 — 브라우저의 결제창이 닫히고 콜백이 왔다.
     *
     * <p>브라우저가 보고하는 것은 {@code paymentId} 하나이고, 그마저 믿지 않는다. 결제가
     * 끝났으면 반영하고, <b>가상계좌가 발급된 것</b>이면 그 계좌를 주문에 붙인다(입금 대기,
     * docs/49 §11). 둘 다 아니면(승인 전·취소·실패) 거절한다. 어느 쪽인지는
     * 브라우저가 아니라 <b>포트원 조회</b>가 말한다.
     *
     * <p>[JA] 復帰確認 — ブラウザの決済画面が閉じてコールバックが来た。
     *
     * <p>ブラウザが報告するのは {@code imp_uid} 一つで、それすら信じない。決済が終わっていれば反映し、
     * <b>仮想口座が発行されたの</b>ならその口座を注文に付ける(入金待ち、docs/49 §11)。
     * どちらでもなければ(承認前・キャンセル・失敗)拒否 — 以前と同じ。どちらかはブラウザではなく<b>PortOne 照会</b>が言う。
     */
    public Outcome confirmReturn(String trackingId, String paymentId, Long requesterId) {
        java.util.Optional<com.project.order_service.payment.portone.VirtualAccount> va =
                gateway.verify(paymentId).completed() ? java.util.Optional.empty() : gateway.virtualAccountOf(paymentId);
        if (va.isPresent()) {
            // 🔒 이 결제가 정말 이 주문을 가리키는가 — 포트원이 말하는 주문 참조로 대조한다.
            // [JA] 🔒 この決済が本当にこの注文を指しているか — PortOne が言う注文参照で照合する。
            String actual = gateway.trackingIdOf(paymentId);
            if (!actual.equals(trackingId)) {
                throw new PaymentVerificationException("가상계좌가 다른 주문의 것입니다: " + paymentId);
            }
            bankTransferService.registerVirtualAccount(trackingId, paymentId, va.get(), requesterId);
            return Outcome.VIRTUAL_ACCOUNT_ISSUED;
        }
        cahcedOrderService.recordPayment(trackingId, PaymentProvider.PORTONE, paymentId, requesterId);
        return Outcome.PAID;
    }

    /**
     * 웹훅 — 포트원이 직접 알렸다.
     *
     * <p>브라우저가 돌아오지 않아도(결제 직후 창을 닫아도) 반영된다. 가상계좌처럼
     * <b>결제가 며칠 뒤에 완료되는</b> 수단에서는 이쪽이 <b>유일한</b> 경로다 — 복귀
     * 콜백이 아예 없기 때문이다.
     *
     * <p>[JA] Webhook — PortOne が直接知らせた。
     *
     * <p>ブラウザが戻らなくても(決済直後にウィンドウを閉じても)反映される。仮想口座のように<b>決済が数日後に完了する</b>手段では、
     * こちらが<b>唯一の</b>経路である — 復帰コールバックがそもそもないからだ。
     */
    public void handleWebhook(String payload, String webhookId, String webhookTimestamp,
            String webhookSignature) {
        // 서명이 본문보다 먼저다 — 틀리면 본문을 읽지도 않는다.
        // [JA] 署名が本文より先である — 誤っていれば本文を読みもしない。
        webhookVerifier.verify(payload, webhookId, webhookTimestamp, webhookSignature);

        JsonNode event;
        try {
            event = objectMapper.readTree(payload);
        } catch (Exception e) {
            throw new PaymentVerificationException("포트원 웹훅 본문을 읽지 못했습니다.", e);
        }

        // 🔒 본문에서 가져오는 것은 결제 참조 하나뿐이다. 나머지는 전부 포트원에 다시 물어본다.
        //    결제 완료·가상계좌 발급이 아닌 알림(취소·실패)은 여기서 끝난다 — 200 으로.
        // [JA] 🔒 本文から取るのは決済参照一つだけ。残りはすべて PortOne に問い直す。決済完了・仮想口座発行でない通知(キャンセル・失敗)
        //      はここで終わる — 200 で。
        java.util.Optional<String> ref = gateway.paidPaymentRefOf(event)
                .or(() -> gateway.issuedPaymentRefOf(event));
        if (ref.isEmpty()) {
            log.debug("포트원 웹훅: 처리하지 않는 알림 type={}", event.path("type").asString(""));
            return;
        }
        String paymentId = ref.get();

        String trackingId = gateway.trackingIdOf(paymentId);
        Order order = orderDataService.getOrderByTrackingId(trackingId);
        if (order == null) {
            // 우리 주문이 아니다 — 남의 결제를 보낸 경우 여기서 끝난다.
            // [JA] こちらの注文ではない — 他人の決済を送った場合はここで終わる。
            throw new PaymentVerificationException("주문을 찾을 수 없습니다: trackingId=" + trackingId);
        }

        // 어느 알림인지는 본문이 아니라 포트원 조회가 말한다. 결제 완료면 반영, 가상계좌
        // 발급이면 계좌를 주문에 붙인다(입금 대기), 둘 다 아니면(취소·실패·승인 전) 무시.
        // [JA] どの通知かは本文ではなく PortOne 照会が言う。決済完了なら反映、仮想口座発行なら口座を注文に付け(入金待ち)、
        //      どちらでもなければ(キャンセル・失敗・承認前)無視。
        if (!gateway.verify(paymentId).completed()) {
            java.util.Optional<com.project.order_service.payment.portone.VirtualAccount> va = gateway.virtualAccountOf(paymentId);
            if (va.isPresent()) {
                log.info("포트원 가상계좌 발급 웹훅: orderId={} ref={}", order.getOrderId(), paymentId);
                bankTransferService.registerVirtualAccount(trackingId, paymentId, va.get(), null);
            } else {
                log.info("포트원 웹훅: 결제 완료도 가상계좌 발급도 아니다 — 무시. orderId={} ref={}", order.getOrderId(), paymentId);
            }
            return;
        }

        // 웹훅에는 로그인한 요청자가 없다 — 소유권 대조의 상대는 주문의 고객 그 자신이다 — 고객 id 를
        // 그대로 넘긴다(이메일로 거꾸로 찾지 않는다, docs/48 §6-①).
        // [JA] Webhook にはログインした要求者がいない — 所有権照合の相手は注文の顧客自身 — 顧客 id をそのまま渡す(メールで逆引きしない, docs/48 §6-①)。
        Long ownerId = order.getCustomerId();
        if (ownerId == null) {
            throw new PaymentVerificationException(
                    "주문자를 찾지 못했습니다: orderId=" + order.getOrderId());
        }

        log.info("포트원 웹훅 수신: orderId={} paymentId={}", order.getOrderId(), paymentId);
        // 사용자 토큰은 넘기지 않는다(docs/54 §1.7). 가상계좌 입금이면
        // 이것이 곧 "입금 확인" 이다 — 사가가 UNPAID 에서도 PAID 로 바꾼다.
        // [JA] ユーザートークンは渡さない(docs/54 §1.7)。仮想口座の入金ならこれがそのまま「入金確認」である — サガが UNPAID からも
        //      PAID に変える。
        cahcedOrderService.recordPayment(trackingId, PaymentProvider.PORTONE, paymentId, ownerId);
    }
}
