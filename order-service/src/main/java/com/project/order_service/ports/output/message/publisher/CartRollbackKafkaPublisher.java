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

import com.project.common.message.dto.request.CartRollbackRequest;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.domain.exception.OrderDomainException;
import com.project.order_service.outbox.model.PaymentOutboxEvent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 아웃박스의 {@code cart-rollback} 행(장바구니 보상)을 토픽 {@value #TOPIC} 으로 낸다. 규칙은 {@link CartEmptyKafkaPublisher} 와 같다.
 * 키 = 사용자 id — 같은 장바구니의 비우기 · 롤백은 같은 파티션으로(docs/38 §1.15).
 *
 * <p>🐛 2026-12-27 전에는 사가가 이 발행기를 <b>직접</b> 불렀다(fire-and-forget) — 주문을 CANCELED 로 커밋한 뒤 발행이 빠져도
 * 아무도 몰랐다(예외는 로그 한 줄). 지금은 아웃박스 행이라 릴레이가 보낼 때까지 다시 시도한다(at-least-once — cart 는 장바구니
 * 합계를 다시 세고 할인 적용을 0 으로 두어 몇 번 받아도 같다).
 *
 * <p>[JA] アウトボックスの cart-rollback 行をトピックに出す。キーはユーザー id。
 * 以前はサーガが直接送っていたため、注文をコミットした後に発行が抜けても誰も気づかなかった。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CartRollbackKafkaPublisher {

    public static final String TOPIC = "cart-rollback";

    private final KafkaTemplate<String, CartRollbackRequest> kafkaTemplate;
    private final JsonMapper objectMapper;

    @Value("${order-service.outbox-publish-timeout-ms:5000}")
    private long publishTimeoutMs = 5000;

    /**
     * @return 상태가 확정됐으면 true, 일시 실패라 다음 폴링에서 다시 시도해야 하면 false
     *         [JA] 状態が確定すれば true、一時的な失敗で次のポーリングで再試行すべきなら false
     */
    public boolean publish(PaymentOutboxEvent outboxEvent, BiConsumer<PaymentOutboxEvent, OutboxStatus> outboxCallback) {
        CartRollbackRequest request = read(outboxEvent);
        try {
            // 🔒 키와 토픽뿐 — 사용자 토큰은 싣지 않는다(docs/54 §10.1). [JA] キーとトピックだけ — 利用者のトークンは載せない。
            SendResult<String, CartRollbackRequest> result = com.project.common.kafka.TransactionalSends
                    .runCommitted(kafkaTemplate, ops -> ops.send(TOPIC, String.valueOf(request.getUserId()), request))
                    .get(publishTimeoutMs, TimeUnit.MILLISECONDS);
            log.info("cart-rollback 발행: userId={} offset={}", request.getUserId(), result.getRecordMetadata().offset());
            outboxCallback.accept(outboxEvent, OutboxStatus.COMPLETED);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException | ExecutionException | KafkaException | org.apache.kafka.common.KafkaException e) {
            log.error("cart-rollback 발행 실패 — 다음 폴링에서 다시 보낸다. userId={} ({})", request.getUserId(), e.getMessage());
            return false;
        }
    }

    CartRollbackRequest read(PaymentOutboxEvent outboxEvent) {
        try {
            return objectMapper.readValue(outboxEvent.getPayload(), CartRollbackRequest.class);
        } catch (JacksonException e) {
            throw new OrderDomainException("cart-rollback 아웃박스 페이로드를 읽지 못했다: id=" + outboxEvent.getId(), e);
        }
    }
}
