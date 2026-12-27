package com.project.delivery_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;

import tools.jackson.databind.json.JsonMapper;
import com.project.delivery_service.carrier.CarrierRegistry;
import com.project.delivery_service.carrier.SeventeenTrackCarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackClient;
import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.DeliveryEvent;
import com.project.delivery_service.domain.DeliveryStatus;
import com.project.delivery_service.domain.Shipment;
import com.project.delivery_service.publisher.DeliveryStatusPublisher;
import com.project.delivery_service.repository.DeliveryEventRepository;
import com.project.delivery_service.repository.ShipmentRepository;
import com.project.delivery_service.service.SeventeenTrackWebhookService.Outcome;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 17TRACK 푸시(웹훅) — 서명이 맞을 때만 · 폴링과 같은 길로 반영 · 모르는 것은 200 으로 흘림(docs/108 §8-3 ②).
 *
 * <p>[JA] 17TRACK のプッシュ — 署名が合う時だけ · ポーリングと同じ経路で反映 · 知らないものは 200 で流す。
 */
@DisplayName("17TRACK 웹훅 — 서명 · 반영 · 결과")
class SeventeenTrackWebhookTest {

    private static final String KEY = "webhook-key";
    private static final int YAMATO = 100062;
    private static final int KOREA_POST = 11054;

    private final JsonMapper om = com.project.common.json.PlainJson.MAPPER;
    private ShipmentRepository shipments;
    private DeliveryStatusPublisher publisher;
    private SimpleMeterRegistry meters;
    private SeventeenTrackWebhookService service;
    private Shipment shipment;

    private static SeventeenTrackClient client(String key) {
        return new SeventeenTrackClient("http://unused", key, 3, Duration.ofSeconds(2),
                Duration.ofSeconds(1), Duration.ofSeconds(1), com.project.common.json.PlainJson.MAPPER);
    }

    private SeventeenTrackWebhookService service(SeventeenTrackClient client) {
        SeventeenTrackCarrierAdapter yamato = new SeventeenTrackCarrierAdapter("YAMATO", YAMATO, client);
        SeventeenTrackCarrierAdapter post = new SeventeenTrackCarrierAdapter("KOREA_POST", KOREA_POST, client);
        CarrierRegistry carriers = new CarrierRegistry(List.of(yamato, post));
        DeliveryEventRepository events = mock(DeliveryEventRepository.class);
        // 중복 제거는 저장된 이력의 키로 — 상자에 붙은 이벤트로 흉내 낸다(같은 이력이 두 번 와도 한 번만).
        // [JA] 重複除去は保存された履歴のキーで — 箱に付いたイベントで模倣する(同じ履歴が二度来ても一度だけ)。
        when(events.findDedupKeys(any())).thenAnswer(inv -> shipment.getEvents().stream()
                .map(DeliveryEvent::getDedupKey).collect(Collectors.toSet()));
        TrackingPoller poller = new TrackingPoller(shipments, events, carriers, publisher);
        @SuppressWarnings("unchecked")
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(meters);
        return new SeventeenTrackWebhookService(client, carriers, poller, om, provider);
    }

    @BeforeEach
    void setUp() {
        shipments = mock(ShipmentRepository.class);
        publisher = mock(DeliveryStatusPublisher.class);
        when(publisher.publishIfOverallChanged(any(), any())).thenCallRealMethod();
        meters = new SimpleMeterRegistry();
        Delivery delivery = Delivery.builder().orderId(1L).customerId(10L).recipientName("山田太郎")
                .addressLine1("東京都千代田区1-1").country("JP").build();
        shipment = delivery.addShipment(false);
        shipment.assignTracking("YAMATO", "CM-1-60-7", true);
        when(shipments.lockByTracking("YAMATO", "CM-1-60-7")).thenReturn(Optional.of(shipment));
        when(shipments.lockByTracking(eq("YAMATO"), eq("NOPE"))).thenReturn(Optional.empty());
        service = service(client(KEY));
    }

    private static String sign(String body, String key) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((body + "/" + key).getBytes(StandardCharsets.UTF_8)));
    }

    private static String updated(String number, int carrier, String subStatus) {
        return """
                {"event":"TRACKING_UPDATED","data":{"number":"%s","carrier":%d,"param":null,"tag":"",
                 "track_info":{"tracking":{"providers":[{"provider":{"key":%d},"events":[
                   {"time_iso":"2026-12-08T10:00:00+09:00","description":"荷物受付","location":"東京","sub_status":"InfoReceived"},
                   {"time_iso":"2026-12-08T15:00:00+09:00","description":"配達完了","location":"東京","sub_status":"%s"}]}]}}}}
                """.formatted(number, carrier, carrier, subStatus);
    }

    private double counted(Outcome o) {
        var c = meters.find("delivery.carrier.webhook").tag("result", o.name().toLowerCase()).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("🔴 서명이 맞는 '배달 완료' 푸시 → 상자 DELIVERED · 주문 발행 한 번, 같은 푸시를 또 받으면 이력도 발행도 늘지 않는다")
    void signedDeliveredPushIsApplied() throws Exception {
        String body = updated("CM-1-60-7", YAMATO, "Delivered_Other");
        assertThat(service.handle(body, sign(body, KEY))).isEqualTo(Outcome.CHANGED);
        assertThat(shipment.getStatus()).isEqualTo(DeliveryStatus.DELIVERED);
        assertThat(shipment.getEvents()).hasSize(2);
        verify(publisher, times(1)).publish(any(), eq(DeliveryStatus.DELIVERED));

        assertThat(service.handle(body, sign(body, KEY))).isEqualTo(Outcome.UNCHANGED);
        assertThat(shipment.getEvents()).as("같은 이력 두 번 — 한 번만").hasSize(2);
        verify(publisher, times(1)).publish(any(), eq(DeliveryStatus.DELIVERED));
        assertThat(counted(Outcome.CHANGED)).isEqualTo(1);
        assertThat(counted(Outcome.UNCHANGED)).isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 우체국 송장도 같은 길 — 17TRACK 키 11054 는 KOREA_POST 상자를 찾는다(야마토 상자를 건드리지 않음)")
    void koreaPostPushIsApplied() throws Exception {
        Delivery delivery = Delivery.builder().orderId(2L).customerId(20L).recipientName("홍길동")
                .addressLine1("서울시 중구 1").country("KR").build();
        Shipment postBox = delivery.addShipment(false);
        postBox.assignTracking("KOREA_POST", "6012345678901", true);
        when(shipments.lockByTracking("KOREA_POST", "6012345678901")).thenReturn(Optional.of(postBox));
        Shipment yamatoBox = shipment;
        shipment = postBox; // 중복 제거 흉내가 이 상자의 이력을 보게
        // [JA] 重複除去の模倣がこの箱の履歴を見るように

        String body = updated("6012345678901", KOREA_POST, "Delivered_Other");
        assertThat(service.handle(body, sign(body, KEY))).isEqualTo(Outcome.CHANGED);
        assertThat(postBox.getStatus()).isEqualTo(DeliveryStatus.DELIVERED);
        verify(shipments, never()).lockByTracking(eq("YAMATO"), anyString());
        assertThat(yamatoBox.getStatus()).isEqualTo(DeliveryStatus.INFO_RECEIVED);
    }

    @Test
    @DisplayName("🔴 서명이 틀리면(다른 키 · 본문 바꿈 · 없음) 상자를 읽지도 않는다 — 공개 경로라 누구나 POST 할 수 있다")
    void badSignatureTouchesNothing() throws Exception {
        String body = updated("CM-1-60-7", YAMATO, "Delivered_Other");
        assertThat(service.handle(body, sign(body, "other-key"))).isEqualTo(Outcome.BAD_SIGNATURE);
        assertThat(service.handle(body.replace("Delivered_Other", "Delivered_Signed"), sign(body, KEY))).isEqualTo(Outcome.BAD_SIGNATURE);
        assertThat(service.handle(body, null)).isEqualTo(Outcome.BAD_SIGNATURE);
        verify(shipments, never()).lockByTracking(anyString(), anyString());
        assertThat(shipment.getStatus()).isEqualTo(DeliveryStatus.INFO_RECEIVED);
        verify(publisher, never()).publish(any(), any());
        assertThat(counted(Outcome.BAD_SIGNATURE)).isEqualTo(3);
    }

    @Test
    @DisplayName("키가 없으면 받지 않는다(DISABLED → 503) — 빈 키로 서명을 맞춰 들어오지 못하게")
    void noKeyIsDisabled() throws Exception {
        SeventeenTrackWebhookService noKey = service(client(""));
        String body = updated("CM-1-60-7", YAMATO, "Delivered_Other");
        assertThat(noKey.handle(body, sign(body, ""))).isEqualTo(Outcome.DISABLED);
        verify(shipments, never()).lockByTracking(anyString(), anyString());
    }

    @Test
    @DisplayName("흘리는 것: 다른 사건(추적 멈춤) · 우리 표에 없는 택배사 키 · 우리 상자에 없는 송장 → 200 쪽, 형식 오류 → 400 쪽")
    void passesThroughWhatIsNotOurs() throws Exception {
        String stopped = "{\"event\":\"TRACKING_STOPPED\",\"data\":{\"number\":\"CM-1-60-7\",\"carrier\":100062}}";
        assertThat(service.handle(stopped, sign(stopped, KEY))).isEqualTo(Outcome.IGNORED);

        String otherCarrier = updated("CM-1-60-7", 3011, "Delivered_Other");
        assertThat(service.handle(otherCarrier, sign(otherCarrier, KEY))).isEqualTo(Outcome.UNKNOWN_CARRIER);

        String unknown = updated("NOPE", YAMATO, "Delivered_Other");
        assertThat(service.handle(unknown, sign(unknown, KEY))).isEqualTo(Outcome.UNKNOWN_SHIPMENT);

        String notJson = "not json";
        assertThat(service.handle(notJson, sign(notJson, KEY))).isEqualTo(Outcome.BAD_BODY);
        String noNumber = "{\"event\":\"TRACKING_UPDATED\",\"data\":{\"carrier\":100062}}";
        assertThat(service.handle(noNumber, sign(noNumber, KEY))).isEqualTo(Outcome.BAD_BODY);

        assertThat(shipment.getStatus()).isEqualTo(DeliveryStatus.INFO_RECEIVED);
        verify(publisher, never()).publish(any(), any());
    }

    @Test
    @DisplayName("HTTP 상태: 503 · 401 · 400 · 나머지 200, 우리 쪽 예외(잠금 대기 등)는 500 — 17TRACK 이 다시 보낸다")
    void httpStatuses() throws Exception {
        assertThat(com.project.delivery_service.controller.CarrierWebhookController.statusOf(Outcome.DISABLED)).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(com.project.delivery_service.controller.CarrierWebhookController.statusOf(Outcome.BAD_SIGNATURE)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(com.project.delivery_service.controller.CarrierWebhookController.statusOf(Outcome.BAD_BODY)).isEqualTo(HttpStatus.BAD_REQUEST);
        for (Outcome o : Set.of(Outcome.IGNORED, Outcome.UNKNOWN_CARRIER, Outcome.UNKNOWN_SHIPMENT, Outcome.UNCHANGED, Outcome.CHANGED)) {
            assertThat(com.project.delivery_service.controller.CarrierWebhookController.statusOf(o)).as(o.name()).isEqualTo(HttpStatus.OK);
        }

        when(shipments.lockByTracking("YAMATO", "CM-1-60-7"))
                .thenThrow(new org.springframework.dao.PessimisticLockingFailureException("lock timeout"));
        String body = updated("CM-1-60-7", YAMATO, "Delivered_Other");
        assertThatThrownBy(() -> service.handle(body, sign(body, KEY)))
                .isInstanceOf(org.springframework.dao.PessimisticLockingFailureException.class);
        var controller = new com.project.delivery_service.controller.CarrierWebhookController(service);
        assertThat(controller.seventeenTrack(body, sign(body, KEY)).getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }
}
