package com.project.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 관리자 감사 — 관리자가 부른 것만, 실행 전 '시도' · 끝난 뒤 '결과' 두 줄(보안 감사 D1, docs/140).
 *
 * <p>[JA] 管理者監査 — 管理者が呼んだものだけ、実行前の「試行」と終了後の「結果」の二行。
 */
@DisplayName("관리자 감사 (AdminAuditAspect)")
class AdminAuditAspectTest {

    /** 적은 줄과 업무 실행을 한 목록에 순서대로 모은다. [JA] 書いた行と業務の実行を一つのリストに順に集める */
    private static final List<String> TRACE = new ArrayList<>();
    private static final List<UUID> IDS = new ArrayList<>();
    private static boolean attemptFails;
    private static boolean resultFails;

    static class FakeLog extends AdminAuditLog {
        FakeLog() {
            super(null, "t.admin_audit");
        }

        @Override
        public void attempt(UUID id, String actor, String action, String target, String detail, String traceId) throws SQLException {
            if (attemptFails) {
                throw new SQLException("down");
            }
            IDS.add(id);
            TRACE.add("ATTEMPT " + actor + " " + action + " " + target + " " + detail);
        }

        @Override
        public void result(UUID id, String actor, String action, String target, String detail, Outcome outcome,
                Integer status, String error, String traceId) throws SQLException {
            if (resultFails) {
                throw new SQLException("down");
            }
            IDS.add(id);
            TRACE.add("RESULT " + actor + " " + action + " " + target + " " + outcome + " " + status + " " + error);
        }
    }

    record Body(String trackingId) {
    }

    static class Handler {
        private final String injected = "ok";

        @AdminAudited(action = "PAY_OUT", recentLogin = true, target = "#id")
        public String payOut(String id) {
            TRACE.add("WORK");
            return "ok";
        }

        @AdminAudited(action = "DO_IT", target = "#request?.trackingId()", detail = "'n=' + #n")
        public ResponseEntity<String> handle(Body request, int n) {
            TRACE.add("WORK");
            if (n < 0) {
                throw new IllegalStateException("홍길동의 사유");
            }
            return ResponseEntity.status(n).body(injected);
        }

        @AdminAudited(action = "PLAIN", target = "#body?.get('term')")
        public String plain(Map<String, Object> body) {
            return injected;
        }

        @AdminAudited(action = "BROKEN", target = "#nothing.name()")
        public String brokenExpression() {
            TRACE.add("WORK");
            return injected;
        }

        /** 같은 컨트롤러의 감사 대상이 아닌 package-private 핸들러 — 프록시여도 주입된 필드가 보인다. */
        // [JA] 同じコントローラーの、監査対象でない package-private ハンドラー — プロキシでも注入されたフィールドが見える。
        ResponseEntity<String> untouched() {
            return ResponseEntity.ok(injected);
        }
    }

    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class Config {
        @Bean
        AdminAuditAspect aspect() {
            return new AdminAuditAspect(new FakeLog(), AdminActor.fromGatewayHeaders(), java.time.Duration.ofMinutes(10));
        }

        @Bean
        Handler handler() {
            return new Handler();
        }
    }

    private AnnotationConfigApplicationContext context;
    private Handler handler;

    @BeforeEach
    void start() {
        TRACE.clear();
        IDS.clear();
        attemptFails = false;
        resultFails = false;
        context = new AnnotationConfigApplicationContext(Config.class);
        handler = context.getBean(Handler.class);
    }

    @AfterEach
    void stop() {
        RequestContextHolder.resetRequestAttributes();
        context.close();
    }

    private static void as(String userId, String role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (userId != null) {
            request.addHeader("User-Id", userId);
        }
        if (role != null) {
            request.addHeader("User-Role", role);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    @DisplayName("🔴 관리자 — 시도 → 업무 → 결과 순서로, 같은 요청 id 로 남는다")
    void attemptThenWorkThenResult() {
        as("7", "ROLE_ADMIN");
        assertThat(handler.handle(new Body("T-1"), 200).getBody()).isEqualTo("ok");
        assertThat(TRACE).containsExactly("ATTEMPT 7 DO_IT T-1 n=200", "WORK", "RESULT 7 DO_IT T-1 OK 200 null");
        assertThat(IDS.get(0)).isEqualTo(IDS.get(1));
    }

    @Test
    @DisplayName("결과의 갈래 — 4xx 는 REJECTED · 5xx 는 FAILED · 예외는 클래스 이름만(메시지는 남기지 않는다)")
    void outcomes() {
        as("7", "ADMIN");
        handler.handle(new Body("T-1"), 409);
        handler.handle(new Body("T-1"), 503);
        assertThatThrownBy(() -> handler.handle(new Body("T-1"), -1)).isInstanceOf(IllegalStateException.class);
        assertThat(TRACE).filteredOn(s -> s.startsWith("RESULT")).containsExactly(
                "RESULT 7 DO_IT T-1 REJECTED 409 null", "RESULT 7 DO_IT T-1 FAILED 503 null",
                "RESULT 7 DO_IT T-1 FAILED null IllegalStateException");
        assertThat(String.join("\n", TRACE)).doesNotContain("홍길동");
    }

    private void loggedIn(String authTime) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("User-Id", "7");
        request.addHeader("User-Role", "ROLE_ADMIN");
        if (authTime != null) {
            request.addHeader("User-Auth-Time", authTime);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    @DisplayName("🔴 돈 · 권한 작업은 10분 안에 로그인한 관리자만 — 거절도 남고 업무는 돌지 않는다(docs/141)")
    void recentLoginRequired() {
        long now = java.time.Instant.now().getEpochSecond();
        for (String stale : new String[] { null, "", "abc", "0", String.valueOf(now - 660), String.valueOf(now + 3600) }) {
            TRACE.clear();
            loggedIn(stale);
            assertThatThrownBy(() -> handler.payOut("T-1")).as("시각 '%s'", stale)
                    .isInstanceOfSatisfying(AdminReauthRequiredException.class, e -> {
                        assertThat(e.getStatusCode().value()).isEqualTo(403);
                        assertThat(e.getReason()).contains("10분");
                    });
            assertThat(TRACE).containsExactly("ATTEMPT 7 PAY_OUT T-1 null", "RESULT 7 PAY_OUT T-1 REJECTED 403 AdminReauthRequired");
        }
        TRACE.clear();
        loggedIn(String.valueOf(now - 540));
        assertThat(handler.payOut("T-1")).isEqualTo("ok");
        assertThat(TRACE).containsExactly("ATTEMPT 7 PAY_OUT T-1 null", "WORK", "RESULT 7 PAY_OUT T-1 OK 200 null");
    }

    @Test
    @DisplayName("최근 로그인은 표시한 작업에만 · 관리자에게만 — 손님의 환불과 다른 관리자 작업은 그대로다")
    void recentLoginOnlyWhereAsked() {
        as("42", "ROLE_USER");
        assertThat(handler.payOut("T-1")).isEqualTo("ok");
        loggedIn("0");
        assertThat(handler.handle(new Body("T-1"), 200).getBody()).isEqualTo("ok");
    }

    @Test
    @DisplayName("🔴 손님 · 역할 없는 내부 호출 · 요청 밖은 남기지 않는다 — 업무는 그대로 돈다")
    void onlyAdminsAreRecorded() {
        for (String role : new String[] { null, "", "ROLE_USER", "ROLE_SUPPORT", "ROLE_ADMIN_X" }) {
            as("42", role);
            handler.handle(new Body("T-1"), 200);
        }
        RequestContextHolder.resetRequestAttributes();
        handler.handle(new Body("T-1"), 200);
        assertThat(TRACE).hasSize(6).containsOnly("WORK");
    }

    @Test
    @DisplayName("🔴 시도를 적지 못하면 업무를 시작하지 않는다 — 503")
    void failsClosedWhenAttemptCannotBeWritten() {
        as("7", "ROLE_ADMIN");
        attemptFails = true;
        assertThatThrownBy(() -> handler.handle(new Body("T-1"), 200))
                .isInstanceOfSatisfying(AdminAuditUnavailableException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
        assertThat(TRACE).isEmpty();
    }

    @Test
    @DisplayName("🔴 결과를 적지 못해도 끝난 업무의 답 · 예외는 그대로다")
    void resultFailureDoesNotChangeTheAnswer() {
        as("7", "ROLE_ADMIN");
        resultFails = true;
        assertThat(handler.handle(new Body("T-1"), 200).getStatusCode().value()).isEqualTo(200);
        assertThatThrownBy(() -> handler.handle(new Body("T-1"), -1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("본문이 없거나 표현식이 틀려도 업무를 막지 않는다 — 비우거나 '?' 로 남긴다")
    void expressionProblemsDoNotBlockTheWork() {
        as("7", "ROLE_ADMIN");
        handler.handle(null, 200);
        assertThat(handler.plain(Map.of("term", "신발"))).isEqualTo("ok");
        assertThat(handler.plain(null)).isEqualTo("ok");
        assertThat(handler.brokenExpression()).isEqualTo("ok");
        assertThat(TRACE).contains("ATTEMPT 7 DO_IT null n=200", "ATTEMPT 7 PLAIN 신발 null", "RESULT 7 PLAIN null OK 200 null",
                "ATTEMPT 7 BROKEN ? null");
    }

    @Test
    @DisplayName("역할은 관리자인데 id 가 없으면 unknown 으로라도 남긴다")
    void adminWithoutId() {
        as(null, "ROLE_ADMIN");
        handler.handle(new Body("T-1"), 200);
        assertThat(TRACE.get(0)).startsWith("ATTEMPT unknown DO_IT");
    }

    @Test
    @DisplayName("같은 컨트롤러의 package-private 핸들러는 프록시에서도 그대로 돈다")
    void packagePrivateHandlerStillWorks() {
        assertThat(handler.untouched().getBody()).isEqualTo("ok");
    }

    @Test
    @DisplayName("긴 값은 열 길이에서 자르고(이모지를 반으로 쪼개지 않는다) 줄바꿈 · NUL 은 뺀다")
    void clean() {
        assertThat(AdminAuditLog.clean("a\nb\u0000c", 10)).isEqualTo("a b c");
        assertThat(AdminAuditLog.clean("x".repeat(300), 200)).hasSize(200);
        assertThat(AdminAuditLog.clean("xx😀", 3)).isEqualTo("xx");
        assertThat(AdminAuditLog.clean(null, 3)).isNull();
        assertThatThrownBy(() -> new AdminAuditLog(null, "orders.admin_audit; DROP TABLE x")).isInstanceOf(IllegalArgumentException.class);
    }
}
