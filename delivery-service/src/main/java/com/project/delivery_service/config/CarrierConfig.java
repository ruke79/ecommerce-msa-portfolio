package com.project.delivery_service.config;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.delivery_service.carrier.CarrierAdapter;
import com.project.delivery_service.carrier.SimulatedCarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackCarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackClient;

import lombok.extern.slf4j.Slf4j;

/**
 * 택배사 어댑터 등록.
 *
 * <p>새 택배사를 추가할 때 여기에 빈을 하나 더하면 {@code CarrierRegistry} 가 자동으로
 * 인식한다 — 스케줄러·상태 판정·화면은 손대지 않는다(docs/25 §4.2).
 * <p>[JA] 宅配業者アダプターの登録。
 * <p>新しい宅配業者を追加するときここに Bean を一つ足せば {@code CarrierRegistry} が自動で認識する — スケジューラー・状態判定・画面には手を付けない(docs/25 §4.2)。
 */
@Slf4j
@Configuration
public class CarrierConfig {

    @Value("${delivery.carriers.simulated.enabled:true}")
    private boolean simulatedEnabled;

    @Value("${delivery.carriers.simulated.step-duration-ms:21600000}")
    private long simulatedStepMs;

    // ── 17TRACK(일본 택배사 — docs/108 §8-1) ──
    // [JA] ── 17TRACK(日本の宅配業者 — docs/108 §8-1) ──
    @Value("${delivery.carriers.seventeen-track.base-url:https://api.17track.net/track/v2.4}")
    private String seventeenTrackBaseUrl;

    @Value("${delivery.carriers.seventeen-track.api-key:}")
    private String seventeenTrackApiKey;

    /**
     * 계정 단위 초당 3 — 파드마다 이 값, 파드 <b>최대</b> 수(HPA maxReplicas) × 이 값 ≤ 3(delivery 최대 3 → 1.0). 🐛 예전 1.5 는 평소 파드 둘
     * 기준이라 HPA 가 셋으로 늘리면 초당 4.5 였다(2026-12-07 18:05 UTC 실습 — 밀림 비우기의 CPU 로 늘었다). 가드 {@code SeventeenTrackRateGuardTest}.
     * [JA] アカウント単位で毎秒 3 — Pod ごとにこの値、Pod の<b>最大</b>数(HPA maxReplicas) × この値 ≤ 3(delivery 最大 3 → 1.0)。🐛 以前の 1.5 は普段の Pod 2 つ基準で、HPA が 3 つに増やすと毎秒 4.5 だった(2026-12-07 18:05 UTC 実習 — 滞留消化の CPU で増えた)。ガード {@code SeventeenTrackRateGuardTest}。
     */
    @Value("${delivery.carriers.seventeen-track.rate-per-second:1.0}")
    private double seventeenTrackRate;

    /** 한 요청의 송장 수(1 ~ 40). */
    // [JA] 一回のリクエストの送り状数(1 ~ 40)。
    @Value("${delivery.carriers.seventeen-track.numbers-per-request:40}")
    private int seventeenTrackNumbersPerRequest = SeventeenTrackClient.MAX_NUMBERS_PER_REQUEST;

    /** 조회 주기 상한(초) — 0 = 없음(운영). 실습 모의 서버만 {@code ops/53 carriermock on} 이 한 단계 초로 건다(docs/108 §8-3-4). */
    // [JA] 照会周期の上限(秒) — 0 = なし(運用)。実習のモックサーバーのみ {@code ops/53 carriermock on} が 1 段階の秒数で設定する(docs/108 §8-3-4)。
    @Value("${delivery.carriers.seventeen-track.poll-interval-cap-seconds:0}")
    private long seventeenTrackPollCapSeconds;

    @Value("${delivery.carriers.seventeen-track.keys.yamato:100062}")
    private int yamatoKey;

    @Value("${delivery.carriers.seventeen-track.keys.sagawa:100040}")
    private int sagawaKey;

    @Value("${delivery.carriers.seventeen-track.keys.japan-post:10021}")
    private int japanPostKey;

    /** 한국 우체국 국내 소포(17TRACK 'ePOST (인터넷우체국)(Domestic)'). 국제(EMS)는 11051 — 우리는 국내만 보낸다. */
    // [JA] 韓国郵便局の国内小包(17TRACK 'ePOST (인터넷우체국)(Domestic)')。国際(EMS)は 11051 — うちは国内のみ送る。
    @Value("${delivery.carriers.seventeen-track.keys.korea-post:11054}")
    private int koreaPostKey;

    /**
     * 17TRACK 클라이언트 — 택배사 셋이 같이 쓴다(초당 상한이 계정 단위). 키가 없어도 만든다(우체국과 같은 이유 — 조회가 영구 실패로 남는다).
     * 상한을 기다리는 것은 2초까지 — 폴러는 파드마다 스레드 하나라 그보다 길면 묶음 전체가 늦어진다.
     * [JA] 17TRACK クライアント — 宅配業者 3 社が共用する(毎秒上限がアカウント単位)。キーがなくても作る(郵便局と同じ理由 — 照会が永久失敗として残る)。上限の待機は 2 秒まで — ポーラーは Pod ごとにスレッド 1 つなので、それより長いとバッチ全体が遅れる。
     */
    @Bean
    public SeventeenTrackClient seventeenTrackClient(ObjectMapper objectMapper) {
        if (seventeenTrackApiKey == null || seventeenTrackApiKey.isBlank()) {
            log.warn("17TRACK API 키가 없습니다 — 야마토 · 사가와 · 일본우편 · 우체국 조회는 실패합니다(DELIVERY_17TRACK_API_KEY)");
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
     * 우체국(한국) — 17TRACK 으로(2026-12-08). 예전 전용 어댑터는 실제 키 없이 짠 추측 형식(apis.data.go.kr JSON)이었는데, 실제 우체국
     * 종추적 API 는 다른 주소 · XML 만 · <b>HTTP 만</b>(443 연결 없음 — 서비스키가 평문으로 지나가고, 나가는 연결 정책 public 은 443 만,
     * B-117)이라 17TRACK 의 한국 우체국으로 바꿨다(웹훅 · 서명 · 중복 제거를 함께 쓴다). docs/108 §8-3-19.
     * [JA] 韓国郵便 — 17TRACK 経由。公式 API は HTTP のみ(キーが平文 · egress は 443 のみ)のため。
     */
    @Bean
    public CarrierAdapter koreaPostCarrierAdapter(SeventeenTrackClient client) {
        return new SeventeenTrackCarrierAdapter("KOREA_POST", koreaPostKey, client, Duration.ofSeconds(seventeenTrackPollCapSeconds));
    }

    /**
     * 시뮬레이터. 실제 택배사 없이 결제→배송→추적→알림 전 경로를 돌려 보기 위한 것이다.
     * 운영에서는 끈다.
     * <p>[JA] シミュレーター。実際の宅配業者なしで 決済→配送→追跡→通知 の全経路を回してみるためのもの。運用では無効にする。
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "delivery.carriers.simulated.enabled", havingValue = "true", matchIfMissing = true)
    public CarrierAdapter simulatedCarrierAdapter() {
        return new SimulatedCarrierAdapter(Duration.ofMillis(simulatedStepMs), null);
    }
}
