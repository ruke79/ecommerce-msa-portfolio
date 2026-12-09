package com.project.delivery_service.config;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.delivery_service.carrier.CarrierAdapter;
import com.project.delivery_service.carrier.KoreaPostCarrierAdapter;
import com.project.delivery_service.carrier.SimulatedCarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackCarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackClient;

import lombok.extern.slf4j.Slf4j;

/**
 * 택배사 어댑터 등록.
 *
 * <p>새 택배사를 추가할 때 여기에 빈을 하나 더하면 {@code CarrierRegistry} 가 자동으로
 * 인식한다 — 스케줄러·상태 판정·화면은 손대지 않는다(docs/25 §4.2).
 *
 * <p>[JA] 宅配業者アダプターの登録。
 * <p>新しい宅配業者を追加するときここに Bean を一つ足せば {@code CarrierRegistry} が自動で認識する — スケジューラー・状態判定・画面には手を付けない(docs/25 §4.2)。
 */
@Slf4j
@Configuration
public class CarrierConfig {

    @Value("${delivery.carriers.koreapost.base-url:https://apis.data.go.kr/1721000/TrackingInfoService/getTrackingInfo}")
    private String koreaPostBaseUrl;

    @Value("${delivery.carriers.koreapost.service-key:}")
    private String koreaPostServiceKey;

    @Value("${delivery.carriers.koreapost.field.events-path:response.body.items.item}")
    private String eventsPath;

    @Value("${delivery.carriers.koreapost.field.time:dlvyDate}")
    private String timeField;

    @Value("${delivery.carriers.koreapost.field.status:dlvySttus}")
    private String statusField;

    @Value("${delivery.carriers.koreapost.field.location:nowLc}")
    private String locationField;

    @Value("${delivery.carriers.koreapost.field.description:dlvyNm}")
    private String descriptionField;

    @Value("${delivery.carriers.simulated.enabled:true}")
    private boolean simulatedEnabled;

    @Value("${delivery.carriers.simulated.step-duration-ms:21600000}")
    private long simulatedStepMs;

    /**
     * 우체국.
     *
     * <p>서비스키가 없어도 빈은 만든다 — 없으면 호출 시 "키가 설정되지 않았다"는 영구 실패를
     * 돌려준다. 빈을 아예 안 만들면 그 택배사로 등록된 배송이 <b>이유 없이 갱신되지 않는</b>
     * 상태가 되고, 그건 진단이 훨씬 어렵다.
     *
     * <p>[JA] 郵便局。
     * <p>サービスキーがなくても Bean は作る — なければ呼び出し時に「キーが設定されていない」という永続的な失敗を返す。Bean をまったく作らないとその宅配業者で登録された配送が<b>理由なく更新されない</b>状態になり、それは診断がはるかに難しい。
     */
    @Bean
    public CarrierAdapter koreaPostCarrierAdapter(ObjectMapper objectMapper) {
        if (koreaPostServiceKey == null || koreaPostServiceKey.isBlank()) {
            log.warn("우체국 서비스키가 없습니다 — 실제 조회는 실패합니다 "
                    + "(DELIVERY_KOREAPOST_SERVICE_KEY). 개발에는 SIMULATED 택배사를 쓰세요.");
        }
        return new KoreaPostCarrierAdapter(
                koreaPostBaseUrl, koreaPostServiceKey,
                new KoreaPostCarrierAdapter.FieldMapping(
                        eventsPath, timeField, statusField, locationField, descriptionField),
                Duration.ofSeconds(5), objectMapper);
    }

    // ── 17TRACK(일본 택배사 — docs/108 §8-1) ──
    @Value("${delivery.carriers.seventeen-track.base-url:https://api.17track.net/track/v2.4}")
    private String seventeenTrackBaseUrl;

    @Value("${delivery.carriers.seventeen-track.api-key:}")
    private String seventeenTrackApiKey;

    /**
     * 계정 단위 초당 3 — 파드마다 이 값, 파드 <b>최대</b> 수(HPA maxReplicas) × 이 값 ≤ 3(delivery 최대 3 → 1.0). 🐛 예전 1.5 는 평소 파드 둘
     * 기준이라 HPA 가 셋으로 늘리면 초당 4.5 였다(2026-12-07 18:05 UTC 실습 — 밀림 비우기의 CPU 로 늘었다). 가드 {@code SeventeenTrackRateGuardTest}.
     */
    @Value("${delivery.carriers.seventeen-track.rate-per-second:1.0}")
    private double seventeenTrackRate;

    /** 한 요청의 송장 수(1 ~ 40). */
    @Value("${delivery.carriers.seventeen-track.numbers-per-request:40}")
    private int seventeenTrackNumbersPerRequest = SeventeenTrackClient.MAX_NUMBERS_PER_REQUEST;

    /** 조회 주기 상한(초) — 0 = 없음(운영). 실습 모의 서버만 {@code ops/53 carriermock on} 이 한 단계 초로 건다(docs/108 §8-3-4). */
    @Value("${delivery.carriers.seventeen-track.poll-interval-cap-seconds:0}")
    private long seventeenTrackPollCapSeconds;

    @Value("${delivery.carriers.seventeen-track.keys.yamato:100062}")
    private int yamatoKey;

    @Value("${delivery.carriers.seventeen-track.keys.sagawa:100040}")
    private int sagawaKey;

    @Value("${delivery.carriers.seventeen-track.keys.japan-post:10021}")
    private int japanPostKey;

    /**
     * 17TRACK 클라이언트 — 택배사 셋이 같이 쓴다(초당 상한이 계정 단위). 키가 없어도 만든다(우체국과 같은 이유 — 조회가 영구 실패로 남는다).
     * 상한을 기다리는 것은 2초까지 — 폴러는 파드마다 스레드 하나라 그보다 길면 묶음 전체가 늦어진다.
     */
    @Bean
    public SeventeenTrackClient seventeenTrackClient(ObjectMapper objectMapper) {
        if (seventeenTrackApiKey == null || seventeenTrackApiKey.isBlank()) {
            log.warn("17TRACK API 키가 없습니다 — 야마토 · 사가와 · 일본우편 조회는 실패합니다(DELIVERY_17TRACK_API_KEY)");
        }
        return new SeventeenTrackClient(seventeenTrackBaseUrl, seventeenTrackApiKey, seventeenTrackRate,
                Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10), objectMapper, seventeenTrackNumbersPerRequest);
    }

    @Bean
    public CarrierAdapter yamatoCarrierAdapter(SeventeenTrackClient client) {
        return new SeventeenTrackCarrierAdapter("YAMATO", yamatoKey, client, Duration.ofSeconds(seventeenTrackPollCapSeconds));
    }

    @Bean
    public CarrierAdapter sagawaCarrierAdapter(SeventeenTrackClient client) {
        return new SeventeenTrackCarrierAdapter("SAGAWA", sagawaKey, client, Duration.ofSeconds(seventeenTrackPollCapSeconds));
    }

    @Bean
    public CarrierAdapter japanPostCarrierAdapter(SeventeenTrackClient client) {
        return new SeventeenTrackCarrierAdapter("JAPAN_POST", japanPostKey, client, Duration.ofSeconds(seventeenTrackPollCapSeconds));
    }

    /**
     * 시뮬레이터. 실제 택배사 없이 결제→배송→추적→알림 전 경로를 돌려 보기 위한 것이다.
     * 운영에서는 끈다.
     *
     * <p>[JA] シミュレーター。実際の宅配業者なしで 決済→配送→追跡→通知 の全経路を回してみるためのもの。運用では無効にする。
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "delivery.carriers.simulated.enabled", havingValue = "true", matchIfMissing = true)
    public CarrierAdapter simulatedCarrierAdapter() {
        return new SimulatedCarrierAdapter(Duration.ofMillis(simulatedStepMs), null);
    }
}
