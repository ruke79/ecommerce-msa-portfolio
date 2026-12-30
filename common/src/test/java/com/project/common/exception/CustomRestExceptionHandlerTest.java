package com.project.common.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * 공통 예외 처리기의 500 이 내부 문구를 싣지 않는다 (docs/57 §1).
 *
 * <p>[JA] 共通例外ハンドラーの 500 が内部の文言を載せない(docs/57 §1)。
 */
@DisplayName("CustomRestExceptionHandler — 응답 본문의 문구")
class CustomRestExceptionHandlerTest {

    private final CustomRestExceptionHandler handler = new CustomRestExceptionHandler();

    private static ApiError body(ResponseEntity<Object> response) {
        return (ApiError) response.getBody();
    }

    @Test
    @DisplayName("🔴 상류 호출 실패(UpstreamCallException)는 503 — 상류 상태 · 메서드 이름은 본문에 없다(docs/101 §4, 예전 500)")
    void upstreamCallIs503() {
        ResponseEntity<Object> response = handler.handleUpstream(new UpstreamCallException("CatalogServiceClient#getProductsInfo(List)", 502), null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(body(response).getMessage()).doesNotContain("CatalogServiceClient", "502");
    }

    @Test
    @DisplayName("🔴 서킷 브레이커가 열려 막힌 호출(CallNotPermittedException)도 503 — 잡지 않는 호출 지점이 500 으로 떨어지지 않는다")
    void openCircuitIs503() {
        io.github.resilience4j.circuitbreaker.CircuitBreaker cb = io.github.resilience4j.circuitbreaker.CircuitBreaker.ofDefaults("user-catalog");
        cb.transitionToOpenState();
        Exception open = io.github.resilience4j.circuitbreaker.CallNotPermittedException.createCallNotPermittedException(cb);

        ResponseEntity<Object> response = handler.handleAll(open, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(body(response).getMessage()).as("브레이커 이름은 본문에 없다").doesNotContain("user-catalog", "CircuitBreaker");

        // 다른 예외에 감싸여 와도 같다
        // [JA] 別の例外に包まれて来ても同じ
        assertThat(handler.handleAll(new IllegalStateException("wrapped", open), null).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        // 대조 — 그 밖의 예외는 여전히 500
        // [JA] 対照 — それ以外の例外は今も 500
        assertThat(handler.handleAll(new IllegalStateException("boom"), null).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    @DisplayName("🔴 처리되지 않은 JDBC 예외 — 500 이고, SQL·제약 이름은 본문에 없다")
    void dataAccessIsGeneric() {
        ResponseEntity<Object> response = handler.handleAll(new DataIntegrityViolationException(
                "duplicate key value violates unique constraint \"uk_coupon_user\" Key (user_id)=(42)"), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(body(response).getMessage()).doesNotContain("constraint", "uk_coupon_user", "42");
        assertThat(String.join(" ", body(response).getErrors())).doesNotContain("constraint");
    }

    @Test
    @DisplayName("🔴 상태 · 문구를 정해 던진 예외의 문구는 message 에 — 화면은 message 만 읽는다(관리자 재로그인 안내, docs/141)")
    void responseStatusReasonIsInMessage() throws Exception {
        var request = new org.springframework.web.context.request.ServletWebRequest(new org.springframework.mock.web.MockHttpServletRequest());
        var stale = new com.project.common.audit.AdminReauthRequiredException(java.time.Duration.ofMinutes(10));

        ResponseEntity<Object> response = handler.handleException(stale, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(response).getMessage()).startsWith("관리자 계정으로").endsWith("다시 로그인한 뒤 10분 안에 처리해 주세요.");
        // 화면(RefundButton)이 이 표식으로 다시 로그인 버튼을 띄운다
        // [JA] 画面(RefundButton)はこの印で再ログインのボタンを出す
        assertThat(body(response).getErrors()).containsExactly("admin_reauth_required");
        assertThat(com.project.common.i18n.ClientText.localize(stale.getReason(), java.util.Locale.JAPANESE)).contains("管理者アカウント", "再度ログイン", "10 分");
        // 문구가 없으면 기본 처리 그대로
        // [JA] 文言がなければ既定の処理のまま
        assertThat(handler.handleException(new org.springframework.web.server.ResponseStatusException(HttpStatus.NOT_FOUND), request)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("우리가 사람에게 쓴 문구는 그대로 — 화면이 이 문구를 보여 준다")
    void ownMessageKept() {
        ResponseEntity<Object> response = handler.handleAll(
                new RuntimeException("링크의 유효기간이 지났습니다. 비밀번호 찾기를 다시 요청해 주세요."), null);

        assertThat(body(response).getMessage()).isEqualTo("링크의 유효기간이 지났습니다. 비밀번호 찾기를 다시 요청해 주세요.");
    }

    @Test
    @DisplayName("🐛 CustomException 은 500 이 아니라 ErrorCode 의 상태다")
    void customExceptionUsesErrorCode() {
        ResponseEntity<Object> response = handler.handleCustom(new CustomException(ErrorCode.USER_NOT_FOUND), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(response).getMessage()).isEqualTo("해당 회원 정보를 찾을 수 없습니다.");
    }

    // ── 실제 디스패치(MockMvc) — 어느 처리기가 고르는가 ───────────────────────
    // [JA] ── 実際のディスパッチ(MockMvc) — どのハンドラーが選ばれるか ──

    @org.springframework.web.bind.annotation.RestController
    static class Throwing {
        @org.springframework.web.bind.annotation.GetMapping("/domain")
        String domain() {
            throw new com.project.common.domain.exception.DomainException("쿠폰 사용 기간이 아닙니다.");
        }

        @org.springframework.web.bind.annotation.GetMapping("/conflict")
        String conflict() {
            throw new com.project.common.domain.exception.StateConflictException("이미 처리된 주문입니다.");
        }
    }

    private org.springframework.test.web.servlet.MockMvc mvc() {
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new Throwing())
                .setControllerAdvice(handler).build();
    }

    @Test
    @DisplayName("🔴 도메인 예외는 400 과 그 문구 — 예전에는 handleAll 로 떨어져 500 + ERROR 로그였다")
    void domainExceptionIs400() throws Exception {
        mvc().perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/domain"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                        .value("쿠폰 사용 기간이 아닙니다."));
    }

    @Test
    @DisplayName("🔴 상태 충돌은 409 — StateConflictException 의 약속(주석)대로")
    void stateConflictIs409() throws Exception {
        mvc().perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/conflict"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                        .value("이미 처리된 주문입니다."));
    }

    @Test
    @DisplayName("🔴 낙관적 잠금 충돌(@Version)은 409 — 500 이 아니다 · 엔티티 이름 · id 는 본문에 없다(docs/62 §18)")
    void optimisticLockConflictIs409() {
        // spring-orm 의 ObjectOptimisticLockingFailureException 과 같은 자리 — 상위 타입의 하위 클래스(common 시험에는 spring-orm 이 없다)
        // [JA] spring-orm の ObjectOptimisticLockingFailureException と同じ位置 — 上位型のサブクラス(common の試験には spring-orm が無い)
        Exception conflict = new org.springframework.dao.OptimisticLockingFailureException(
                "Row was updated or deleted by another transaction: com.project.chat_service.model.SupportThread#42") { };

        ResponseEntity<Object> response = handler.handleAll(conflict, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(response).getMessage()).doesNotContain("SupportThread", "42");

        // 감싸여 와도 · 상위 타입이어도 같다
        // [JA] 包まれて来ても · 上位型でも同じ
        assertThat(handler.handleAll(new IllegalStateException("wrapped", conflict), null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(handler.handleAll(new org.springframework.dao.OptimisticLockingFailureException("x"), null).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        // 대조 — 다른 DB 예외는 여전히 500
        // [JA] 対照 — 他の DB 例外は今も 500
        assertThat(handler.handleAll(new org.springframework.dao.DataIntegrityViolationException("dup"), null).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }
}
