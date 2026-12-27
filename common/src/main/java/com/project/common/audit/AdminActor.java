package com.project.common.audit;

import java.util.Optional;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.project.common.security.InternalCallGuard;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 지금 요청의 관리자 — 관리자가 아니면 비어 있다(손님 · 내부 호출은 감사 표에 남기지 않는다).
 *
 * <p>기본은 게이트웨이가 쓴 헤더({@link #fromGatewayHeaders()}). user-service 의 관리자 API 는 게이트웨이를 거치지 않고 자기가
 * 토큰을 검증하므로 그쪽은 SecurityContext 를 읽는 빈으로 바꾼다.
 *
 * <p>[JA] 現在のリクエストの管理者 — 管理者でなければ空。既定はゲートウェイが書いたヘッダー。user-service は自分でトークンを検証するので
 * SecurityContext を読む Bean に差し替える。
 */
@FunctionalInterface
public interface AdminActor {

    /** 역할은 관리자인데 id 가 없는 요청 — 그래도 남긴다. [JA] 役割は管理者だが id がない */
    String UNKNOWN = "unknown";

    Optional<String> currentAdminId();

    static AdminActor fromGatewayHeaders() {
        return () -> {
            if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
                return Optional.empty();
            }
            HttpServletRequest request = attrs.getRequest();
            if (!InternalCallGuard.isAdmin(request.getHeader("User-Role"))) {
                return Optional.empty();
            }
            String id = request.getHeader("User-Id");
            return Optional.of(id == null || id.isBlank() ? UNKNOWN : id.trim());
        };
    }
}
