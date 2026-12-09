package com.project.delivery_service.service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.delivery_service.carrier.CarrierAdapter;
import com.project.delivery_service.carrier.CarrierRegistry;
import com.project.delivery_service.carrier.SeventeenTrackCarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackClient;
import com.project.delivery_service.carrier.TrackingResult;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 17TRACK 푸시(웹훅) 받기 — 송장 이력이 바뀌면 17TRACK 이 우리를 부른다(docs/108 §8-3 ②).
 *
 * <p>왜: 폴링만으로는 '택배 완료 → 주문 DELIVERED' 가 다음 조회까지 늦다(상태별 주기 — 배달 출발 30분 · 이동 3시간). 푸시가 오면 그 자리에서
 * 반영하고, 폴링은 푸시를 놓쳤을 때의 그물로 남는다(둘이 같은 이력을 보내도 {@link TrackingPoller#applyPushed} 가 중복을 지운다).
 *
 * <p>신뢰 경계: 공개 경로(게이트웨이에 JWT 없음)라 누구나 POST 할 수 있다 — 머리 {@code sign} = SHA-256(본문 + "/" + 키) 가 맞아야만
 * 반영한다({@link SeventeenTrackClient#signatureMatches}). 키는 조회와 같은 {@code DELIVERY_17TRACK_API_KEY} — 없으면 받지 않는다(503).
 * 본문의 송장 · 택배사 키는 우리 상자(유일 키)를 찾는 데만 쓰고, 상태는 본문의 이력에서 폴링과 같은 매핑으로 정한다.
 *
 * <p>응답: 17TRACK 은 200 이 아니면 다시 보낸다 — 우리 쪽 일시 실패(잠금 대기 · DB)만 500, 다시 보내도 같은 것(서명 · 형식 · 모르는 송장 ·
 * 모르는 택배사 · 다른 사건)은 거절(401 · 400) 또는 200 으로 흘린다. 모르는 송장이 200 인 이유: 다른 환경(운영 · 실습)이 같은 계정에 등록한
 * 송장일 수 있고, 거절하면 17TRACK 이 하루 종일 다시 보낸다.
 *
 * <p>[JA] 17TRACK のプッシュ(Webhook)受信。公開経路なので sign ヘッダ(SHA-256(本文 + "/" + キー))が合う時だけ反映する。キーがなければ
 * 503。こちらの一時的失敗だけ 500(再送させる)、再送しても同じもの(署名 · 形式)は 401 · 400、知らない送り状 · 他の事件は 200。
 */
@Slf4j
@Service
public class SeventeenTrackWebhookService {

    /** 반영 결과 — 컨트롤러가 HTTP 상태로 바꾼다. [JA] 結果 — コントローラが HTTP 状態にする。 */
    public enum Outcome {
        /** 키가 없다 — 받지 않는다(503). */
        // [JA] キーがない — 受け付けない(503)。
        DISABLED,
        /** 서명이 틀림(401). */
        // [JA] 署名が違う(401)。
        BAD_SIGNATURE,
        /** 본문이 JSON 이 아니거나 송장 · 택배사 키가 없음(400). */
        // [JA] 本文が JSON でないか、送り状 · 宅配業者キーがない(400)。
        BAD_BODY,
        /** 이력 갱신이 아닌 사건(추적 멈춤 등) — 200. */
        // [JA] 履歴更新ではないイベント(追跡停止など) — 200。
        IGNORED,
        /** 우리 택배사 표에 없는 17TRACK 키 — 200. */
        // [JA] うちの宅配業者表にない 17TRACK キー — 200。
        UNKNOWN_CARRIER,
        /** 우리 상자에 없는 송장 — 200. */
        // [JA] うちの箱にない送り状 — 200。
        UNKNOWN_SHIPMENT,
        /** 반영했는데 상태는 그대로(이력만 더해졌거나 이미 있던 이력) — 200. */
        // [JA] 反映したが状態はそのまま(履歴が追加されただけか、既存の履歴) — 200。
        UNCHANGED,
        /** 상태가 바뀌었다 — 200. */
        // [JA] 状態が変わった — 200。
        CHANGED
    }

    static final String EVENT_UPDATED = "TRACKING_UPDATED";

    private final SeventeenTrackClient client;
    private final CarrierRegistry carriers;
    private final TrackingPoller poller;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meters;
    private final Map<Outcome, Counter> counters = new ConcurrentHashMap<>();

    public SeventeenTrackWebhookService(SeventeenTrackClient client, CarrierRegistry carriers, TrackingPoller poller,
                                        ObjectMapper objectMapper, ObjectProvider<MeterRegistry> meters) {
        this.client = client;
        this.carriers = carriers;
        this.poller = poller;
        this.objectMapper = objectMapper;
        this.meters = meters.getIfAvailable();
    }

    /**
     * 본문은 받은 그대로(서명 대상). 우리 쪽 일시 실패는 예외로 그대로 던진다 — 컨트롤러가 500.
     * [JA] 本文は受け取ったまま(署名対象)。こちらの一時的失敗は例外のまま投げる — コントローラが 500。
     */
    public Outcome handle(String body, String sign) {
        Outcome outcome = decide(body, sign);
        count(outcome);
        return outcome;
    }

    private Outcome decide(String body, String sign) {
        if (!client.hasKey()) {
            return Outcome.DISABLED;
        }
        if (!client.signatureMatches(body, sign)) {
            // 본문 · 머리는 남기지 않는다 — 누구나 보낼 수 있는 경로라 로그를 채우는 데 쓰인다. 길이만.
            // [JA] 本文 · ヘッダは残さない — 誰でも送れる経路なのでログを埋めるのに使われる。長さだけ。
            log.warn("17TRACK 웹훅 서명 불일치 — 무시(본문 {}자)", body == null ? 0 : body.length());
            return Outcome.BAD_SIGNATURE;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (JsonProcessingException e) {
            log.warn("17TRACK 웹훅 본문이 JSON 이 아님");
            return Outcome.BAD_BODY;
        }
        if (root == null || !EVENT_UPDATED.equals(root.path("event").asText(""))) {
            log.info("17TRACK 웹훅 — 이력 갱신이 아닌 사건이라 넘김: {}", root == null ? "" : root.path("event").asText(""));
            return Outcome.IGNORED;
        }
        JsonNode data = root.path("data");
        String number = data.path("number").asText("").trim();
        int carrierKey = data.path("carrier").asInt(0);
        if (number.isEmpty() || carrierKey == 0) {
            log.warn("17TRACK 웹훅 본문에 송장 · 택배사 키가 없음");
            return Outcome.BAD_BODY;
        }
        Optional<CarrierAdapter> adapter = adapterFor(carrierKey);
        if (adapter.isEmpty()) {
            log.info("17TRACK 웹훅 — 우리 택배사 표에 없는 키라 넘김: carrier={}", carrierKey);
            return Outcome.UNKNOWN_CARRIER;
        }
        TrackingResult result = client.parseTrackInfo(data.path("track_info"));
        TrackingPoller.PushOutcome pushed = poller.applyPushed(adapter.get(), number, result);
        return switch (pushed) {
            case UNKNOWN_SHIPMENT -> {
                log.debug("17TRACK 웹훅 — 우리 상자에 없는 송장: carrier={}", carrierKey);
                yield Outcome.UNKNOWN_SHIPMENT;
            }
            case CHANGED -> Outcome.CHANGED;
            case UNCHANGED -> Outcome.UNCHANGED;
        };
    }

    private Optional<CarrierAdapter> adapterFor(int carrierKey) {
        return carriers.all().stream()
                .filter(a -> a instanceof SeventeenTrackCarrierAdapter s && s.carrierKey() == carrierKey)
                .findFirst();
    }

    private void count(Outcome outcome) {
        if (meters == null) {
            return;
        }
        counters.computeIfAbsent(outcome, o -> Counter.builder("delivery.carrier.webhook")
                .description("17TRACK 웹훅 받기 결과")
                .tag("carrier", "17track")
                .tag("result", o.name().toLowerCase(java.util.Locale.ROOT))
                .register(meters)).increment();
    }
}
