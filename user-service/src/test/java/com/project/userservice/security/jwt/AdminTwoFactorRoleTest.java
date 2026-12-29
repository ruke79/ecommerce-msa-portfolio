package com.project.userservice.security.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.OptionalLong;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.project.userservice.security.RedisSessionManager;
import com.project.userservice.audit.SecurityContextAdminActor;
import com.project.userservice.constants.AppRole;
import com.project.userservice.model.Role;
import com.project.userservice.model.User;
import com.project.userservice.security.jwt.JwtUtils.LoginProof;
import com.project.userservice.security.service.UserDetailsImpl;
import com.project.userservice.security.service.UserDetailsServiceImpl;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;

/**
 * 관리자는 2단계 인증 · 패스키로 로그인했을 때만 관리자다(보안 감사 D2, docs/141).
 *
 * <p>[JA] 管理者は 2 段階認証 · パスキーでログインしたときだけ管理者である。
 */
@DisplayName("관리자 2단계 인증 필수 — 토큰의 역할")
class AdminTwoFactorRoleTest {

    private static final String SECRET = "user-test-secret-user-test-secret-0123456";

    private final JwtUtils jwt = jwt();

    private static JwtUtils jwt() {
        JwtUtils j = new JwtUtils(mock(RedisSessionManager.class));
        ReflectionTestUtils.setField(j, "jwtSecret", SECRET);
        ReflectionTestUtils.setField(j, "jwtExpirationMs", 60_000);
        ReflectionTestUtils.setField(j, "jwtRefreshExpirationMs", 120_000);
        return j;
    }

    private static User user(AppRole role) {
        Role r = mock(Role.class);
        when(r.getRoleName()).thenReturn(role);
        User u = mock(User.class);
        when(u.getRole()).thenReturn(r);
        when(u.getEmail()).thenReturn("a@example.com");
        when(u.getUserId()).thenReturn(7L);
        return u;
    }

    private static Claims claims(String token) {
        return Jwts.parser().verifyWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).build()
                .parseSignedClaims(token).getPayload();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("🔴 약한 로그인의 관리자는 일반 회원 역할 + 까닭, 강한 로그인은 관리자")
    void adminRoleNeedsStrongLogin() {
        Claims weak = claims(jwt.generateTokenFromUser(user(AppRole.ROLE_ADMIN), new LoginProof(100, false)));
        assertThat(weak.get("role")).isEqualTo("ROLE_USER");
        assertThat(weak.get("adminBlocked")).isEqualTo("two_factor");

        Claims strong = claims(jwt.generateTokenFromUser(user(AppRole.ROLE_ADMIN), new LoginProof(100, true)));
        assertThat(strong.get("role")).isEqualTo("ROLE_ADMIN");
        assertThat(strong).doesNotContainKey("adminBlocked");
        assertThat(((Number) strong.get("auth_time")).longValue()).as("게이트웨이가 User-Auth-Time 으로 옮긴다").isEqualTo(100);

        assertThat(claims(jwt.generateTokenFromUser(user(AppRole.ROLE_ADMIN))).get("role")).as("근거 없는 발급").isEqualTo("ROLE_USER");
    }

    @Test
    @DisplayName("🔴 비밀번호 로그인(AuthLoginFilter)의 첫 액세스 토큰도 같다 — 2단계 인증을 거치지 않은 길이다")
    void passwordLoginTokenIsWeak() {
        for (String token : List.of(jwt.generateToken(7L, "a@example.com", "ROLE_ADMIN", false, false, false),
                jwt.generateToken(7L, "a@example.com", "ROLE_ADMIN", false, 60_000))) {
            Claims c = claims(token);
            assertThat(c.get("role")).isEqualTo("ROLE_USER");
            assertThat(c.get("adminBlocked")).isEqualTo("two_factor");
        }
    }

    @Test
    @DisplayName("손님 · 상담원의 역할은 그대로 — 표시도 없다")
    void othersAreUntouched() {
        for (AppRole role : List.of(AppRole.ROLE_USER, AppRole.ROLE_SUPPORT)) {
            Claims c = claims(jwt.generateTokenFromUser(user(role), new LoginProof(100, false)));
            assertThat(c.get("role")).isEqualTo(role.name());
            assertThat(c).doesNotContainKey("adminBlocked");
        }
    }

    @Test
    @DisplayName("실습 스위치를 끄면 비밀번호만으로도 관리자다")
    void labSwitchOff() {
        ReflectionTestUtils.setField(jwt, "adminTwoFactorRequired", false);
        assertThat(claims(jwt.generateTokenFromUser(user(AppRole.ROLE_ADMIN), new LoginProof(100, false))).get("role")).isEqualTo("ROLE_ADMIN");
    }

    @Test
    @DisplayName("표시가 없는 옛 리프레시 토큰은 약한 로그인이다")
    void oldRefreshTokenIsWeak() {
        String old = Jwts.builder().subject("a@example.com").claim("auth_time", 100L).issuedAt(new java.util.Date())
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).compact();
        assertThat(jwt.getLoginProofFromJwtToken(old)).isEqualTo(new LoginProof(100, false));
    }

    private List<String> authoritiesFor(AppRole dbRole, String token) throws Exception {
        var details = new UserDetailsImpl(7L, "u", "a@example.com", "x", false, true, List.of(new SimpleGrantedAuthority(dbRole.name())));
        UserDetailsServiceImpl users = mock(UserDetailsServiceImpl.class);
        when(users.loadUserByUsername(any())).thenReturn(details);
        JwtAuthFilter filter = new JwtAuthFilter();
        ReflectionTestUtils.setField(filter, "jwtUtils", jwt);
        ReflectionTestUtils.setField(filter, "userDetailsService", users);
        RedisTemplate<?, ?> redis = mock(RedisTemplate.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        ReflectionTestUtils.setField(filter, "redisTemplate", redis);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/admin/users");
        request.addHeader("Authorization", "Bearer " + token);
        SecurityContextHolder.clearContext();
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).as("로그인 자체는 된다").isNotNull();
        return auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    }

    @Test
    @DisplayName("🔴 user-service 자신도 토큰의 역할을 따른다 — DB 는 관리자여도 약한 로그인이면 일반 회원이다")
    void filterFollowsTheToken() throws Exception {
        var admin = user(AppRole.ROLE_ADMIN);
        assertThat(authoritiesFor(AppRole.ROLE_ADMIN, jwt.generateTokenFromUser(admin, new LoginProof(100, false)))).containsExactly("ROLE_USER");
        assertThat(authoritiesFor(AppRole.ROLE_ADMIN, jwt.generateTokenFromUser(admin, new LoginProof(100, true)))).containsExactly("ROLE_ADMIN");
        // 반대 — 역할을 빼앗긴 관리자의 남은 토큰은 DB 를 따른다
        // [JA] 逆 — ロールを外された管理者の残ったトークンは DB に従う
        assertThat(authoritiesFor(AppRole.ROLE_USER, jwt.generateTokenFromUser(admin, new LoginProof(100, true)))).containsExactly("ROLE_USER");
        assertThat(authoritiesFor(AppRole.ROLE_SUPPORT, jwt.generateTokenFromUser(user(AppRole.ROLE_SUPPORT), new LoginProof(100, false))))
                .containsExactly("ROLE_SUPPORT");
    }

    @Test
    @DisplayName("🔴 최근 로그인의 시각은 요청의 액세스 토큰에서 — 클레임이 없으면 비어 있다(발급 시각으로 대신하지 않는다)")
    void loginAtComesFromTheToken() throws Exception {
        var actor = new SecurityContextAdminActor(jwt);
        assertThat(actor.loginAt()).as("요청 밖").isEmpty();

        authoritiesFor(AppRole.ROLE_ADMIN, jwt.generateTokenFromUser(user(AppRole.ROLE_ADMIN), new LoginProof(100, true)));
        assertThat(actor.loginAt()).isEqualTo(OptionalLong.of(100));
        assertThat(actor.currentAdminId()).contains("7");

        MockHttpServletRequest old = new MockHttpServletRequest();
        old.addHeader("Authorization", "Bearer " + Jwts.builder().subject("a@example.com").issuedAt(new java.util.Date())
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).compact());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(old));
        assertThat(actor.loginAt()).isEmpty();
    }
}
