package com.project.delivery_service.carrier;

/**
 * 17TRACK 을 거쳐 묻는 택배사 하나 — 우리 택배사 코드(carrier 표) ↔ 17TRACK 숫자 키.
 *
 * <p>택배사마다 이 객체 하나, 클라이언트(키 · 초당 상한)는 모두 같은 것을 쓴다 — 초당 상한이 계정 단위라서다.
 *
 * <p>[JA] 17TRACK 経由で問い合わせる宅配会社一つ — 当方のコード ↔ 17TRACK の数値キー。クライアント(キー · 毎秒上限)は共有する。
 */
public class SeventeenTrackCarrierAdapter implements CarrierAdapter {

    private final String carrierCode;
    private final int carrierKey;
    private final SeventeenTrackClient client;
    /** 조회 주기 상한 — 실습 모의 서버만(null = 상태별 기본 주기 그대로, 운영). */
    // [JA] 照会周期の上限 — 実習のモックサーバーのみ(null = 状態別のデフォルト周期のまま、運用)。
    private final java.time.Duration pollIntervalCap;

    public SeventeenTrackCarrierAdapter(String carrierCode, int carrierKey, SeventeenTrackClient client) {
        this(carrierCode, carrierKey, client, null);
    }

    public SeventeenTrackCarrierAdapter(String carrierCode, int carrierKey, SeventeenTrackClient client,
            java.time.Duration pollIntervalCap) {
        this.carrierCode = carrierCode;
        this.carrierKey = carrierKey;
        this.client = client;
        this.pollIntervalCap = pollIntervalCap == null || pollIntervalCap.isNegative() || pollIntervalCap.isZero()
                ? null : pollIntervalCap;
    }

    /**
     * 진짜 17TRACK 은 비어 있다 — 상태별 기본 주기(접수 6시간 · 이동 3시간 · 배달 출발 30분)가 택배사 리듬이다.
     * 실습 모의 서버는 한 단계가 60초라 상한을 건다({@code ops/53 carriermock on} 이 {@code DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS}).
     *
     * <p>🐛 2026-12-07 18:18 UTC 실습 D: 밀림이 0 이 되자 첫 조회가 바로 '접수' 를 받아 다음 조회가 6시간 뒤 —
     * '택배 완료 → 주문 DELIVERED' 0건(docs/108 §8-3-4). 시뮬레이터 어댑터와 같은 장치다.
     *
     * <p>[JA] 本物の 17TRACK は空 — 状態別の既定周期が宅配会社のリズム。実習モックは一段 60 秒なので上限を掛ける。
     */
    @Override
    public java.util.Optional<java.time.Duration> pollIntervalCap() {
        return java.util.Optional.ofNullable(pollIntervalCap);
    }

    @Override
    public String carrierCode() {
        return carrierCode;
    }

    public int carrierKey() {
        return carrierKey;
    }

    @Override
    public TrackingResult track(String trackingNumber, boolean international) {
        if (trackingNumber == null || trackingNumber.isBlank()) {
            return TrackingResult.permanent("송장번호가 비었다");
        }
        return client.track(trackingNumber.trim(), carrierKey);
    }

    @Override
    public int maxBatch() {
        return client.maxPerRequest();
    }

    /** 여럿을 한 요청에 — 빈 번호는 부르지 않고 영구 실패. 표의 열쇠는 받은 번호 그대로(앞뒤 공백은 지워 묻는다). */
    // [JA] 複数を一回のリクエストで — 空の番号は呼ばずに永久失敗。表のキーは受け取った番号そのまま(前後の空白は除いて問い合わせる)。
    @Override
    public java.util.Map<String, TrackingResult> trackAll(java.util.List<String> trackingNumbers, boolean international) {
        java.util.Map<String, TrackingResult> out = new java.util.LinkedHashMap<>();
        java.util.List<String> asked = new java.util.ArrayList<>();
        for (String n : trackingNumbers) {
            if (n == null || n.isBlank()) {
                out.put(n, TrackingResult.permanent("송장번호가 비었다"));
            } else {
                asked.add(n.trim());
            }
        }
        java.util.Map<String, TrackingResult> got = client.trackAll(asked, carrierKey);
        for (String n : trackingNumbers) {
            if (n != null && !n.isBlank()) {
                out.put(n, got.get(n.trim()));
            }
        }
        return out;
    }
}
