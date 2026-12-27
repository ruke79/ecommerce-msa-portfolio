package com.project.order_service.ports.input.message.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.BatchListenerFailedException;

import tools.jackson.databind.json.JsonMapper;
import com.project.order_service.service.OrderDeliveryStatusService;

/** delivery-service 의 DeliveryStatusPublisher 가 보내는 JSON 그대로 읽는다. */
// [JA] delivery-service の DeliveryStatusPublisher が送る JSON をそのまま読む。
@DisplayName("order-service — delivery-status 리스너")
class DeliveryStatusKafkaListenerTest {

    private static final String EVENT =
            "{\"deliveryId\":3,\"orderId\":889196209423729897,\"customerId\":7,\"status\":\"OUT_FOR_DELIVERY\","
            + "\"stage\":\"IN_TRANSIT\",\"worthNotifying\":true,\"occurredAt\":\"2026-09-19T01:02:03\","
            + "\"eventId\":\"delivery:889196209423729897:OUT_FOR_DELIVERY\"}";

    @Test
    @DisplayName("orderId·status·stage 와 원장 키(배송 건 · 상태)를 서비스에 넘긴다 — 큰 TSID 도 정확히")
    void passesFieldsThrough() {
        OrderDeliveryStatusService service = mock(OrderDeliveryStatusService.class);
        new DeliveryStatusKafkaListener(service, com.project.common.json.PlainJson.MAPPER, com.project.common.outbox.OutboxTraceContext.NOOP).received(List.of(EVENT), null);

        verify(service).apply(889196209423729897L, "OUT_FOR_DELIVERY", "IN_TRANSIT", "delivery-status:3:OUT_FOR_DELIVERY");
    }

    @Test
    @DisplayName("깨진 레코드는 그 인덱스만 실패로 표시하고 앞의 것은 처리된다")
    void brokenRecordIsIsolated() {
        OrderDeliveryStatusService service = mock(OrderDeliveryStatusService.class);
        DeliveryStatusKafkaListener listener = new DeliveryStatusKafkaListener(service, com.project.common.json.PlainJson.MAPPER, com.project.common.outbox.OutboxTraceContext.NOOP);

        assertThatThrownBy(() -> listener.received(List.of(EVENT, "not json"), null))
                .isInstanceOf(BatchListenerFailedException.class)
                .satisfies(e -> assertThat(((BatchListenerFailedException) e).getIndex()).isEqualTo(1));
        verify(service).apply(anyLong(), eq("OUT_FOR_DELIVERY"), anyString(), anyString());
    }

    @Test
    @DisplayName("orderId 가 없는 이벤트는 경고만 남기고 넘어간다")
    void missingOrderIdIsSkipped() {
        OrderDeliveryStatusService service = mock(OrderDeliveryStatusService.class);
        new DeliveryStatusKafkaListener(service, com.project.common.json.PlainJson.MAPPER, com.project.common.outbox.OutboxTraceContext.NOOP)
                .received(List.of("{\"status\":\"DELIVERED\",\"stage\":\"DELIVERED\"}"), null);

        verify(service, never()).apply(anyLong(), anyString(), anyString(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("🔴 낙관적 락 충돌은 그 레코드의 실패로 알린다 — 삼키면 마지막 이벤트(DELIVERED)는 다시 오지 않아 사라진다")
    void optimisticLockIsRetried() {
        // 예전에는 '다음 이벤트가 다시 판정한다' 며 삼켰다. 원장 기록도 같은 트랜잭션이라 함께 롤백되므로 그 이벤트는 흔적 없이 사라졌고,
        // DELIVERED 뒤에는 다음 이벤트가 없다 — 주문이 배송 완료가 되지 않고 매출 인식(원장)도 빠진다. 일시 실패로 다시 시도한다(DltRetryPolicy).
        // [JA] 以前は握りつぶしていた。台帳の記録も同じトランザクションで巻き戻るため、そのイベントは跡形もなく消えた。
        OrderDeliveryStatusService service = mock(OrderDeliveryStatusService.class);
        when(service.apply(anyLong(), anyString(), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(true)
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("busy"));
        DeliveryStatusKafkaListener listener = new DeliveryStatusKafkaListener(service, com.project.common.json.PlainJson.MAPPER,
                com.project.common.outbox.OutboxTraceContext.NOOP);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.received(List.of(EVENT, EVENT), null))
                .isInstanceOf(org.springframework.kafka.listener.BatchListenerFailedException.class)
                .satisfies(e -> {
                    org.assertj.core.api.Assertions.assertThat(
                            ((org.springframework.kafka.listener.BatchListenerFailedException) e).getIndex()).isEqualTo(1);
                    org.assertj.core.api.Assertions.assertThat(com.project.common.kafka.DltRetryPolicy.isTransient(e))
                            .as("일시 실패로 분류돼 약 3분 다시 시도한다").isTrue();
                });
    }

    @Test
    @DisplayName("배송 건 번호가 없는 옛 이벤트는 원장 없이(키 null) — 예전 동작")
    void noDeliveryIdMeansNoLedger() {
        OrderDeliveryStatusService service = mock(OrderDeliveryStatusService.class);
        new DeliveryStatusKafkaListener(service, com.project.common.json.PlainJson.MAPPER, com.project.common.outbox.OutboxTraceContext.NOOP)
                .received(List.of("{\"orderId\":5,\"status\":\"DELIVERED\",\"stage\":\"DELIVERED\"}"), null);

        verify(service).apply(5L, "DELIVERED", "DELIVERED", null);
    }
}
