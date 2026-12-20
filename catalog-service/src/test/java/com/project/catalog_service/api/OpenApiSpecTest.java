package com.project.catalog_service.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;

/** API 명세(docs/128) — 코드와 docs/api/catalog-service.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — catalog-service")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("catalog-service", "Catalog API", "com.project.catalog_service")
                // 쓰기는 AdminWriteInterceptor 가 관리자만 통과시킨다 — 검색 비컨 하나만 예외
                // [JA] 書き込みは AdminWriteInterceptor が管理者だけを通す — 検索ビーコンだけが例外
                .staffWritesExcept("POST /api/search-log")
                .verify();
    }
}
