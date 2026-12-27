package com.project.userservice.audit;

import java.util.Optional;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.project.common.audit.AdminActor;
import com.project.common.security.InternalCallGuard;
import com.project.userservice.security.service.UserDetailsImpl;

/**
 * user-service 의 관리자 — 이 서비스는 토큰을 직접 검증하므로 게이트웨이 헤더가 아니라 SecurityContext 를 읽는다.
 *
 * <p>[JA] user-service の管理者 — トークンを自分で検証するので、ゲートウェイのヘッダーではなく SecurityContext を読む。
 */
@Component
public class SecurityContextAdminActor implements AdminActor {

    @Override
    public Optional<String> currentAdminId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> InternalCallGuard.isAdmin(a.getAuthority()))) {
            return Optional.empty();
        }
        return Optional.of(auth.getPrincipal() instanceof UserDetailsImpl user ? String.valueOf(user.getId()) : UNKNOWN);
    }
}
