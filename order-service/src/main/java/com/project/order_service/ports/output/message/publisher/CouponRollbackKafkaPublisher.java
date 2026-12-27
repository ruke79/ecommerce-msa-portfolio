package com.project.order_service.ports.output.message.publisher;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import com.project.common.message.dto.request.CouponRollbackRequest;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.domain.exception.OrderDomainException;
import com.project.order_service.outbox.model.PaymentOutboxEvent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 아웃박스의 {@code coupon-rollback} 행(쿠폰 보상)을 토픽 {@value #TOPIC} 으로 낸다. 규칙은 {@link CartEmptyKafkaPublisher} 와 같다.
 * 키 = 사용자 id — 같은 사용자의 쿠폰 사용 · 롤백은 같은 파티션으로(docs/38 §1.15).
 *
 * <p>🐛 2026-12-27 전에는 사가가 이 발행기를 <b>직접</b> 불렀다(fire-and-forget) — 주문이 CANCELED · REFUNDED 로 커밋된 뒤
 * 브로커가 흔들리면 쿠폰 보상이 조용히 빠졌다(예외는 로그 한 줄로 삼켜졌고 재시도가 없었다). 지금은 아웃박스 행이라
 * 릴레이가 보낼 때까지 다시 시도한다(at-least-once — coupon 은 USED 인 것만 NOT_USED 로 되돌려 멱등하다).
 *
 * <p>[JA] アウトボックスの coupon-rollback 行をトピックに出す。キーはユーザー id。
 * 以前はサーガが直接送っていたため(fire-and-forget)、注文がコミットされた後にブローカーが不安定だとクーポン補償が静かに抜けた。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CouponRollbackKafkaPublisher {

    public static final String TOPIC = "coupon-rollback";

    private final KafkaTemplate<String, CouponRollbackRequest> kafkaTemplate;
    private final JsonMapper objectMapper;

    @Value("${order-service.outbox-publish-timeout-ms:5000}")
    private long publishTimeoutMs = 5000;

    /**
     * @return 상태가 확정됐으면 true, 일시 실패라 다음 폴링에서 다시 시도해야 하면 false
     *         [JA] 状態が確定すれば true、一時的な失敗で次のポーリングで再試行すべきなら false
     */
    public boolean publish(PaymentOutboxEvent outboxEvent, BiConsumer<PaymentOutboxEvent, OutboxStatus> outboxCallback) {
        CouponRollbackRequest request = read(outboxEvent);
        try {
            // 릴레이의 DB 트랜잭션에 붙이지 않고 먼저 커밋한다 — CartEmptyKafkaPublisher 와 같은 까닭(runCommitted).
            // [JA] リレーの DB トランザクションに乗せず先にコミットする。
            SendResult<String, CouponRollbackRequest> result = com.project.common.kafka.TransactionalSends
                    .runCommitted(kafkaTemplate, ops -> ops.send(TOPIC, String.valueOf(request.getUserId()), request))
                    .get(publishTimeoutMs, TimeUnit.MILLISECONDS);
            log.info("coupon-rollback 발행: userId={} orderId={} offset={}", request.getUserId(),
                    request.getOrderId(), result.getRecordMetadata().offset());
            outboxCallback.accept(outboxEvent, OutboxStatus.COMPLETED);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException | ExecutionException | KafkaException | org.apache.kafka.common.KafkaException e) {
            log.error("coupon-rollback 발행 실패 — 다음 폴링에서 다시 보낸다. userId={} orderId={} ({})",
                    request.getUserId(), request.getOrderId(), e.getMessage());
            return false;
        }
    }

    CouponRollbackRequest read(PaymentOutboxEvent outboxEvent) {
        try {
            return objectMapper.readValue(outboxEvent.getPayload(), CouponRollbackRequest.class);
        } catch (JacksonException e) {
            throw new OrderDomainException("coupon-rollback 아웃박스 페이로드를 읽지 못했다: id=" + outboxEvent.getId(), e);
        }
    }
}
