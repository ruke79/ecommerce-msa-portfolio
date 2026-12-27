package com.project.userservice.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.project.common.constants.TokenStatus;
import com.project.userservice.constants.TokenType;
import com.project.userservice.model.User;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.service.RefreshTokenService;
import com.project.userservice.service.RefreshTokenService.Kind;
import com.project.userservice.service.RefreshTokenService.Rotation;
import com.project.userservice.service.impl.UserServiceImpl;

import jakarta.servlet.http.Cookie;

/**
 * 🔴 토큰 재발급 — 회전 결과를 응답으로 옮기는 부분(docs/68). 회전 자체는 {@code RefreshTokenRotationTest}(실제 Redis).
 *
 * <p>🐛 예전: 세션 키가 "있는가" 만 보고 {@code createRefreshToken} 으로 새 토큰을 새 키에 만들었다 — 옛 토큰은 그대로 살아 있었다.
 *
 * <p>[JA] 🔴 トークン再発行 — ローテーション結果を応答に移す部分(docs/68)。ローテーション自体は RefreshTokenRotationTest(実際の Redis)。
 * <p>🐛 以前: セッションキーが「あるか」だけを見て createRefreshToken で新トークンを新キーに作っていた — 古いトークンはそのまま生きていた。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("토큰 재발급 — 회전 결과 → 응답")
class RefreshTokenRotationControllerTest {

    private static final String PRESENTED = "presented.jwt";

    @Mock private UserServiceImpl userService;
    @Mock private JwtUtils jwtUtils;
    @Mock private RefreshTokenService refreshTokenService;

    private RefreshTokenController controller;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    private User owner;

    @BeforeEach
    void setUp() {
        controller = new RefreshTokenController(userService, jwtUtils, refreshTokenService);
        request = new MockHttpServletRequest("GET", "/api/token/refresh");
        request.setCookies(new Cookie(TokenType.REFRESH.getType(), PRESENTED));
        response = new MockHttpServletResponse();

        when(jwtUtils.validateJwtToken(PRESENTED)).thenReturn(TokenStatus.VALID);
        when(jwtUtils.isRefreshTokenType(PRESENTED)).thenReturn(true);
        when(jwtUtils.getIdFromJwtToken(PRESENTED)).thenReturn("a@example.com");
        owner = mock(User.class);
        when(owner.getUserId()).thenReturn(7L);
        when(owner.isEnabled()).thenReturn(true);
        when(owner.isAccountNonLocked()).thenReturn(true);
        when(owner.isAccountNonExpired()).thenReturn(true);
        when(owner.isCredentialsNonExpired()).thenReturn(true);
        when(owner.canSignIn()).thenCallRealMethod();
        when(owner.isAccountNonExpired()).thenReturn(true);
        when(owner.isCredentialsNonExpired()).thenReturn(true);
        when(userService.findByEmail("a@example.com")).thenReturn(owner);
        // 🔴 액세스 토큰의 근거(2단계 인증 여부 · 로그인 시각)는 회전된 토큰에서 온다(docs/141)
        // [JA] アクセストークンの根拠(2 段階認証の有無 · ログイン時刻)は更新後のトークンから来る
        var proof = new JwtUtils.LoginProof(100, true);
        when(jwtUtils.getLoginProofFromJwtToken("next.refresh")).thenReturn(proof);
        when(jwtUtils.generateTokenFromUser(owner, proof)).thenReturn("new.access");
        // 쿠키는 새 토큰의 남은 수명으로 — 절대 수명(30일)이 가까우면 14일보다 짧다(docs/68 §12)
        // [JA] クッキーは新トークンの残り寿命で — 絶対寿命(30 日)が近ければ 14 日より短い(docs/68 §12)
        when(jwtUtils.remainingLifetime(anyString())).thenReturn(Duration.ofDays(14));
        when(jwtUtils.createCookie(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            Cookie c = new Cookie(inv.getArgument(0), inv.getArgument(1));
            c.setMaxAge((int) ((Duration) inv.getArgument(2)).getSeconds());
            return c;
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Kind.class, names = { "ROTATED", "GRACE" })
    @DisplayName("회전 성공(ROTATED · GRACE) — 200, 새 액세스 토큰, 쿠키에는 회전이 돌려준 토큰")
    void okSetsTheRotatedToken(Kind kind) throws Exception {
        when(refreshTokenService.rotate(PRESENTED, 7L)).thenReturn(new Rotation(kind, "next.refresh"));

        ResponseEntity<?> r = controller.refreshtoken(request, response);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeader(TokenType.ACCESS.getType())).isEqualTo("new.access");
        Cookie c = response.getCookie(TokenType.REFRESH.getType());
        assertThat(c.getValue()).isEqualTo("next.refresh");
        assertThat(c.getMaxAge()).isPositive();
        // 🔴 컨트롤러가 따로 새 묶음을 만들지 않는다 — 예전 버그의 자리
        // [JA] 🔴 コントローラが別に新しい系列を作らない — 以前のバグの場所
        verify(refreshTokenService, never()).createRefreshToken(any());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Kind.class, names = { "REUSED", "REVOKED", "REJECTED" })
    @DisplayName("🔴 재사용 · 끊긴 묶음 · 거절 — 400 'invalid refresh token', 쿠키를 지우고, 액세스 토큰은 없다")
    void refusedClearsTheCookie(Kind kind) throws Exception {
        when(refreshTokenService.rotate(PRESENTED, 7L)).thenReturn(new Rotation(kind, null));

        ResponseEntity<?> r = controller.refreshtoken(request, response);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).isEqualTo("invalid refresh token");
        assertThat(response.getCookie(TokenType.REFRESH.getType()).getMaxAge()).isZero();
        assertThat(response.getHeader(TokenType.ACCESS.getType())).isNull();
        verify(jwtUtils, never()).generateTokenFromUser(any(), any());
    }

    @Test
    @DisplayName("회전 이전 토큰(LEGACY) — 400 'refresh token expired'(프론트에는 만료와 같다), 쿠키를 지운다")
    void legacyLooksExpired() throws Exception {
        when(refreshTokenService.rotate(PRESENTED, 7L)).thenReturn(new Rotation(Kind.LEGACY, null));

        ResponseEntity<?> r = controller.refreshtoken(request, response);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).isEqualTo("refresh token expired");
        verify(jwtUtils).createCookie(eq(TokenType.REFRESH.getType()), isNull(), eq(Duration.ZERO));
    }

    @Test
    @DisplayName("토큰 주인이 없으면(탈퇴 등) 회전하지 않고 400")
    void unknownOwnerIsRefused() throws Exception {
        when(userService.findByEmail("a@example.com")).thenReturn(null);

        ResponseEntity<?> r = controller.refreshtoken(request, response);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(refreshTokenService, never()).rotate(anyString(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = { "정지", "잠금", "계정 만료", "자격 증명 만료" })
    @DisplayName("🔴 관리자가 막은 계정은 갱신하지 않고 그 묶음을 끊는다(docs/68 §13)")
    void blockedAccountCannotRefresh(String how) throws Exception {
        switch (how) {
            case "정지" -> when(owner.isEnabled()).thenReturn(false);
            case "잠금" -> when(owner.isAccountNonLocked()).thenReturn(false);
            case "계정 만료" -> when(owner.isAccountNonExpired()).thenReturn(false);
            default -> when(owner.isCredentialsNonExpired()).thenReturn(false);
        }

        var res = controller.refreshtoken(request, response);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody()).isEqualTo("account disabled");
        verify(refreshTokenService).revoke(PRESENTED);
        verify(refreshTokenService, never()).rotate(any(), any());
        verify(jwtUtils, never()).generateTokenFromUser(any(), any());
        assertThat(response.getCookie(TokenType.REFRESH.getType()).getMaxAge()).isZero();
    }
    /**
     * 🐛 예전: 서명을 확인할 수 없는 리프레시 토큰은 예외가 그대로 올라가 500 이었다. 키를 은퇴시킨 뒤(docs/68 §17) 옛 키의 토큰을 든
     * 사용자는 400 이어야 화면이 로그아웃으로 정리된다.
     *
     * <p>[JA] 🐛 以前: 署名を確認できないリフレッシュトークンは例外がそのまま上がり 500 だった。鍵を引退させた後(docs/68 §17)旧鍵のトークンを持つユーザーは 400 でなければ画面がログアウトとして片付かない。
     */
    @Test
    @DisplayName("🔴 은퇴한 키 · 모르는 kid · 서명 불일치 — 500 이 아니라 400, 쿠키를 지운다")
    void unverifiableTokenIs400() throws Exception {
        when(jwtUtils.isJwtTokenExpired(PRESENTED)).thenThrow(new io.jsonwebtoken.UnsupportedJwtException("알 수 없는 서명 키"));

        ResponseEntity<?> r = controller.refreshtoken(request, response);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getCookie(TokenType.REFRESH.getType()).getMaxAge()).isZero();
        verify(refreshTokenService, never()).rotate(anyString(), any());
    }

    /**
     * 🐛 2026-11-21 운영: 비밀번호 재설정 뒤 다른 브라우저의 갱신이 0.26초 간격으로 4번 같은 거절을 받았다 — 이 거절만 쿠키를 남겼다.
     *
     * <p>[JA] 2026-11-21 本番: パスワード再設定後、別ブラウザの更新が 0.26 秒間隔で 4 回同じ拒否を受けた — この拒否だけ Cookie を残していた。
     */
    @Test
    @DisplayName("🔴 비밀번호 변경 이전의 토큰 — 401 'password changed', 쿠키를 지우고 그 묶음을 끊는다(되풀이 갱신 방지)")
    void passwordChangedClearsTheCookie() throws Exception {
        when(owner.getPasswordChangedAt()).thenReturn(java.time.LocalDateTime.now());
        when(jwtUtils.getIssuedAtFromJwtToken(PRESENTED)).thenReturn(new java.util.Date(System.currentTimeMillis() - 3_600_000));

        ResponseEntity<?> r = controller.refreshtoken(request, response);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(r.getBody()).isEqualTo("password changed");
        assertThat(response.getCookie(TokenType.REFRESH.getType())).as("쿠키를 지운다").isNotNull();
        assertThat(response.getCookie(TokenType.REFRESH.getType()).getMaxAge()).isZero();
        verify(refreshTokenService).revoke(PRESENTED);
        verify(refreshTokenService, never()).rotate(anyString(), any());
        verify(jwtUtils, never()).generateTokenFromUser(any(), any());
    }
}
