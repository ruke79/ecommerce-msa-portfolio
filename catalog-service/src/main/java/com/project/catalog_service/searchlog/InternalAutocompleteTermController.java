package com.project.catalog_service.searchlog;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

/**
 * 자동완성 사전의 원본 — <b>내부 전용</b>(autocomplete-service 가 부른다, docs/105 §15). 인가는 {@code AdminWriteInterceptor} 가
 * {@code /api/internal/**} 경로로 건다(내부 호출 · 관리자만), 경로 규칙은 k8s/10 의 {@code INTERNAL_AUTH_PATH_RULES}.
 *
 * <p>[JA] 自動補完辞書の元 — 内部専用(autocomplete-service が呼ぶ)。認可は AdminWriteInterceptor が /api/internal/** にかける。
 */
@RestController
@RequiredArgsConstructor
public class InternalAutocompleteTermController {

    public static final String PATH = "/api/internal/autocomplete/terms";

    private final AutocompleteTerms terms;

    @GetMapping("/api/internal/autocomplete/terms")
    public ResponseEntity<AutocompleteTerms.Snapshot> terms() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(terms.snapshot());
    }
}
