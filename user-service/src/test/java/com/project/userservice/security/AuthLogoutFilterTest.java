package com.project.userservice.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import com.project.userservice.constants.AppRole;
import com.project.userservice.constants.TokenType;
import com.project.userservice.model.redis.RefreshToken;
import com.project.userservice.model.Role;
import com.project.userservice.model.User;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.service.RefreshTokenService;

import jakarta.servlet.http.Cookie;

/**
 * 🔒 로그아웃 필터(보안 감사 B4) — 토큰 묶음을 끊고, 쿠키를 <b>발급할 때와 같은 속성</b>으로 지운다.
 *
 * <p>브라우저는 이름 · 도메인 · 경로가 같아야 같은 쿠키로 보고, SameSite · Secure 가 다르면 지우라는 응답을 버릴 수 있다. 그러면 "로그아웃됨" 이
 * 뜨고도 리프레시 쿠키가 브라우저에 남는다. 이 필터에는 전용 시험이 없어 속성을 바꾸거나 지우는 줄을 빼도 초록이었다.
 *
 * <p>[JA] ログアウトフィルター — ファミリーを切り、発行時と同じ属性で Cookie を消す。属性が違うとブラウザーが消去を無視し、
 * 「ログアウト済み」なのにリフレッシュ Cookie が残りうる。専用テストが無く、消す行を外しても緑のままだった。
 */
@DisplayName("AuthLogoutFilter — 묶음을 끊고 쿠키를 지운다")
class AuthLogoutFilterTest {

    private static final String SECRET = "user-test-secret-user-test-secret-0123456";

    private final RedisSessionManager sessions = mock(RedisSessionManager.class);
    private final RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
    private JwtUtils jwt;
    private AuthLogoutFilter filter;
    private String refresh;
    private String access;

    @BeforeEach
    void setUp() {
        jwt = new JwtUtils(sessions);
        ReflectionTestUtils.setField(jwt, "jwtSecret", SECRET);
        ReflectionTestUtils.setField(jwt, "jwtExpirationMs", 60_000);
        ReflectionTestUtils.setField(jwt, "jwtRefreshExpirationMs", 120_000);
        User user = mock(User.class);
        Role role = mock(Role.class);
        when(role.getRoleName()).thenReturn(AppRole.ROLE_USER);
        when(user.getRole()).thenReturn(role);
        when(user.getEmail()).thenReturn("a@example.com");
        when(user.getUserId()).thenReturn(7L);
        refresh = jwt.generateRefreshTokenFromUser(user);
        access = jwt.generateTokenFromUser(user);
        filter = new AuthLogoutFilter(jwt, refreshTokens);
        when(refreshTokens.findByUserId(any(), anyString())).thenReturn(Optional.of(mock(RefreshToken.class)));
    }

    private String expired() {
        ReflectionTestUtils.setField(jwt, "jwtRefreshExpirationMs", -60_000);
        try {
            User user = mock(User.class);
            Role role = mock(Role.class);
            when(role.getRoleName()).thenReturn(AppRole.ROLE_USER);
            when(user.getRole()).thenReturn(role);
            when(user.getEmail()).thenReturn("a@example.com");
            when(user.getUserId()).thenReturn(7L);
            return jwt.generateRefreshTokenFromUser(user);
        } finally {
            ReflectionTestUtils.setField(jwt, "jwtRefreshExpirationMs", 120_000);
        }
    }

    /** 거절 = 400(예외 · 500 이 아니다) + 쓸 수 없는 쿠키를 지운다. 이 필터 앞에는 예외를 401 로 바꿔 줄 것이 없다.
     * [JA] 拒否 = 400(例外 · 500 ではない) + 使えない Cookie を消す。このフィルターの前には例外を 401 に変えるものがない。 */
    private static void assertRejected(MockHttpServletResponse response) {
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getCookies()).hasSize(1);
        assertThat(response.getCookies()[0].getName()).isEqualTo(TokenType.REFRESH.getType());
        assertThat(response.getCookies()[0].getMaxAge()).isZero();
    }

    private static MockHttpServletRequest logout(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");
        if (token != null) {
            request.setCookies(new Cookie(TokenType.REFRESH.getType(), token));
        }
        return request;
    }

    @Test
    @DisplayName("🔴 지우는 쿠키는 발급한 쿠키와 이름 · 경로 · 도메인 · Secure · HttpOnly · SameSite 가 같고 Max-Age 0")
    void clearsTheCookieWithIssuedAttributes() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(logout(refresh), response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(200);
        Cookie issued = jwt.createCookie(TokenType.REFRESH.getType(), refresh, Duration.ofDays(14));
        assertThat(response.getCookies()).hasSize(1);
        Cookie cleared = response.getCookies()[0];
        assertThat(cleared.getMaxAge()).isZero();
        assertThat(cleared.getValue()).isNullOrEmpty();
        assertThat(cleared.getName()).isEqualTo(issued.getName());
        assertThat(cleared.getPath()).isEqualTo(issued.getPath()).isEqualTo("/");
        assertThat(cleared.getDomain()).isEqualTo(issued.getDomain());
        assertThat(cleared.getSecure()).isEqualTo(issued.getSecure()).isTrue();
        assertThat(cleared.isHttpOnly()).isEqualTo(issued.isHttpOnly()).isTrue();
        assertThat(cleared.getAttribute("SameSite")).isEqualTo(issued.getAttribute("SameSite")).isEqualTo("Lax");
    }

    @Test
    @DisplayName("🔴 그 로그인의 묶음을 끊는다 — 이미 회전된 옛 토큰으로 와도 끊고, 성공이라고 답하지 않는다")
    void revokesTheFamilyEvenForARotatedToken() throws Exception {
        filter.doFilter(logout(refresh), new MockHttpServletResponse(), new MockFilterChain());
        verify(refreshTokens).revoke(refresh);

        org.mockito.Mockito.clearInvocations(refreshTokens);
        when(refreshTokens.findByUserId(any(), anyString())).thenReturn(Optional.empty());
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(logout(refresh), response, new MockFilterChain());
        assertRejected(response);
        verify(refreshTokens).revoke(refresh);
    }

    @Test
    @DisplayName("🔴 액세스 토큰 · 깨진 토큰 · 쿠키 없음은 거절한다 — 아무 묶음도 끊지 않는다")
    void rejectsAnythingButARefreshToken() throws Exception {
        for (String token : new String[] {access, refresh + "x", "not-a-jwt", "", expired(), null}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(logout(token), response, chain);
            assertRejected(response);
            assertThat(chain.getRequest()).as("거절한 요청은 다음으로 넘기지 않는다").isNull();
        }
        verify(refreshTokens, never()).revoke(any());
    }

    @Test
    @DisplayName("🔴 저장소 장애로 묶음을 끊지 못했으면 거절(400)이 아니다 — 쿠키를 남겨 다음 접속 때 마무리한다")
    void storeFailureIsNotARejection() {
        org.mockito.Mockito.doThrow(new IllegalStateException("redis down")).when(refreshTokens).revoke(any());
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(catchThrowable(() -> filter.doFilter(logout(refresh), response, new MockFilterChain())))
                .isInstanceOf(jakarta.servlet.ServletException.class);

        assertThat(response.getCookies()).as("쿠키를 지우면 서버의 로그인만 살아남는다").isEmpty();
    }

    @Test
    @DisplayName("🔴 인코딩해 적은 같은 경로도 로그아웃이다 — Spring 이 보는 경로로 판정한다")
    void judgesTheDecodedPath() throws Exception {
        MockHttpServletRequest request = logout(refresh);
        request.setRequestURI("/api/%61uth/logout");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        verify(refreshTokens).revoke(refresh);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("다른 경로 · GET 은 그대로 지나간다 — 남의 링크(GET)로 로그아웃되지 않는다")
    void passesEverythingElse() throws Exception {
        for (MockHttpServletRequest other : new MockHttpServletRequest[] {
                new MockHttpServletRequest("GET", "/api/auth/logout"), new MockHttpServletRequest("POST", "/api/auth/logout-all")}) {
            other.setCookies(new Cookie(TokenType.REFRESH.getType(), refresh));
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(other, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(other.getMethod() + " " + other.getRequestURI()).isSameAs(other);
        }
        verify(refreshTokens, never()).revoke(any());
    }
}
