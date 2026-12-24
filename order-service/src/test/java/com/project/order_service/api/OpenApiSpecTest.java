package com.project.order_service.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;

/** API 명세(docs/128) — 코드와 docs/api/order-service.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — order-service")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("order-service", "Order API", "com.project.order_service")
                // 합성 고객 여정의 결제 확인(docs/133 §5-2) — 합성 손님만 부르는 운영 경로라 손님용 명세에 싣지 않는다.
                // [JA] 合成顧客の旅の決済確認 — 合成顧客だけが呼ぶ運用の経路なので顧客向け仕様に載せない。
                .staff("POST /api/order/payment/synthetic/confirm")
                .verify();
    }
}
