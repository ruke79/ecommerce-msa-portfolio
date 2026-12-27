package com.project.delivery_service.carrier;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;
import com.project.delivery_service.domain.DeliveryStatus;

/**
 * 17TRACK 응답 → 표준 이벤트 · 상태, 초당 상한(docs/108 §8-1). HTTP 와 맞물림은 {@link SeventeenTrackMockContractTest}(컨테이너).
 *
 * <p>[JA] 17TRACK 応答 → 標準イベント · 状態、毎秒上限。HTTP との噛み合いはコンテナ試験。
 */
@DisplayName("17TRACK 클라이언트 — 상태 매핑 · 이벤트 · 초당 상한")
class SeventeenTrackClientTest {

    private final JsonMapper om = com.project.common.json.PlainJson.MAPPER;

    private SeventeenTrackClient client() {
        return new SeventeenTrackClient("http://unused", "k", 3, Duration.ofSeconds(2),
                Duration.ofSeconds(1), Duration.ofSeconds(1), om);
    }

    @Test
    @DisplayName("하위 상태 → 표준 상태: 집화 · 통관 · 배달 출발 · 실패 · 완료 · 반송 · 예외, 받으러 오기는 이동 중, 모르는 값은 이동 중")
    void mapsSubStatus() {
        assertThat(SeventeenTrackClient.mapStatus("InfoReceived", null)).isEqualTo(DeliveryStatus.INFO_RECEIVED);
        assertThat(SeventeenTrackClient.mapStatus("InTransit_PickedUp", null)).isEqualTo(DeliveryStatus.PICKED_UP);
        assertThat(SeventeenTrackClient.mapStatus("InTransit_Arrival", null)).isEqualTo(DeliveryStatus.IN_TRANSIT);
        assertThat(SeventeenTrackClient.mapStatus("InTransit_CustomsProcessing", null)).isEqualTo(DeliveryStatus.CUSTOMS_HOLD);
        assertThat(SeventeenTrackClient.mapStatus("InTransit_CustomsRequiringInformation", null)).isEqualTo(DeliveryStatus.CUSTOMS_HOLD);
        assertThat(SeventeenTrackClient.mapStatus("InTransit_CustomsReleased", null)).isEqualTo(DeliveryStatus.CUSTOMS_CLEARED);
        assertThat(SeventeenTrackClient.mapStatus("OutForDelivery_Other", null)).isEqualTo(DeliveryStatus.OUT_FOR_DELIVERY);
        assertThat(SeventeenTrackClient.mapStatus("DeliveryFailure_NoBody", null)).isEqualTo(DeliveryStatus.ATTEMPT_FAILED);
        assertThat(SeventeenTrackClient.mapStatus("Delivered_Other", null)).isEqualTo(DeliveryStatus.DELIVERED);
        assertThat(SeventeenTrackClient.mapStatus("Exception_Returned", null)).isEqualTo(DeliveryStatus.RETURNED);
        assertThat(SeventeenTrackClient.mapStatus("Exception_Returning", null)).isEqualTo(DeliveryStatus.EXCEPTION);
        assertThat(SeventeenTrackClient.mapStatus("Exception_Lost", null)).isEqualTo(DeliveryStatus.EXCEPTION);
        assertThat(SeventeenTrackClient.mapStatus("Expired_Other", null)).isEqualTo(DeliveryStatus.EXCEPTION);
        assertThat(SeventeenTrackClient.mapStatus("AvailableForPickup_Other", null)).isEqualTo(DeliveryStatus.IN_TRANSIT);
        assertThat(SeventeenTrackClient.mapStatus("SomethingNew_X", null)).isEqualTo(DeliveryStatus.IN_TRANSIT);
        // 하위 상태가 없으면 단계로
        // [JA] サブ状態がなければ段階で
        assertThat(SeventeenTrackClient.mapStatus(null, "Delivered")).isEqualTo(DeliveryStatus.DELIVERED);
        assertThat(SeventeenTrackClient.mapStatus(null, "PickedUp")).isEqualTo(DeliveryStatus.PICKED_UP);
    }

    @Test
    @DisplayName("이벤트: time_iso 의 오프셋을 UTC 로 · 택배사 둘의 이벤트를 시각 순으로 · 시각 없는 이벤트는 버린다 · 예상 도착")
    void parsesEventsAcrossProviders() throws Exception {
        String json = """
                {"latest_status":{"status":"InTransit","sub_status":"InTransit_Arrival"},
                 "time_metrics":{"estimated_delivery_date":{"source":"Official","from":null,"to":"2026-12-09T00:00:00+09:00"}},
                 "tracking":{"providers":[
                   {"provider":{"key":100062},"events":[
                     {"time_iso":"2026-12-07T18:00:00+09:00","time_utc":"2026-12-07T09:00:00Z","description":"輸送中","location":"大阪","stage":"Arrival","sub_status":"InTransit_Arrival"},
                     {"time_iso":null,"time_utc":null,"description":"時刻なし","sub_status":"InTransit_Other"}]},
                   {"provider":{"key":10021},"events":[
                     {"time_iso":"2026-12-07T10:00:00+09:00","description":"荷物受付","location":"東京","stage":"InfoReceived","sub_status":"InfoReceived"}]}]}}
                """;
        TrackingResult r = client().parseTrackInfo(om.readTree(json));
        assertThat(r.isOk()).isTrue();
        assertThat(r.events()).extracting(TrackingEvent::status)
                .containsExactly(DeliveryStatus.INFO_RECEIVED, DeliveryStatus.IN_TRANSIT);
        assertThat(r.events().get(0).occurredAt()).isEqualTo(LocalDateTime.of(2026, 12, 7, 1, 0));
        assertThat(r.events().get(1).occurredAt()).isEqualTo(LocalDateTime.of(2026, 12, 7, 9, 0));
        assertThat(r.events().get(1).rawStatus()).isEqualTo("InTransit_Arrival");
        assertThat(r.events().get(1).location()).isEqualTo("大阪");
        assertThat(r.estimatedAt()).isEqualTo(LocalDateTime.of(2026, 12, 8, 15, 0));
    }

    @Test
    @DisplayName("웹훅 서명: sign = SHA-256(본문 + \"/\" + 키) 16진수 — 대문자도 받음 · 본문 한 글자 · 다른 키 · 빈 서명 · 키 없음은 거절")
    void webhookSignature() {
        String body = "{\"event\":\"TRACKING_UPDATED\"}";
        // 기대값은 이 시험 밖에서 계산한 것(python hashlib.sha256(b'<본문>/k')) — 구현을 그대로 베끼지 않으려고.
        // [JA] 期待値はこのテストの外で計算したもの(python hashlib.sha256(b'<本文>/k')) — 実装をそのまま写さないため。
        String sign = "459f350518d77fe1fbd9f8c5652b2d5f309f249f5326e9135f3b13afeb466485";
        assertThat(client().signatureMatches(body, sign)).isTrue();
        assertThat(client().signatureMatches(body, sign.toUpperCase())).isTrue();
        assertThat(client().signatureMatches(body + " ", sign)).as("본문을 다시 쓰면 안 맞는다").isFalse();
        assertThat(new SeventeenTrackClient("http://unused", "other", 3, Duration.ofSeconds(2),
                Duration.ofSeconds(1), Duration.ofSeconds(1), om).signatureMatches(body, sign)).isFalse();
        assertThat(client().signatureMatches(body, "")).isFalse();
        assertThat(client().signatureMatches(body, null)).isFalse();
        assertThat(new SeventeenTrackClient("http://unused", "", 3, Duration.ofSeconds(2),
                Duration.ofSeconds(1), Duration.ofSeconds(1), om).signatureMatches(body, sign)).as("키 없음").isFalse();
    }

    @Test
    @DisplayName("이벤트가 하나도 없으면(택배사 아직 모름) '아직 없음'")
    void noEventsIsNotFound() throws Exception {
        TrackingResult r = client().parseTrackInfo(om.readTree(
                "{\"latest_status\":{\"status\":\"NotFound\"},\"tracking\":{\"providers\":[]}}"));
        assertThat(r.status()).isEqualTo(TrackingResult.Status.NOT_FOUND);
    }

    @Test
    @DisplayName("키가 없으면 부르지 않고 영구 실패(조용히 빈 결과를 주지 않는다)")
    void missingKeyIsPermanent() {
        var c = new SeventeenTrackClient("http://127.0.0.1:9", "", 3, Duration.ofSeconds(2),
                Duration.ofSeconds(1), Duration.ofSeconds(1), om);
        TrackingResult r = c.track("X1", 100062);
        assertThat(r.status()).isEqualTo(TrackingResult.Status.PERMANENT);
        assertThat(r.detail()).contains("DELIVERY_17TRACK_API_KEY");
    }

    @Test
    @DisplayName("초당 상한: 초당 2 면 요청 사이 0.5초를 기다리고, 기다림이 상한(1초)을 넘는 요청은 부르지 않는다")
    void rateLimitSpacesAndRefusesLongWaits() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        List<Long> slept = new ArrayList<>();
        var c = new SeventeenTrackClient("http://unused", "k", 2, Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofSeconds(1), om, now::get, slept::add);
        assertThat(c.acquire()).isTrue();      // 바로
        // [JA] すぐ
        assertThat(c.acquire()).isTrue();      // 0.5초 기다림
        // [JA] 0.5 秒待つ
        assertThat(c.acquire()).isTrue();      // 1.0초 기다림(상한과 같음)
        // [JA] 1.0 秒待つ(上限と同じ)
        assertThat(c.acquire()).isFalse();     // 1.5초 — 부르지 않는다
        // [JA] 1.5 秒 — 呼ばない
        assertThat(slept).containsExactly(500_000_000L, 1_000_000_000L);
        now.addAndGet(2_000_000_000L);         // 시간이 지나면 다시 바로
        // [JA] 時間が経てばまたすぐ
        assertThat(c.acquire()).isTrue();
        assertThat(slept).hasSize(2);
    }
}
