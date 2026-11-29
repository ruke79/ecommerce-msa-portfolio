package com.project.autocomplete_service.source;

import java.util.List;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 사전의 원본 — catalog 의 내부 경로(docs/105 §15, k8s/10 {@code INTERNAL_AUTH_PATH_RULES}). 인증서 CN 이 autocomplete-service 다.
 * [JA] 辞書の元 — catalog の内部経路。
 */
@FeignClient(name = "catalog-service", url = "${feign.catalog-url}")
public interface CatalogTermsClient {

    @GetMapping("/api/internal/autocomplete/terms")
    Snapshot terms();

    record Term(String term, String locale, int weight, String source) {
    }

    record Snapshot(String version, List<Term> terms) {
    }
}
