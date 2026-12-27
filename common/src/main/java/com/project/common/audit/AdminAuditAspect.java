package com.project.common.audit;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.MDC;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.http.ResponseEntity;

import com.project.common.audit.AdminAuditLog.Outcome;
import com.project.common.security.AdminLogin;

import lombok.extern.slf4j.Slf4j;

/**
 * {@link AdminAudited} 메서드를 관리자가 부르면 <b>실행 전에</b> '시도' 한 줄, 끝난 뒤 '결과' 한 줄을 남긴다(docs/140 §3).
 *
 * <p>시도를 먼저 적는 까닭: 환불처럼 바깥 제공자를 부르는 작업은 중간에 파드가 죽으면 결과를 적을 사람이 없다 — 결과 없는 시도가 증거로 남는다.
 * 시도를 적지 못하면 작업을 시작하지 않는다(503). 결과를 적지 못하면 이미 끝난 일이므로 답은 그대로 주고 ERROR 로그만 남긴다.
 *
 * <p>[JA] {@link AdminAudited} のメソッドを管理者が呼ぶと、実行前に「試行」、終わってから「結果」を一行ずつ残す。途中で Pod が落ちても結果のない
 * 試行が証拠として残る。試行を書けなければ操作を始めない(503)。結果を書けないときは既に終わった操作なので応答はそのまま返し ERROR ログだけ残す。
 */
@Slf4j
@Aspect
public class AdminAuditAspect {

    private static final SpelExpressionParser SPEL = new SpelExpressionParser();
    private static final ParameterNameDiscoverer NAMES = new DefaultParameterNameDiscoverer();

    private final AdminAuditLog auditLog;
    private final AdminActor actor;

    private final Duration recentLoginWindow;

    public AdminAuditAspect(AdminAuditLog auditLog, AdminActor actor, Duration recentLoginWindow) {
        this.auditLog = auditLog;
        this.actor = actor;
        this.recentLoginWindow = recentLoginWindow;
    }

    @Around("@annotation(audited)")
    public Object record(ProceedingJoinPoint call, AdminAudited audited) throws Throwable {
        Optional<String> admin = actor.currentAdminId();
        if (admin.isEmpty()) {
            return call.proceed();
        }
        Entry entry = new Entry(UUID.randomUUID(), admin.get(), audited.action(),
                read(audited.target(), call), read(audited.detail(), call), MDC.get("traceId"));
        try {
            auditLog.attempt(entry.requestId(), entry.actorId(), entry.action(), entry.target(), entry.detail(), entry.traceId());
        } catch (Exception e) {
            log.error("관리자 감사 '시도' 를 적지 못해 작업을 거절했다: action={}", entry.action(), e);
            throw new AdminAuditUnavailableException(e);
        }
        // 시도를 적은 뒤에 거절한다 — 훔친 세션으로 환불을 눌러 본 흔적이 남는다(docs/141).
        // [JA] 試行を書いてから拒否する — 盗んだセッションで返金を押した跡が残る。
        if (audited.recentLogin() && !AdminLogin.isRecent(actor.loginAt(), Instant.now().getEpochSecond(), recentLoginWindow)) {
            var stale = new AdminReauthRequiredException(recentLoginWindow);
            finish(entry, Outcome.REJECTED, stale.getStatusCode().value(), "AdminReauthRequired");
            throw stale;
        }
        Object answer;
        try {
            answer = call.proceed();
        } catch (Throwable t) {
            // 상태 코드는 예외 처리기가 뒤에서 정한다 — 여기서는 모른다. 메시지에는 입력값이 섞일 수 있어 클래스 이름만.
            // [JA] ステータスは例外ハンドラーが後で決めるのでここでは分からない。メッセージには入力値が混ざり得るのでクラス名だけ。
            finish(entry, Outcome.FAILED, null, t.getClass().getSimpleName());
            throw t;
        }
        int status = answer instanceof ResponseEntity<?> r ? r.getStatusCode().value() : 200;
        finish(entry, status < 400 ? Outcome.OK : status < 500 ? Outcome.REJECTED : Outcome.FAILED, status, null);
        return answer;
    }

    private record Entry(UUID requestId, String actorId, String action, String target, String detail, String traceId) {
    }

    private void finish(Entry e, Outcome outcome, Integer status, String error) {
        try {
            auditLog.result(e.requestId(), e.actorId(), e.action(), e.target(), e.detail(), outcome, status, error, e.traceId());
        } catch (Exception ex) {
            log.error("관리자 감사 '결과' 를 적지 못했다: requestId={}, action={}, outcome={}", e.requestId(), e.action(), outcome, ex);
        }
    }

    /** 표현식을 읽지 못해도 작업을 막지 않는다 — '?' 로 남긴다. [JA] 式を読めなくても操作は止めず '?' と残す */
    private static String read(String expression, ProceedingJoinPoint call) {
        if (expression.isEmpty()) {
            return null;
        }
        try {
            Method method = ((MethodSignature) call.getSignature()).getMethod();
            String[] names = NAMES.getParameterNames(method);
            EvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().withInstanceMethods().build();
            Object[] args = call.getArgs();
            for (int i = 0; names != null && i < names.length; i++) {
                context.setVariable(names[i], args[i]);
            }
            Object value = SPEL.parseExpression(expression).getValue(context);
            return value == null ? null : value.toString();
        } catch (RuntimeException e) {
            log.warn("관리자 감사 표현식을 읽지 못했다: {} ({})", expression, e.getClass().getSimpleName());
            return "?";
        }
    }
}
