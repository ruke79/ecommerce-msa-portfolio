package com.project.userservice.audit;

import java.util.Optional;
import java.util.OptionalLong;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.project.common.audit.AdminActor;
import com.project.common.security.InternalCallGuard;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.security.service.UserDetailsImpl;

import jakarta.servlet.http.HttpServletRequest;

/**
 * user-service 의 관리자 — 이 서비스는 토큰을 직접 검증하므로 게이트웨이 헤더가 아니라 SecurityContext 를 읽는다.
 *
 * <p>[JA] user-service の管理者 — トークンを自分で検証するので、ゲートウェイのヘッダーではなく SecurityContext を読む。
 */
@Component
public class SecurityContextAdminActor implements AdminActor {

    private final JwtUtils jwtUtils;

    public SecurityContextAdminActor(JwtUtils jwtUtils) {
        this.jwtUtils = jwtUtils;
    }

    @Override
    public Optional<String> currentAdminId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> InternalCallGuard.isAdmin(a.getAuthority()))) {
            return Optional.empty();
        }
        return Optional.of(auth.getPrincipal() instanceof UserDetailsImpl user ? String.valueOf(user.getId()) : UNKNOWN);
    }

    /** JwtAuthFilter 가 검증한 그 토큰의 로그인 시각. [JA] JwtAuthFilter が検証した同じトークンのログイン時刻。 */
    @Override
    public OptionalLong loginAt() {
        HttpServletRequest request = AdminActor.currentRequest();
        String token = request == null ? null : jwtUtils.getJwtFromHeader(request);
        return token == null ? OptionalLong.empty() : jwtUtils.getLoginAtFromAccessToken(token);
    }
}
