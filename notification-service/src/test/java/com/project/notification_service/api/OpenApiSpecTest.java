package com.project.notification_service.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;

/** API 명세(docs/128) — 코드와 docs/api/notification-service.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — notification-service")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("notification-service", "Notification API", "com.project.notification_service")
                // 합성 우편함 — 매일 여정 실행기만(열쇠, docs/133 §5-3). [JA] 合成メールボックス — 実行器だけ。
                .staff("GET /api/notifications/public/synthetic-mailbox")
                .verify();
    }
}
