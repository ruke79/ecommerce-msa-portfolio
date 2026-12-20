package com.project.saga_projection.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;

/** API 명세(docs/128) — 코드와 docs/api/saga-projection.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — saga-projection")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("saga-projection", "Saga API", "com.project.saga_projection")
                .verify();
    }
}
