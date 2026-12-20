package com.project.autocomplete_service.web;

import io.swagger.v3.oas.annotations.Operation;
import java.time.Duration;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/suggest?q=&limit=} — 공개 · 로그인 없음(게이트웨이 라우트 {@code autocomplete-service}, 전용 유입 제한 B-84).
 *
 * <p>앞단(Cloudflare) 캐시가 이 기능의 가장 큰 레버다(docs/105 §5) — 개인화가 없으므로 접두사(주소)마다
 * {@code public, max-age=0, s-maxage=60, stale-while-revalidate=60}. 머리(헤더) · 쿠키 · Principal 을 읽지 않는다 — 읽으면 캐시가
 * 남의 응답을 준다. 엔진이 실패한 빈 제안 · {@code probe} 쿼리(바깥 탐침) · {@code engine} 지정(실습 비교)은 {@code no-store}.
 * 응답 머리 {@code X-Suggest-Engine} 으로 어느 엔진이 답했는지 남긴다(docs/105 §14-1).
 *
 * <p>[JA] 公開 · ログインなし。前段キャッシュが最大のレバー — 接頭辞ごとに public, s-maxage=60。ヘッダー · Cookie · Principal を
 * 読まない。エンジン失敗の空提案 · probe · engine 指定は no-store。X-Suggest-Engine でどのエンジンが答えたかを残す。
 */
@RestController
public class SuggestController {

    static final CacheControl EDGE = CacheControl.maxAge(Duration.ZERO).sMaxAge(Duration.ofSeconds(60))
            .staleWhileRevalidate(Duration.ofSeconds(60)).cachePublic();

    private final SuggestService service;

    public SuggestController(SuggestService service) {
        this.service = service;
    }

    @Operation(summary = "検索語の自動補完",
            description = "入力中の文字から候補を返す。エンジンに届かないときも 200 と空の候補を返す。")
    @GetMapping("/api/suggest")
    public ResponseEntity<SuggestService.Result> suggest(@RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "engine", required = false) String engine,
            @RequestParam(name = "probe", required = false) String probe) {
        SuggestService.Result r = service.suggest(q, limit, engine);
        boolean noStore = r.degraded() || probe != null || engine != null;
        return ResponseEntity.ok()
                .cacheControl(noStore ? CacheControl.noStore() : EDGE)
                .header("X-Suggest-Engine", r.engine())
                .body(r);
    }
}
