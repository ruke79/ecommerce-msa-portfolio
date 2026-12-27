package com.project.userservice.security.jwt;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import com.project.common.constants.TokenStatus;
import com.project.common.security.InternalCallGuard;
import com.project.common.security.InternalCallerFilter;
import com.project.userservice.constants.AppRole;
import com.project.userservice.constants.TokenType;
import com.project.userservice.dto.CustomOAuth2User;
import com.project.userservice.dto.UserProfileDto;
import com.project.userservice.security.service.UserDetailsServiceImpl;

import io.jsonwebtoken.ExpiredJwtException;

import java.io.IOException;
import java.io.PrintWriter;

@Slf4j
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    @Autowired
    private JwtUtils jwtUtils;
    @Autowired
    private UserDetailsServiceImpl userDetailsService;
    @Autowired
    private RedisTemplate redisTemplate;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        // 판정은 Spring 이 핸들러를 고를 때와 같은 경로로 한다(디코딩 · ;… 제거 · // 정리) — 원문이면 %61 · ;x 를 넣은 같은 경로가 다르게 갈린다.
        // 요청 경로는 로그에 남기지 않는다 — 경로에 이메일이 든 것(/api/auth/user/email/…)이 있다.
        // [JA] 判定は Spring がハンドラーを選ぶときと同じパスで行う(デコード · ;… 除去 · // 整理)。パスはログに残さない(メールを含むものがある)。
        String requestUri = InternalCallerFilter.matchedPath(request);

        if (requestUri.matches("/user-service/registrationConfirm(?:\\/.*)?$")) {

            filterChain.doFilter(request, response);
            return;
        }

        if (requestUri.matches("/api/auth/public/signin(?:\\/.*)?$")) {

            filterChain.doFilter(request, response);
            return;
        }

        if (requestUri.matches("^\\/oauth2(?:\\/.*)?$")) {

            filterChain.doFilter(request, response);
            return;
        }

        if (requestUri.matches("/api/token(?:\\/.*)?$")) {

            filterChain.doFilter(request, response);
            return;
        }


        
        String accessToken = parseJwt(request);

        
        
        // 만료 검사 · 토큰 종류(JwtUtils.TOKEN_TYPE_CLAIM)를 모두 본다 — 리프레시 토큰은 액세스로 받지 않는다.
        // 유효한 액세스 토큰일 때만 인증을 세운다. 아니면 인증 없이 다음으로 넘긴다 — 보호된 경로는 SecurityConfig 의
        // JwtAuthEntryPoint 가 401 을 주고(화면은 401 이면 토큰을 갱신한다), 공개 경로(가입·비밀번호 찾기)는 오래된 쿠키가
        // 실려 와도 막히지 않는다.
        // [JA] 🐛 期限チェックがコメントアウトされており、getIdFromJwtToken は期限切れ例外を飲み込んでいた — user-service は期限切れの
        //         アクセストークンを有効として受け付けていた。リフレッシュトークンもアクセスとして通っていた(JwtUtils.TOKEN_TYPE_CLAIM)。
        //      有効なアクセストークンのときだけ認証を立てる。そうでなければ認証なしで次へ渡す — 保護された経路は SecurityConfig の
        //      JwtAuthEntryPoint が 401 を返し(画面は 401 ならトークンを更新する)、公開経路(登録・パスワード再設定)は古い Cookie が
        //      載ってきても塞がれない。
        if (accessToken != null
                && jwtUtils.validateJwtToken(accessToken) == TokenStatus.VALID
                && jwtUtils.isAccessToken(accessToken)
                && ObjectUtils.isEmpty(redisTemplate.opsForValue().get(accessToken))) {
            try {
                String email = jwtUtils.getIdFromJwtToken(accessToken);
                UserDetails userDetails = userDetailsService.loadUserByUsername(email);
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                        userDetails, null, authoritiesOf(userDetails, accessToken));
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } catch (RuntimeException e) {
                // 탈퇴 등으로 사용자를 찾지 못했다 — 인증 없이 넘긴다.
                // [JA] 退会などでユーザーが見つからなかった — 認証なしで渡す。
                SecurityContextHolder.clearContext();
            }
        }

        filterChain.doFilter(request, response);
    }

    /**
     * 역할은 DB 가 정하지만, 관리자는 토큰도 관리자여야 한다 — 2단계 인증을 거치지 않은 관리자의 토큰에는 일반 회원 역할이 들어 있다(docs/141).
     * [JA] 役割は DB が決めるが、管理者はトークンも管理者でなければならない — 2 段階認証を通らない管理者のトークンには一般会員の役割が入っている。
     */
    private java.util.Collection<? extends GrantedAuthority> authoritiesOf(UserDetails user, String accessToken) {
        boolean adminInDb = user.getAuthorities().stream().anyMatch(a -> InternalCallGuard.isAdmin(a.getAuthority()));
        if (adminInDb && !InternalCallGuard.isAdmin(jwtUtils.getRoleFromJwtToken(accessToken))) {
            return java.util.List.of(new SimpleGrantedAuthority(AppRole.ROLE_USER.name()));
        }
        return user.getAuthorities();
    }

    private String parseJwt(HttpServletRequest request) {
        String jwt = jwtUtils.getJwtFromHeader(request);
        return jwt;
    }
}
