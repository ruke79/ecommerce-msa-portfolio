package com.project.pay_service.ports.input.message.listener;

import java.util.List;

import org.springframework.dao.DataAccessException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import com.project.common.constants.PaymentStatus;
import com.project.common.message.dto.request.PaymentRequest;
import com.project.pay_service.exception.PaymentDomainException;
import com.project.pay_service.exception.PaymentNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentRequestKafkaListener {

    private final PaymentRequestMessageListener paymentRequestMessageListener;
    private final com.project.common.outbox.OutboxTraceContext outboxTraceContext;

    @KafkaListener(id="payment-request", topics = "order")
    public void receive(List<PaymentRequest> messages,
            // 배치 리스너에는 컨슈머 추적이 걸리지 않는다. 레코드마다 헤더(traceparent)에서 추적을 이어받아야
            //    이 안에서 쓰는 아웃박스 행·로그가 보낸 쪽의 추적에 이어진다(docs/51 §4f). 없으면 그냥 처리한다.
            //    ⚠️ 배치 헤더 하나만 받으면 안 된다 — 배치 변환 헤더의 i 번째를 읽는다(recordHeaders — 레코드 어댑터 모양도 받는다). 팩토리에 레코드 어댑터는 두지 않는다(예외를 삼킨다, B-88).
            // [JA] バッチリスナーにはコンシューマのトレースが掛からない。レコードごとにヘッダー(traceparent)から
            //      トレースを引き継いでこそ、この中で書くアウトボックス行・ログが送信側のトレースにつながる(docs/51 §4f)。
            //      ヘッダーが無ければそのまま処理する。
            //      ⚠️ バッチヘッダーを一つだけ受け取ってはならない — バッチ変換ヘッダーの i 番目を読む
            //      (recordHeaders)。ファクトリにレコードアダプターは置かない(例外を飲み込む、B-88)。
            @org.springframework.messaging.handler.annotation.Headers java.util.Map<String, Object> headers) {

        // 🔒 메시지에 토큰(Authorization 헤더 · 페이로드)을 요구하지 않는다 — 존재만 보는 검사는 인증이 아니고, 사용자의 액세스
        //    토큰을 아웃박스 행 · 토픽에 평문으로 남기게 하며, 토큰이 없는 정상 경로(환불 · 무통장 입금 확인)를 DLT 로 보낸다
        //    (docs/54 §1.7). 이 토픽에 쓸 수 있는 주체를 제한하는 것은 브로커 ACL(SASL) 의 몫이다.
        // [JA] 🔒 メッセージにトークン(Authorization ヘッダー · ペイロード)を求めない — 存在だけを見るチェックは認証ではなく、
        //      アクセストークンをアウトボックス行 · トピックに平文で残させ、トークンの無い正常経路(返金・銀行振込の入金確認)を
        //      DLT に送ってしまう(docs/54 §1.7)。このトピックに書き込める主体を制限するのはブローカー ACL(SASL) の役割である。
        {
            // 실패 인덱스를 BatchListenerFailedException 으로 보고 → 성공분 커밋 + 실패 레코드만
            // order.DLT 격리 (KafkaDltConfig, docs/11 §3). NO-OP 스킵(유니크 제약=이미 처리됨,
            // 결제 없음)은 의도된 것이다.
            // [JA] 失敗インデックスを BatchListenerFailedException で報告 → 成功分はコミットし、失敗レコードだけを
            //      order.DLT に隔離する(KafkaDltConfig, docs/11 §3)。NO-OP スキップ(ユニーク制約=処理済み、
            //      決済なし)は意図的なものである。
            for (int i = 0; i < messages.size(); i++) {
                PaymentRequest paymentRequest = messages.get(i);
                try {
                    // 결제 요청을 보낸 주문 요청의 추적 안에서 처리한다 — 여기서 쓰는 결제 응답 아웃박스 행이
                    // 그 추적을 남기고, 결제 응답까지 한 추적으로 이어진다(docs/51 §4f).
                    // [JA] 決済リクエストを送った注文リクエストのトレースの中で処理する — ここで書く決済応答の
                    //      アウトボックス行がそのトレースを残し、決済応答まで一つのトレースでつながる(docs/51 §4f)。
                    outboxTraceContext.continueFrom(com.project.common.outbox.OutboxTraceContext.recordHeaders(headers, i),
                            "receive payment-request", () -> {
                        if (PaymentStatus.COMPLETED == paymentRequest.getPaymentStatus()) {
                            log.info("Processing payment for order id: {}", paymentRequest.getOrderId());
                            paymentRequestMessageListener.completePayment(paymentRequest);
                        } else if(PaymentStatus.CANCELED == paymentRequest.getPaymentStatus()) {
                            log.info("Cancelling payment for order id: {}", paymentRequest.getOrderId());
                            paymentRequestMessageListener.cancelPayment(paymentRequest);
                        } else {
                            // 상태가 없거나(역직렬화 실패 · 옛 프로듀서) 모르는 값이면 처리하지 않고 로그로 남긴다(PY7).
                            // [JA] 状態がない(逆シリアライズ失敗 · 古いプロデューサ)か未知の値なら処理せずログに残す(PY7)。
                            log.warn("모르는 결제 요청 상태 — 처리하지 않는다. orderId={} status={}",
                                    paymentRequest == null ? null : paymentRequest.getOrderId(),
                                    paymentRequest == null ? null : paymentRequest.getPaymentStatus());
                        }
                        return null;
                    });
                } catch (org.springframework.dao.DataIntegrityViolationException e) {
                    if (!isDuplicatePayment(e)) {
                        throw new org.springframework.kafka.listener.BatchListenerFailedException(
                                "order(payment-request) 처리 실패", e, i);
                    }
                    // 이미 처리된 결제다. pay.payment 의 UNIQUE(order_id, tracking_id) 가 막아 준
                    // 것이므로 중복 소비를 여기서 흡수한다 — Kafka 는 at-least-once 이고, 아웃박스
                    // 재발행도 있으므로 같은 결제 요청은 실제로 두 번 온다(앞선 쪽이 결제 행과 응답을 함께 커밋했다).
                    //
                    // 기본 설정의 Hibernate 는 유니크 위반(23505)을 DataIntegrityViolationException 으로 내고 삽입은 커밋 때
                    // 나간다 — 그래서 DuplicateKeyException 이 아니라 이 예외를 잡고, 제약 이름(UniqueOrderIdAndTrackingId)을 보고
                    // 그것만 "이미 처리됨" 으로 삼킨다(PY3). SQLState 문자열을 손으로 비교하지 않는다. 다른 무결성 위반은 실패로 보낸다.
                    // [JA] 処理済みの決済である。pay.payment の UNIQUE(order_id, tracking_id) が防いでくれたものなので、
                    //      重複消費はここで吸収する — Kafka は at-least-once であり、アウトボックスの再発行もあるため、
                    //      同じ決済リクエストは実際に二度届く。
                    //
                    //      Hibernate はユニーク違反(23505)を DataIntegrityViolationException で出し、挿入はコミット時に出る —
                    //      その例外を捕まえ、制約名(UniqueOrderIdAndTrackingId)だけを「処理済み」として飲み込む(PY3)。
                    //      SQLState 文字列を手で比較しない。他の整合性違反は失敗として送る。
                    log.info("Duplicate payment for order id: {} — already processed, skipping",
                            paymentRequest.getOrderId());
                } catch (DataAccessException e) {
                    throw new org.springframework.kafka.listener.BatchListenerFailedException(
                            "order(payment-request) 처리 실패",
                            new PaymentDomainException("Throwing DataAccessException in" +
                                    " PaymentRequestKafkaListener: " + e.getMessage(), e), i);
                } catch (PaymentNotFoundException e) {
                    // 의도된 NO-OP — 취소할 결제가 없다(이미 처리됐거나 결제 전). 오류가 아니므로 ERROR 로 두지 않는다(경보 잡음).
                    // [JA] 意図した NO-OP — 取り消す決済がない(処理済みか決済前)。エラーではないので ERROR にしない(アラートのノイズ)。
                    log.info("No payment found for order id: {} — nothing to cancel", paymentRequest.getOrderId());
                } catch (Exception e) {
                    throw new org.springframework.kafka.listener.BatchListenerFailedException(
                            "order(payment-request) 처리 실패", e, i);
                }
            }
        }

    }

    /** 결제 행의 유니크(order_id, tracking_id) 위반인가 — 같은 결제 요청을 동시에 처리한 늦은 쪽. */
    // [JA] 決済行のユニーク(order_id, tracking_id)違反か — 同じ決済リクエストを同時に処理した遅い側。
    static boolean isDuplicatePayment(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && m.toLowerCase().contains("uniqueorderidandtrackingid")) {
                return true;
            }
        }
        return false;
    }
}
