package com.project.userservice.security;

import java.io.IOException;

import org.springframework.web.filter.GenericFilterBean;

import com.project.common.constants.TokenStatus;
import com.project.common.security.InternalCallerFilter;
import com.project.userservice.constants.TokenType;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.service.RefreshTokenService;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;

/**
 * 로그아웃 — 그 로그인의 토큰 묶음을 끊고 리프레시 쿠키를 지운다(docs/68).
 *
 * <p>거절(쿠키 없음 · 만료 · 위조 · 이미 회전된 토큰)은 <b>여기서 직접</b> 400 으로 답하고, 그때도 쿠키를 지운다. 이 필터는
 * {@code ExceptionTranslationFilter} 보다 앞이라 인증 예외를 던져도 401 로 바뀌지 않는다 — 전부 500 이 되고 쓸 수 없는 쿠키가 남았다.
 * 401 이 아니라 400 인 까닭은 갱신 API 와 같다: 화면은 401 을 '액세스 토큰 만료' 로 읽어 갱신하고 다시 보낸다.
 *
 * <p>[JA] ログアウト — 拒否(Cookie なし · 期限切れ · 偽造 · ローテーション済み)はここで直接 400 を返し、そのときも Cookie を消す。
 * このフィルターは ExceptionTranslationFilter より前なので、認証例外を投げても 401 にならず、すべて 500 になっていた。
 */
@Slf4j
public class AuthLogoutFilter extends GenericFilterBean {

    private static final String LOGOUT_PATH = "/api/auth/logout";

    private final JwtUtils jwtUtils;

    private final RefreshTokenService refreshTokenService;

    public AuthLogoutFilter(JwtUtils jwtUtils, RefreshTokenService refreshTokenService) {
        this.jwtUtils = jwtUtils;
        this.refreshTokenService = refreshTokenService;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        doFilter((HttpServletRequest) request, (HttpServletResponse) response, chain);
    }

    private void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws IOException, ServletException {

        // 원문(getRequestURI)이 아니라 Spring 이 핸들러를 고를 때와 같은 경로로 본다. [JA] Spring のマッチングと同じパスで見る。
        if (!LOGOUT_PATH.equals(InternalCallerFilter.matchedPath(request)) || !"POST".equals(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String refreshToken = null;
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookie.getName().equals(TokenType.REFRESH.getType())) {
                    refreshToken = cookie.getValue();
                }
            }
        }

        String rejection = rejectionOf(refreshToken);
        if (rejection != null) {
            reject(response, rejection);
            return;
        }

        try {
            String email = jwtUtils.getIdFromJwtToken(refreshToken);
            String sessionId = jwtUtils.getSessionIdFromJwtToken(refreshToken);

            // 🔴 로그아웃 = 그 로그인의 <b>묶음 전체</b>를 끊는다(docs/68). 지금 낸 토큰의 키 하나만 지우면 갱신 전의 옛
            //    토큰(각자 다른 키)이 로그아웃 뒤에도 살아 "탈취가 의심되면 로그아웃" 이 통하지 않는다.
            //    이미 회전된 옛 토큰으로 로그아웃해도 뜻은 같다("이 로그인을 끝내라") — 묶음을 끊고 거절 응답을 준다.
            //    [JA] ログアウト = そのログインのファミリー全体を切る。提示したトークンのキー一つだけを消すと、更新前の古いトークンが
            //         ログアウト後も生きる。
            boolean stored = refreshTokenService.findByUserId(sessionId, email).isPresent();
            refreshTokenService.revoke(refreshToken);
            if (!stored) {
                // 이미 회전됐거나 만료된 토큰 — 묶음은 끊었다. 이메일은 남기지 않는다(docs/51).
                // [JA] ローテーション済みか期限切れのトークン — ファミリーは切った。
                reject(response, "refresh token not found");
                return;
            }

            // 액세스 토큰은 블랙리스트에 적지 않는다 — 게이트웨이는 서명만 보므로 막는 효과 없이 유효한 토큰만 저장소에 쌓인다
            //    (docs/68 §10). 긴 연결은 §9 의 해제 표시가 막는다.
            // [JA] アクセストークンはブラックリストに書かない — ゲートウェイは署名だけを見るので、止める効果なしに有効なトークンだけが
            //      ストアに溜まる(docs/68 §10)。長い接続は §9 の解除表示が止める。

            if ("false".equals(request.getHeader("MultiLogin"))) {
                jwtUtils.removeSession(email);
                log.info("정상 로그아웃");
            } else {
                log.info("중복 로그인 시도에 의한 로그아웃");
            }
            
            expireRefreshCookie(response);

            // 성공 응답 전송
            // [JA] 成功応答の送信
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType("application/json");
            response.getWriter().write("{\"message\": \"Logout Success\"}");

        } catch (Exception e) {
            // 저장소 장애 등 — 묶음을 끊지 못했다. 쿠키를 남겨 화면이 다음 접속 때 마무리하게 한다(util/pendingLogout).
            // [JA] ストアの障害など — ファミリーを切れていない。Cookie を残し、画面が次回のアクセスで仕上げる。
            log.error("Error during logout process", e);
            throw new ServletException("Internal server error during logout", e);
        }
    }

    /** 쓸 수 없는 리프레시 토큰이면 그 까닭, 쓸 수 있으면 null. [JA] 使えないリフレッシュトークンならその理由、使えるなら null。 */
    private String rejectionOf(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return "refresh token missing";
        }
        try {
            if (jwtUtils.isJwtTokenExpired(refreshToken)) {
                return "refresh token expired";
            }
            return jwtUtils.validateJwtToken(refreshToken) == TokenStatus.VALID && jwtUtils.isRefreshTokenType(refreshToken)
                    ? null : "invalid refresh token";
        } catch (ExpiredJwtException e) {
            return "refresh token expired";
        } catch (JwtException | IllegalArgumentException e) {
            return "invalid refresh token";
        }
    }

    /** 거절 — 로그인은 이미 끝났거나 없다. 쓸 수 없는 쿠키를 지우고 400. [JA] 拒否 — 使えない Cookie を消して 400。 */
    private void reject(HttpServletResponse response, String reason) throws IOException {
        log.info("로그아웃 거절 — {}", reason);
        expireRefreshCookie(response);
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("application/json");
        response.getWriter().write("{\"message\": \"" + reason + "\"}");
    }

    /** 발급할 때와 같은 속성(Secure · HttpOnly · SameSite)으로 지운다. [JA] 発行時と同じ属性で消す。 */
    private void expireRefreshCookie(HttpServletResponse response) {
        response.addCookie(jwtUtils.createCookie(TokenType.REFRESH.getType(), null, java.time.Duration.ZERO));
    }

}
