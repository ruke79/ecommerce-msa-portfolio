package com.project.chat_service.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;

/** API 명세(docs/128) — 코드와 docs/api/chat-service.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — chat-service")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("chat-service", "Chat API", "com.project.chat_service")
                .staff("/api/chat/support/desk/**")   // 상담원 화면   ／ [JA] サポート担当の画面
                .verify();
    }
}
