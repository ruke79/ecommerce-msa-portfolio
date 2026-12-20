package com.project.delivery_service.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;

/** API 명세(docs/128) — 코드와 docs/api/delivery-service.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — delivery-service")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("delivery-service", "Delivery API", "com.project.delivery_service")
                .staff("POST /api/deliveries/order/{orderId}/tracking")
                .verify();
    }
}
