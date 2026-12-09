package com.project.delivery_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.project.delivery_service.carrier.CarrierAdapter;
import com.project.delivery_service.carrier.CarrierRegistry;
import com.project.delivery_service.carrier.TrackingResult;
import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.Shipment;
import com.project.delivery_service.publisher.DeliveryStatusPublisher;
import com.project.delivery_service.repository.DeliveryEventRepository;
import com.project.delivery_service.repository.ShipmentRepository;

/**
 * 추적 폴러의 처리량 — ① 묶음이 가득 차면(밀림) 쉬지 않고 다음 묶음 ② 한 번에 여럿을 묻는 택배사는 묶어서 부른다.
 *
 * <p>🐛 2026-12-07 실습 D(17TRACK 모의 서버): 폴러 천장이 분당 약 72건 — 송장 하나씩 초당 1.5 로 묻고 한 바퀴마다 60초를 쉬었다. 이번 상자
 * 9,091개는 앞 회차가 남긴 밀림에 막혀 한 번도 조회되지 않았다(docs/108 §8-3-3).
 *
 * <p>[JA] 追跡ポーラーの処理量 — ① バッチが満杯なら休まず次へ ② 複数を一度に問える会社はまとめて呼ぶ。以前は一件ずつ毎秒 1.5、一周ごとに 60 秒休み、
 *      天井が毎分約 72 件だった。
 */
@DisplayName("추적 폴러 — 밀림 비우기 · 묶음 조회")
class TrackingPollerBatchTest {

    private ShipmentRepository shipments;
    private CarrierAdapter batching;
    private TrackingPoller poller;
    private final List<List<String>> batchCalls = new ArrayList<>();

    @BeforeEach
    void setUp() {
        shipments = mock(ShipmentRepository.class);
        batching = mock(CarrierAdapter.class);
        when(batching.maxBatch()).thenReturn(40);
        when(batching.pollIntervalCap()).thenReturn(Optional.empty());
        when(batching.trackAll(any(), anyBoolean())).thenAnswer(i -> {
            List<String> numbers = i.getArgument(0);
            batchCalls.add(List.copyOf(numbers));
            Map<String, TrackingResult> out = new LinkedHashMap<>();
            numbers.forEach(n -> out.put(n, TrackingResult.notFound()));
            return out;
        });
        CarrierRegistry carriers = mock(CarrierRegistry.class);
        when(carriers.find("YAMATO")).thenReturn(Optional.of(batching));

        poller = new TrackingPoller(shipments, mock(DeliveryEventRepository.class), carriers, mock(DeliveryStatusPublisher.class));
        ReflectionTestUtils.setField(poller, "batchSize", 60);
    }

    private List<Shipment> boxes(int from, int count) {
        List<Shipment> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long id = from + i;
            Delivery d = Delivery.builder().orderId(id).customerId(10L).recipientName("홍길동")
                    .addressLine1("東京都").country("KR").build();
            Shipment s = d.addShipment(false);
            s.assignTracking("YAMATO", "CM-1-60-" + id, true);
            ReflectionTestUtils.setField(s, "shipmentId", id);
            when(shipments.findById(id)).thenReturn(Optional.of(s));
            list.add(s);
        }
        return list;
    }

    @Test
    @DisplayName("🔴 묶음이 가득 차면 쉬지 않고 다음 묶음 — 덜 찬 묶음에서 멈춘다(60 + 60 + 10 = 한 주기에 130)")
    void drainsWhileBatchesAreFull() {
        List<Shipment> a = boxes(1, 60), b = boxes(101, 60), c = boxes(201, 10);
        when(shipments.claimDueForPolling(any(), any())).thenReturn(a, b, c, List.of());

        poller.poll();

        verify(shipments, times(3)).claimDueForPolling(any(), any());
    }

    @Test
    @DisplayName("밀림 비우기를 끄면(drain-max-ms 0) 한 주기에 한 묶음 — 예전 동작")
    void drainCanBeDisabled() {
        ReflectionTestUtils.setField(poller, "drainMaxMs", 0L);
        List<Shipment> a = boxes(1, 60), b = boxes(101, 60);
        when(shipments.claimDueForPolling(any(), any())).thenReturn(a, b);

        poller.poll();

        verify(shipments, times(1)).claimDueForPolling(any(), any());
    }

    @Test
    @DisplayName("🔴 한 번에 여럿을 묻는 택배사는 묶어서(59개 → 40 + 19, 하나씩 부르지 않는다)")
    void batchesCallsForBatchingCarrier() {
        List<Shipment> a = boxes(1, 59);
        when(shipments.claimDueForPolling(any(), any())).thenReturn(a, List.of());

        poller.poll();

        assertThat(batchCalls).extracting(List::size).containsExactly(40, 19);
        verify(batching, never()).track(any(), anyBoolean());
    }
}
