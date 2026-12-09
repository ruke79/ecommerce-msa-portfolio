package com.project.delivery_service.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.project.delivery_service.service.SeventeenTrackWebhookService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 택배사 푸시(웹훅) — 인증 없는 공개 경로(게이트웨이 {@code delivery-service-17track-webhook}, JWT 없음). 믿는 근거는 서명뿐이라
 * 응답에 상세를 담지 않는다. 본문은 String — 서명 확인에 받은 그대로 넘긴다(docs/108 §8-3 ②).
 *
 * <p>[JA] 宅配会社のプッシュ(Webhook) — 認証のない公開経路。根拠は署名だけなので応答に詳細を載せない。本文は受け取ったまま署名確認へ。
 */
@Slf4j
@RestController
@RequestMapping("/api/deliveries/carrier-webhook")
@RequiredArgsConstructor
public class CarrierWebhookController {

    private final SeventeenTrackWebhookService seventeenTrack;

    @PostMapping("/17track")
    public ResponseEntity<Void> seventeenTrack(@RequestBody(required = false) String payload,
                                               @RequestHeader(value = "sign", required = false) String sign) {
        try {
            return ResponseEntity.status(statusOf(seventeenTrack.handle(payload, sign))).build();
        } catch (RuntimeException e) {
            // 잠금 대기 · DB 같은 우리 쪽 일시 실패 — 17TRACK 이 다시 보낸다.
            // [JA] ロック待ち · DB のような自分側の一時的失敗 — 17TRACK が再送する。
            log.error("17TRACK 웹훅 처리 실패(17TRACK 이 다시 보낸다): {}", e.toString());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    public static HttpStatus statusOf(SeventeenTrackWebhookService.Outcome outcome) {
        return switch (outcome) {
            case DISABLED -> HttpStatus.SERVICE_UNAVAILABLE;
            case BAD_SIGNATURE -> HttpStatus.UNAUTHORIZED;
            case BAD_BODY -> HttpStatus.BAD_REQUEST;
            case IGNORED, UNKNOWN_CARRIER, UNKNOWN_SHIPMENT, UNCHANGED, CHANGED -> HttpStatus.OK;
        };
    }
}
