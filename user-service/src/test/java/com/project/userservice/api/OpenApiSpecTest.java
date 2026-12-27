package com.project.userservice.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.openapi.OpenApiSpec;
import com.project.userservice.security.request.LoginRequest;
import com.project.userservice.security.response.LoginResponse;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem.HttpMethod;
import io.swagger.v3.oas.models.responses.ApiResponses;

/** API 명세(docs/128) — 코드와 docs/api/user-service.json 이 같다. [JA] API 仕様 — コードと docs/api の JSON が同じ。 */
@DisplayName("API 명세 — user-service")
class OpenApiSpecTest {

    @Test
    @DisplayName("🔴 커밋된 명세가 지금 코드와 같다 — 다르면 -PupdateApiDocs 로 다시 만든다")
    void committedSpecMatchesTheCode() throws Exception {
        OpenApiSpec.of("user-service", "User API", "com.project.userservice")
                // 로그인 · 로그아웃은 컨트롤러가 아니라 필터(AuthLoginFilter · AuthLogoutFilter)가 받는다
                // [JA] ログイン · ログアウトはコントローラーではなくフィルター(AuthLoginFilter · AuthLogoutFilter)が受ける
                .filter(HttpMethod.POST, "/api/auth/public/signin", new Operation().operationId("signin").addTagsItem("auth-controller")
                        .summary("ログイン")
                        .description("アクセストークンは応答ヘッダー ACCESS、リフレッシュトークンは REFRESH Cookie で返す。code が "
                                + "two_factor_required · login_check_required のときはまだログインしておらず、コードの確認が要る。"
                                + "ほかのセッションを切ったときは multi_login。")
                        .requestBody(OpenApiSpec.jsonBody(LoginRequest.class))
                        .responses(new ApiResponses()
                                .addApiResponse("200", OpenApiSpec.json("OK", LoginResponse.class))
                                .addApiResponse("400", OpenApiSpec.error("本文の形式の誤り"))
                                .addApiResponse("401", OpenApiSpec.error("メールまたはパスワードの誤り、一時ロック、メール未確認(code = email_not_verified)"))
                                .addApiResponse("503", OpenApiSpec.error("一時的な失敗"))))
                .filter(HttpMethod.POST, "/api/auth/logout", new Operation().operationId("logout").addTagsItem("auth-controller")
                        .summary("ログアウト")
                        .description("REFRESH Cookie のログインを終わらせ、Cookie を消す。")
                        .responses(new ApiResponses().addApiResponse("200", OpenApiSpec.error("OK"))
                                .addApiResponse("400", OpenApiSpec.error("REFRESH Cookie がない · 期限切れ · 無効 — ログインはすでに終わっている。Cookie は消す"))))
                .verify();
    }
}
