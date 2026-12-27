package com.project.order_service.outbox.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.project.common.outbox.OutboxScheduler;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.outbox.PaymentOutboxHelper;
import com.project.order_service.outbox.model.PaymentOutboxEvent;
import com.project.order_service.ports.output.message.publisher.PaymentRequestKafkaPublisher;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 아웃박스 이벤트를 Kafka 로 내보내는 폴러.
 *
 * <p><b>레플리카가 둘 이상이어도 안전해야 한다.</b> 단순한 구현은 그렇지 않다:
 * <ol>
 *   <li>{@code findByOutboxStatus(STARTED)} 로 <b>잠금 없이</b> 조회하면 레플리카 A 와 B 가
 *       같은 행을 읽는다</li>
 *   <li>발행이 비동기라, 상태를 COMPLETED 로 바꾸는 콜백은 <b>이 트랜잭션이 커밋된 뒤</b>
 *       프로듀서 IO 스레드에서 실행된다 → 그 사이 행은 여전히 STARTED 다</li>
 * </ol>
 * 둘 중 하나만 있어도 중복 발행이 나고, 결제 요청이 두 번 나가는 것은 돈 문제다.
 *
 * <p>그래서 {@code FOR UPDATE SKIP LOCKED} 로 <b>선점</b>하고, 발행을 이 트랜잭션 안에서
 * <b>동기로</b> 기다린 뒤 상태를 확정한다. 잠금이 상태 확정까지 유지되므로 다른 레플리카가
 * 같은 행을 볼 수 없다.
 *
 * <p>그래도 Kafka 는 at-least-once 다 — 커밋 직전에 죽으면 재발행된다. 그래서 소비 측 멱등성
 * ({@code processed_event} 원장)이 여전히 필요하다. 선점이 없애는 것은 <b>레플리카 때문에
 * 생기는</b> 중복이지, 전달 보장에서 오는 중복이 아니다.
 *
 * <p>[JA] アウトボックスイベントを Kafka に送出するポーラー。
 *
 * <p><b>レプリカが 2 つ以上あっても安全でなければならない。</b>単純な実装はそうではない:
 * <ol>
 *   <li>{@code findByOutboxStatus(STARTED)} で<b>ロックなしに</b>取得するとレプリカ A と B が
 *       同じ行を読む</li>
 *   <li>発行が非同期なので、状態を COMPLETED に変えるコールバックは<b>このトランザクションがコミットされた後</b>に
 *       プロデューサの IO スレッドで実行される → その間、行は依然として STARTED である</li>
 * </ol>
 * どちらか一方だけでも重複発行が起き、決済リクエストが二度出ていくのはお金の問題である。
 *
 * <p>だから {@code FOR UPDATE SKIP LOCKED} で<b>先取り</b>し、発行をこのトランザクション内で
 * <b>同期的に</b>待ってから状態を確定する。ロックが状態確定まで保持されるので、他のレプリカが
 * 同じ行を見ることはできない。
 *
 * <p>それでも Kafka は at-least-once である — コミット直前に落ちれば再発行される。だから消費側の冪等性
 * ({@code processed_event} 台帳)は依然として必要である。先取りがなくすのは<b>レプリカが原因で
 * 生じる</b>重複であって、配信保証に由来する重複ではない。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentOutboxScheduler implements OutboxScheduler {

    private final PaymentOutboxHelper paymentOutboxHelper;
    private final PaymentRequestKafkaPublisher paymentRequestMessagePublisher;
    /** 주문 상태 변경(docs/76) — 토픽 order-status. */
    // [JA] 注文状態の変更(docs/76) — トピック order-status。
    private final com.project.order_service.ports.output.message.publisher.OrderStatusKafkaPublisher orderStatusPublisher;
    private final com.project.common.outbox.OutboxTraceContext outboxTraceContext;
    /** 결제 확정 차감 · 반품 복원 — 토픽 product-update. */
    // [JA] 決済確定の減算 · 返品の復元 — トピック product-update。
    private final com.project.order_service.ports.output.message.publisher.ProductUpdateKafkaPublisher productUpdatePublisher;
    /** 결제 뒤 장바구니 비우기 — 토픽 cart-empty. */
    // [JA] 決済後のカートを空にする — トピック cart-empty。
    private final com.project.order_service.ports.output.message.publisher.CartEmptyKafkaPublisher cartEmptyPublisher;
    /** 배송 수량 다시 맞추기 — 토픽 delivery-resync(5단계 15). */
    // [JA] 配送数量の再調整 — トピック delivery-resync。
    private final com.project.order_service.ports.output.message.publisher.DeliveryResyncKafkaPublisher deliveryResyncPublisher;

    /** 쿠폰 보상 발행기 — 아웃박스 coupon-rollback 행(사가의 보상 경로). [JA] クーポン補償の発行側。 */
    private final com.project.order_service.ports.output.message.publisher.CouponRollbackKafkaPublisher couponRollbackPublisher;

    /** 장바구니 보상 발행기 — 아웃박스 cart-rollback 행(사가의 보상 경로). [JA] カート補償の発行側。 */
    private final com.project.order_service.ports.output.message.publisher.CartRollbackKafkaPublisher cartRollbackPublisher;

    // 한 번에 선점할 행 수. 제한이 없으면 한 레플리카가 밀린 이벤트를 전부 잠가
    // 나머지 레플리카가 놀게 되고, 트랜잭션도 길어진다.
    // [JA] 一度に先取りする行数。制限がないと一つのレプリカが溜まったイベントをすべてロックしてしまい、
    //      残りのレプリカが遊ぶことになり、トランザクションも長くなる。
    @Value("${order-service.outbox-batch-size:100}")
    private int batchSize;

    @Override
    @Transactional
    @Scheduled(fixedDelayString = "${order-service.outbox-scheduler-fixed-rate}",
                initialDelayString = "${order-service.outbox-scheduler-initial-delay}")
    public void processOutboxMessage() {

        List<PaymentOutboxEvent> outboxList =
                paymentOutboxHelper.claimPaymentOutboxEvents(OutboxStatus.STARTED, PageRequest.of(0, batchSize));

        if (outboxList.isEmpty()) {
            return;
        }

        log.info("Claimed {} PaymentOutboxEvent with ids: {}, sending to message bus!",
                outboxList.size(),
                outboxList.stream().map(outboxMessage ->
                        outboxMessage.getId().toString()).collect(Collectors.joining(",")));

        for (PaymentOutboxEvent outbox : outboxList) {
            boolean settled;
            try {
                settled = relay(outbox);
            } catch (RuntimeException e) {
                if (com.project.common.kafka.DltRetryPolicy.isTransient(e)) {
                    throw e;   // DB 가 흔들린다 — 배치째 롤백하고 다음 폴링에서 다시(행의 잘못이 아니다) [JA] DB が揺れている — バッチごとロールバックして次のポーリングで再度(行の誤りではない)
                }
                // 🔒 행 하나의 영구 오류(깨진 페이로드 등)는 그 행만 FAILED 로 — 배치 트랜잭션째 롤백하면 같은 행을
                //    매 폴링 다시 집어 그 뒤의 결제 요청 · 주문 상태 · 재고 차감이 전부 멈춘다. 일시 실패는 발행기가 false 로 알린다.
                // [JA] 一行の恒久エラーはその行だけ FAILED に — バッチごとロールバックすると後ろの行がすべて止まる。
                log.error("아웃박스 행을 보낼 수 없다 — FAILED 로 둔다(수동 확인). id={} type={} ({})",
                        outbox.getId(), outbox.getEventType(), e.toString());
                io.micrometer.core.instrument.Metrics.counter(FAILED_METRIC, "type", String.valueOf(outbox.getEventType())).increment();
                updateOutboxStatus(outbox, OutboxStatus.FAILED);
                continue;
            }

            if (!settled) {
                // 브로커가 흔들리는 중이다. 남은 이벤트를 계속 시도하면 배치 크기만큼 타임아웃을
                // 곱해 기다리게 되고, 그동안 행 잠금과 DB 커넥션을 쥐고 있게 된다.
                // 여기서 멈추면 잠기지 않은 나머지는 다음 폴링(또는 다른 레플리카)이 가져간다.
                // [JA] ブローカーが不安定になっている。残りのイベントを試し続けると、バッチサイズ分だけタイムアウトを
                //      掛け合わせて待つことになり、その間ずっと行ロックと DB コネクションを握り続ける。
                //      ここで止めれば、ロックされていない残りは次のポーリング(または別のレプリカ)が持っていく。
                log.warn("Aborting outbox batch after a transient publish failure; {} event(s) left for the next poll",
                        outboxList.size() - outboxList.indexOf(outbox) - 1);
                break;
            }
        }
    }

    /** 보낼 수 없어 FAILED 로 둔 행 수 — Prometheus {@code order_outbox_failed_total{type}}, 경보 OrderOutboxRowFailed. */
    // [JA] 送れずに FAILED にした行の数 — Prometheus {@code order_outbox_failed_total{type}}、警報 OrderOutboxRowFailed。
    public static final String FAILED_METRIC = "order.outbox.failed";

    /**
     * 경보가 {@code increase()} 로 보는 계수기를 기동 때 0 으로 만든다(B-101) — 처음 늘 때 생기면 첫 값이 이미 1 이라 increase() 가
     * 첫 사고를 0 으로 본다(경보가 울리지 않는다).
     * [JA] 警報が increase() で見るカウンターを起動時に 0 で作る — 初回の増加で生まれると最初の値が 1 で、increase() が初回を 0 と見る。
     */
    @jakarta.annotation.PostConstruct
    public void registerAlertCounters() {
        for (String type : List.of("payment-request", PaymentOutboxHelper.ORDER_STATUS_EVENT,
                PaymentOutboxHelper.PRODUCT_UPDATE_EVENT, PaymentOutboxHelper.CART_EMPTY_EVENT,
                PaymentOutboxHelper.DELIVERY_RESYNC_EVENT, PaymentOutboxHelper.COUPON_ROLLBACK_EVENT,
                PaymentOutboxHelper.CART_ROLLBACK_EVENT)) {
            io.micrometer.core.instrument.Metrics.counter(FAILED_METRIC, "type", type);
        }
    }

    /** @return 상태가 확정됐으면 true, 일시 실패라 다음 폴링에 다시 보내야 하면 false. 영구 오류는 예외 */
    // [JA] @return 状態が確定すれば true、一時的な失敗で次のポーリングに送り直すべきなら false。永続的なエラーは例外
    private boolean relay(PaymentOutboxEvent outbox) {
        boolean settled;
        if ("payment-request".equals(outbox.getEventType())) {
            // 행을 쓴 요청의 추적 문맥 아래에서 보낸다 — 결제 요청이 원래 주문 요청의 추적에 이어진다(docs/51 §4e).
            // [JA] 行を書いたリクエストのトレース文脈の下で送る — 決済リクエストが元の注文リクエストのトレースにつながる(docs/51 §4e)。
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay payment-request",
                    () -> paymentRequestMessagePublisher.publish(outbox, this::updateOutboxStatus));
        } else if (PaymentOutboxHelper.ORDER_STATUS_EVENT.equals(outbox.getEventType())) {
            // 상태를 바꾼 요청의 추적 아래에서 — 주문 진행 조회가 그 요청의 추적으로 이어진다(docs/76).
            // [JA] 状態を変えたリクエストのトレースの下で — 注文進行の照会がそのリクエストのトレースにつながる(docs/76)。
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay order-status",
                    () -> orderStatusPublisher.publish(outbox, this::updateOutboxStatus));
        } else if (PaymentOutboxHelper.PRODUCT_UPDATE_EVENT.equals(outbox.getEventType())) {
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay product-update",
                    () -> productUpdatePublisher.publish(outbox, this::updateOutboxStatus));
        } else if (PaymentOutboxHelper.CART_EMPTY_EVENT.equals(outbox.getEventType())) {
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay cart-empty",
                    () -> cartEmptyPublisher.publish(outbox, this::updateOutboxStatus));
        } else if (PaymentOutboxHelper.DELIVERY_RESYNC_EVENT.equals(outbox.getEventType())) {
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay delivery-resync",
                    () -> deliveryResyncPublisher.publish(outbox, this::updateOutboxStatus));
        } else if (PaymentOutboxHelper.COUPON_ROLLBACK_EVENT.equals(outbox.getEventType())) {
            // 보상을 일으킨 요청(결제 취소 · 환불)의 추적 아래에서 — 쿠폰이 왜 돌아갔는지가 그 요청에 이어진다.
            // [JA] 補償を起こしたリクエストのトレースの下で。
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay coupon-rollback",
                    () -> couponRollbackPublisher.publish(outbox, this::updateOutboxStatus));
        } else if (PaymentOutboxHelper.CART_ROLLBACK_EVENT.equals(outbox.getEventType())) {
            settled = outboxTraceContext.resume(outbox.getTraceContext(), "outbox relay cart-rollback",
                    () -> cartRollbackPublisher.publish(outbox, this::updateOutboxStatus));
        } else {
            // 알 수 없는 이벤트 타입을 STARTED 로 두면 매 폴링마다 다시 집어 무한 반복한다.
            // [JA] 未知のイベントタイプを STARTED のままにすると、ポーリングのたびに拾い直して無限に繰り返す。
            throw new IllegalStateException("Unknown outbox event type '" + outbox.getEventType() + "'");
        }
        return settled;
    }

    private void updateOutboxStatus(PaymentOutboxEvent outboxEvent, OutboxStatus outboxStatus) {
        outboxEvent.setOutboxStatus(outboxStatus);
        paymentOutboxHelper.save(outboxEvent);
        log.info("PaymentOutboxEvent is updated with outbox status: {}", outboxStatus.name());
    }

}
