package com.project.userservice.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import com.project.userservice.constants.AppRole;
import com.project.userservice.controller.AuthController;
import com.project.userservice.model.Role;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.RoleRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.security.request.SignupRequest;
import com.project.userservice.security.synthetic.SyntheticSignupPolicy;
import com.project.userservice.security.synthetic.SyntheticSignupPolicy.Decision;
import com.project.userservice.service.impl.UserServiceImpl;
import com.project.userservice.security.RedisSessionManager;

/**
 * docs/133 §5-1 — 합성 계정은 비밀 열쇠로만 · 열쇠 없는 {@code .invalid} 가입은 400.
 * [JA] docs/133 §5-1 — 合成アカウントは秘密のキーでだけ · キーなしの .invalid の登録は 400。
 *
 * <p>P0(§7-1 ① ~ ③)에서는 이 시험이 '열쇠 없이도 가입되고 보통 손님과 구별되지 않는다' 를 적었다 — P1 에서 기대값을 뒤집었다.
 * [JA] P0 ではこの試験が「キーなしでも登録でき普通の客と区別できない」を書いていた — P1 で期待値を反転した。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("docs/133 P1 — 합성 가입: 열쇠 · .invalid 거절 · 표시")
class SyntheticSignupPollutionTest {

    private static final String KEY = "k".repeat(40);
    private static final String SYNTHETIC_EMAIL = "journey-20261224-01@synthetic.invalid";

    @Mock private UserRepository userRepository;
    @Mock private RoleRepository roleRepository;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private com.project.userservice.message.UserOutboxHelper userOutboxHelper;
    @Mock private com.project.userservice.security.password.BreachedPasswordChecker breachedPasswordChecker;
    @org.mockito.Spy private org.springframework.transaction.support.TransactionTemplate tx =
            com.project.userservice.service.TestTransactions.template();
    @InjectMocks private UserServiceImpl userService;

    private static SignupRequest signup(String email) {
        SignupRequest r = new SignupRequest();
        r.setUsername("journey01");
        r.setEmail(email);
        r.setPassword("pw12345678");
        return r;
    }

    private static SyntheticSignupPolicy on() {
        return new SyntheticSignupPolicy(true, KEY);
    }

    private void givenSaves() {
        when(passwordEncoder.encode(any())).thenReturn("$2a$hash");
        when(roleRepository.findByRoleName(AppRole.ROLE_USER)).thenReturn(Optional.of(new Role(AppRole.ROLE_USER)));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    // ── 정책 [JA] ポリシー ──

    @Test
    @DisplayName("🔴 ① 열쇠 없는 .invalid 는 거절 — 꺼진 정책도 · 켜진 정책도")
    void invalidDomainWithoutKeyIsRejected() {
        assertEquals(Decision.REJECT, SyntheticSignupPolicy.disabled().decide(SYNTHETIC_EMAIL, null));
        assertEquals(Decision.REJECT, on().decide(SYNTHETIC_EMAIL, null));
        assertEquals(Decision.REJECT, on().decide("tag@deleted.invalid", "wrong"));
        assertEquals(Decision.REJECT, on().decide("a@INVALID.", null));
    }

    @Test
    @DisplayName("🔴 열쇠가 맞고 합성 도메인일 때만 SYNTHETIC — 다른 도메인이면 거절")
    void keyAndDomainTogether() {
        assertEquals(Decision.SYNTHETIC, on().decide(SYNTHETIC_EMAIL, KEY));
        assertEquals(Decision.REJECT, on().decide("someone@example.com", KEY), "열쇠로 진짜 주소에 합성 표시를 달지 않는다");
    }

    @Test
    @DisplayName("🔴 보통 주소는 열쇠가 틀려도 · 없어도 보통 손님 — 지금까지와 같다")
    void regularCustomersUnchanged() {
        assertEquals(Decision.CUSTOMER, on().decide("someone@example.com", null));
        assertEquals(Decision.CUSTOMER, on().decide("someone@example.com", "wrong"));
        assertEquals(Decision.CUSTOMER, SyntheticSignupPolicy.disabled().decide("someone@example.com", null));
    }

    @Test
    @DisplayName("🔴 스위치가 꺼졌거나 열쇠가 짧으면 맞는 열쇠도 받지 않는다")
    void switchAndKeyLength() {
        assertEquals(Decision.REJECT, new SyntheticSignupPolicy(false, KEY).decide(SYNTHETIC_EMAIL, KEY));
        assertEquals(Decision.REJECT, new SyntheticSignupPolicy(true, "short").decide(SYNTHETIC_EMAIL, "short"));
        assertEquals(Decision.REJECT, new SyntheticSignupPolicy(true, "").decide(SYNTHETIC_EMAIL, ""));
    }

    // ── 가입 경로 [JA] 登録経路 ──

    private static ResponseEntity<?> register(AuthController controller, SignupRequest body, String key) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/public/register");
        if (key != null) {
            request.addHeader(SyntheticSignupPolicy.KEY_HEADER, key);
        }
        return controller.registerUserAccount(body, request);
    }

    private static AuthController controller(UserService users, SyntheticSignupPolicy policy) {
        AuthController c = new AuthController(null, null, null, users, null, null, null, null, null, null, null, null, null, null, null);
        if (policy != null) {
            ReflectionTestUtils.invokeMethod(c, "setSyntheticSignupPolicy", policy);
        }
        return c;
    }

    @Test
    @DisplayName("🔴 ② 열쇠 없는 .invalid 가입은 400 — 계정도 확인 메일 행도 만들지 않는다")
    void registerRejectsInvalidDomain() throws Exception {
        UserService users = mock(UserService.class);

        ResponseEntity<?> res = register(controller(users, null), signup(SYNTHETIC_EMAIL), null);

        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        verify(users, never()).registerNewUserAccountWithConfirmationMail(any(), any());
        verify(users, never()).registerNewUserAccountWithConfirmationMail(any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("🔴 열쇠가 맞으면 합성 가입으로 — 보통 주소는 지금까지의 가입으로")
    void registerRoutesByDecision() throws Exception {
        UserService users = mock(UserService.class);
        AuthController c = controller(users, on());

        assertEquals(HttpStatus.OK, register(c, signup(SYNTHETIC_EMAIL), KEY).getStatusCode());
        verify(users).registerNewUserAccountWithConfirmationMail(any(), any(), eq(true));

        assertEquals(HttpStatus.OK, register(c, signup("someone@example.com"), null).getStatusCode());
        verify(users).registerNewUserAccountWithConfirmationMail(any(), any());
    }

    @Test
    @DisplayName("🔴 옛 경로 /public/signup 도 .invalid 를 거절한다 — 합성 가입은 받지 않는다")
    void legacySignupRejectsInvalidDomain() {
        UserService users = mock(UserService.class);

        ResponseEntity<?> res = controller(users, on()).registerUser(signup(SYNTHETIC_EMAIL));

        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        verify(users, never()).registerNewUserAccount(any());
    }

    // ── 저장 · 토큰 [JA] 保存 · トークン ──

    @Test
    @DisplayName("🔴 ③ 합성 가입은 sign_up_method='synthetic' — 보통 가입은 그대로 'email'")
    void syntheticAccountIsMarked() {
        givenSaves();

        User synthetic = userService.registerNewUserAccountWithConfirmationMail(signup(SYNTHETIC_EMAIL), Locale.KOREAN, true);
        User regular = userService.registerNewUserAccountWithConfirmationMail(signup("someone@example.com"), Locale.KOREAN);

        assertEquals(User.SYNTHETIC_SIGN_UP_METHOD, synthetic.getSignUpMethod());
        assertTrue(synthetic.isSynthetic());
        assertEquals("email", regular.getSignUpMethod());
        assertFalse(regular.isSynthetic());
        assertEquals(AppRole.ROLE_USER, synthetic.getRole().getRoleName(), "합성이라고 권한이 달라지지 않는다");
    }

    @Test
    @DisplayName("🔴 합성 계정의 토큰에만 synthetic 클레임 — 게이트웨이 User-Synthetic 의 근거")
    void tokenCarriesSyntheticClaim() {
        JwtUtils jwt = new JwtUtils(mock(RedisSessionManager.class));
        ReflectionTestUtils.setField(jwt, "jwtSecret", "user-test-secret-user-test-secret-0123456");
        ReflectionTestUtils.setField(jwt, "jwtExpirationMs", 60_000);
        ReflectionTestUtils.setField(jwt, "jwtRefreshExpirationMs", 120_000);

        assertTrue(payload(jwt.generateTokenFromUser(user(User.SYNTHETIC_SIGN_UP_METHOD))).contains("\"synthetic\":true"));
        assertFalse(payload(jwt.generateTokenFromUser(user("email"))).contains("\"synthetic\""));
    }

    private static User user(String signUpMethod) {
        User u = new User("journey01", SYNTHETIC_EMAIL, "pw");
        u.setUserId(9001L);
        u.setRole(new Role(AppRole.ROLE_USER));
        u.setSignUpMethod(signUpMethod);
        return u;
    }

    private static String payload(String token) {
        return new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
    }
}
