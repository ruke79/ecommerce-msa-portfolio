package com.project.userservice.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.util.Locale;
import java.util.Optional;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.project.userservice.constants.AppRole;
import com.project.userservice.model.Role;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.RoleRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.request.SignupRequest;
import com.project.userservice.service.impl.UserServiceImpl;

/**
 * docs/133 §7 P0 — 합성 고객이 <b>오늘 코드 그대로</b> 가입하면 무엇이 오염되는지 고정한다.
 * [JA] docs/133 §7 P0 — 合成顧客が今日のコードのまま登録すると何が汚れるかを固定する。
 *
 * <p>이 시험은 <b>지금의 (막히지 않은) 동작</b>을 적는다. P1 에서 합성 열쇠 · {@code .invalid} 거르개를
 * 넣으면 여기의 기대값을 뒤집는다 — 그때 이 시험이 '되돌리면 실패하는 시험' 이 된다.
 * [JA] 今の(塞がれていない)挙動を書く。P1 で合成キー・.invalid フィルタを入れたら期待値を反転する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("docs/133 P0 — 합성 가입 오염 재현")
class SyntheticSignupPollutionTest {

    /** 합성 고객이 쓸 주소 모양 — RFC 2606 의 .invalid 는 어디에도 배달되지 않는다. [JA] 合成顧客が使うアドレスの形 — RFC 2606 の .invalid はどこにも配達されない。 */
    private static final String SYNTHETIC_EMAIL = "journey-20261224-01@synthetic.invalid";

    @Mock private UserRepository userRepository;
    @Mock private RoleRepository roleRepository;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private com.project.userservice.message.UserOutboxHelper userOutboxHelper;
    @Mock private com.project.userservice.security.password.BreachedPasswordChecker breachedPasswordChecker;
    @org.mockito.Spy private org.springframework.transaction.support.TransactionTemplate tx =
            com.project.userservice.service.TestTransactions.template();
    @InjectMocks private UserServiceImpl userService;

    private SignupRequest signup() {
        SignupRequest r = new SignupRequest();
        r.setUsername("journey01");
        r.setEmail(SYNTHETIC_EMAIL);
        r.setPassword("pw12345678");
        return r;
    }

    @Test
    @DisplayName("P0 ① 열쇠 없이도 .invalid 주소가 가입 요청 검증을 통과한다")
    void invalidDomainPassesValidation() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertTrue(validator.validate(signup()).isEmpty(),
                "지금은 @Email 만 본다 — .invalid 도 통과한다(P1 에서 열쇠 없는 .invalid 를 막는다)");
    }

    @Test
    @DisplayName("P0 ② .invalid 가입도 확인 메일 행을 적는다 — 반송될 SMTP 발송의 시작")
    void invalidDomainSignupRecordsConfirmationMail() {
        when(passwordEncoder.encode(any())).thenReturn("$2a$hash");
        when(roleRepository.findByRoleName(AppRole.ROLE_USER))
                .thenReturn(Optional.of(new Role(AppRole.ROLE_USER)));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User saved = userService.registerNewUserAccountWithConfirmationMail(signup(), Locale.KOREAN);

        verify(userOutboxHelper).recordRegistrationMail(eq(saved), eq(Locale.KOREAN));
        assertEquals(SYNTHETIC_EMAIL, saved.getEmail());
    }

    @Test
    @DisplayName("P0 ③ 합성 가입은 보통 손님과 구별되지 않는다 — sign_up_method 가 email")
    void syntheticSignupIsIndistinguishable() {
        when(passwordEncoder.encode(any())).thenReturn("$2a$hash");
        when(roleRepository.findByRoleName(AppRole.ROLE_USER))
                .thenReturn(Optional.of(new Role(AppRole.ROLE_USER)));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User saved = userService.registerNewUserAccountWithConfirmationMail(signup(), Locale.KOREAN);

        assertEquals("email", saved.getSignUpMethod(),
                "집계가 합성 계정을 뺄 표지가 없다(P1 에서 열쇠가 있을 때만 'synthetic')");
        assertEquals(AppRole.ROLE_USER, saved.getRole().getRoleName());
    }
}
