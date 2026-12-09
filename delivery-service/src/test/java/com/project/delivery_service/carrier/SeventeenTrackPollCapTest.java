package com.project.delivery_service.carrier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.Shipment;

/**
 * 17TRACK 조회 주기 상한 — 운영(상한 없음)은 상태별 기본 주기, 실습 모의 서버(한 단계 60초)는 그 상한.
 *
 * <p>🐛 2026-12-07 18:18 UTC 실습 D: 밀림이 0 이 되자 첫 조회가 바로 '접수' 를 받아 다음 조회가 6시간 뒤로 —
 * 모의 서버는 4분이면 배달 완료인데 '택배 완료 → 주문 DELIVERED' 가 0건이었다(docs/108 §8-3-4).
 *
 * <p>[JA] 17TRACK の照会周期の上限 — 本番(上限なし)は状態別の既定周期、実習モック(一段 60 秒)はその上限。
 */
@DisplayName("17TRACK 조회 주기 상한")
class SeventeenTrackPollCapTest {

    private static Shipment trackedBox() {
        Delivery d = Delivery.builder().orderId(1L).customerId(10L).recipientName("홍길동")
                .addressLine1("東京都").country("KR").build();
        Shipment s = d.addShipment(false);
        s.assignTracking("YAMATO", "CM-1-60-1", true);
        return s;
    }

    @Test
    @DisplayName("🔴 상한 60초를 걸면 '접수' 뒤 다음 조회도 60초 안 — 6시간을 기다리지 않는다")
    void capShortensNextPoll() {
        SeventeenTrackCarrierAdapter adapter =
                new SeventeenTrackCarrierAdapter("YAMATO", 100062, mock(SeventeenTrackClient.class), Duration.ofSeconds(60));
        assertThat(adapter.pollIntervalCap()).contains(Duration.ofSeconds(60));

        Shipment box = trackedBox();
        box.recordSyncSuccess(adapter.pollIntervalCap().orElse(null));
        assertThat(box.getNextPollAt()).isBefore(LocalDateTime.now(ZoneOffset.UTC).plusSeconds(61));
    }

    @Test
    @DisplayName("운영 기본(상한 없음 · 0) — 상태별 기본 주기 그대로(접수 뒤 몇 시간)")
    void noCapInProduction() {
        SeventeenTrackClient client = mock(SeventeenTrackClient.class);
        assertThat(new SeventeenTrackCarrierAdapter("YAMATO", 100062, client).pollIntervalCap()).isEmpty();
        SeventeenTrackCarrierAdapter zero = new SeventeenTrackCarrierAdapter("YAMATO", 100062, client, Duration.ZERO);
        assertThat(zero.pollIntervalCap()).isEmpty();

        Shipment box = trackedBox();
        box.recordSyncSuccess(zero.pollIntervalCap().orElse(null));
        assertThat(box.getNextPollAt()).isAfter(LocalDateTime.now(ZoneOffset.UTC).plusHours(1));
    }
}
