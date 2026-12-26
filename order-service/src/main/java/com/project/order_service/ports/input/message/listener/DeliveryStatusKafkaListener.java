package com.project.order_service.ports.input.message.listener;

import java.util.List;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.order_service.service.OrderDeliveryStatusService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * {@code delivery-status} 토픽 → 주문 상태.
 *
 * <p>delivery-service 의 {@code DeliveryStatusPublisher} 가 발행한 DISPATCHED/DELIVERED 를 주문에 반영한다
 * (docs/25 §9 의 6단계). notification-service 가 같은 토픽을 알림용으로 듣고, 여기서는
 * 주문 상태용으로 듣는다 — 그룹이 다르니 서로 방해하지 않는다.
 *
 * <p>페이로드는 JSON 이다: {@code deliveryId, orderId, customerId, status, stage,
 * worthNotifying, occurredAt, eventId}. DTO 로 묶지 않고 필요한 셋만 꺼낸다 — 배송
 * 서비스가 필드를 더해도 여기가 죽지 않는다(notification-service 와 같은 판단).
 *
 * <p>[JA] {@code delivery-status} トピック → 注文状態。
 * delivery-service の {@code DeliveryStatusPublisher} は最初から「order-service が
 * DISPATCHED/DELIVERED を反映する」と書いて発行していたが、<b>聞く側がいなかった</b>
 * (docs/25 §9 の 6 段階)。notification-service が同じトピックを通知用に聞き、ここでは
 * 注文状態用に聞く — グループが違うので互いに邪魔しない。
 * ペイロードは JSON である: {@code deliveryId, orderId, customerId, status, stage,
 * worthNotifying, occurredAt, eventId}。DTO にまとめず必要な三つだけ取り出す — 配送
 * サービスがフィールドを足してもここが落ちない(notification-service と同じ判断)。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeliveryStatusKafkaListener {

    private final OrderDeliveryStatusService deliveryStatusService;
    private final ObjectMapper objectMapper;
    /** 레코드 헤더의 traceparent 로 보낸 쪽의 추적을 이어받는다(docs/51 §4h). */
    // [JA] レコードヘッダの traceparent で送信側のトレースを引き継ぐ(docs/51 §4h)。
    private final com.project.common.outbox.OutboxTraceContext outboxTraceContext;

    @KafkaListener(id = "order-delivery-status", topics = "delivery-status",
                   containerFactory = "deliveryStatusListenerContainerFactory")
    public void received(List<String> messages,
            // 레코드마다 보낸 쪽의 추적을 이어받는다(docs/51 §4h). 배치 리스너에는 컨슈머 추적이 걸리지 않는다.
            // [JA] レコードごとに送信側のトレースを引き継ぐ(docs/51 §4h)。バッチリスナーにはコンシューマのトレースがかからない。
            @org.springframework.messaging.handler.annotation.Headers java.util.Map<String, Object> kafkaHeaders) {
        for (int i = 0; i < messages.size(); i++) {
            String raw = messages.get(i);
            try (com.project.common.outbox.OutboxTraceContext.TraceScope trace = outboxTraceContext.openFrom(
                    com.project.common.outbox.OutboxTraceContext.recordHeaders(kafkaHeaders, i), "receive delivery-status")) {
                JsonNode event = objectMapper.readTree(raw);
                JsonNode orderIdNode = event.get("orderId");
                if (orderIdNode == null || orderIdNode.isNull()) {
                    log.warn("delivery-status 이벤트에 orderId 가 없음: {}", abbreviate(raw));
                    continue;
                }
                long orderId = orderIdNode.isNumber() ? orderIdNode.asLong() : Long.parseLong(orderIdNode.asText());
                String status = text(event, "status");
                // 원장(V30)은 배송 건 · 상태마다 — 같은 배송의 같은 상태가 다시 오면 건너뛴다(배송 취소의 재전달이 주문을 되돌리지 않게)
                // [JA] 台帳(V30)は配送 · 状態ごと — 同じ配送の同じ状態が再び来たらスキップする(配送取消の再配信が注文を戻さないように)
                deliveryStatusService.apply(orderId, status, text(event, "stage"),
                        OrderDeliveryStatusService.ledgerKey(text(event, "deliveryId"), status));
            } catch (OptimisticLockingFailureException e) {
                // 🔒 다시 시도한다(일시 실패 — DltRetryPolicy 가 약 3분). 삼키지 않는다 — 원장 기록도 같은 트랜잭션이라 함께 롤백돼
                //    이 이벤트는 흔적 없이 사라지고, 마지막 이벤트(DELIVERED) 뒤에는 '다시 판정할 다음 이벤트' 가 없다(2026-12-26).
                //    다시 해도 안전하다 — 원장(markFirst)과 앞으로만 가는 규칙이 같은 상태의 두 번째 반영을 막는다.
                // [JA] 再試行する。握りつぶさない — 台帳の記録も同じトランザクションで巻き戻り、このイベントは跡形もなく消える。
                log.warn("배송 상태 반영 중 낙관적 락 충돌 — 다시 시도한다: {}", abbreviate(raw));
                throw new BatchListenerFailedException("delivery-status 처리 실패", e, i);
            } catch (Exception e) {
                // 이 레코드만 delivery-status.DLT 로, 앞의 성공분은 커밋된다(docs/11 §3).
                // [JA] このレコードだけ delivery-status.DLT へ、前の成功分はコミットされる(docs/11 §3)。
                throw new BatchListenerFailedException("delivery-status 처리 실패", e, i);
            }
        }
    }

    private static String text(JsonNode node, String name) {
        JsonNode v = node.get(name);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String abbreviate(String raw) {
        return raw == null ? "" : raw.substring(0, Math.min(raw.length(), 200));
    }
}
