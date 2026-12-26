package com.project.notification_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Method;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.project.notification_service.repository.NotificationPreferenceRepository;
import com.project.notification_service.repository.PhoneVerificationRepository;
import com.project.notification_service.sms.SmsSender;

import jakarta.annotation.PostConstruct;

/**
 * 🔒 인증번호 해시의 pepper 가 비어 있으면 기동하지 않는다(보안 감사 A1).
 *
 * <p>예전에는 {@code ${notification.verification.pepper:}} 의 기본값이 빈 문자열이라 설정을 빠뜨려도 조용히 떴다 — 발급 · 확인은
 * 그대로 되고, DB 에는 pepper 없는 SHA-256(6자리 코드 — 100만 개 표로 역산)이 쌓였다.
 *
 * <p>[JA] 認証番号ハッシュの pepper が空なら起動しない。以前は既定値が空文字で、設定を落としても静かに起動し、
 * pepper なしの SHA-256(6 桁 — 100 万件の表で逆算)が DB に溜まった。
 */
@DisplayName("인증번호 pepper — 비어 있으면 기동을 멈춘다")
class VerificationPepperRequiredTest {

    private static VerificationService serviceWith(String pepper) {
        VerificationService service = new VerificationService(mock(PhoneVerificationRepository.class),
                mock(NotificationPreferenceRepository.class), mock(SmsSender.class), mock(StringRedisTemplate.class));
        ReflectionTestUtils.setField(service, "pepper", pepper);
        return service;
    }

    @ParameterizedTest(name = "pepper=[{0}]")
    @NullSource
    @ValueSource(strings = {"", " ", "\t\n"})
    @DisplayName("🔴 없음 · 빈 값 · 공백뿐이면 예외 — 값은 메시지에 싣지 않고 설정 이름만")
    void blankPepperStopsStartup(String pepper) {
        assertThatThrownBy(() -> serviceWith(pepper).requirePepper())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SMS_CODE_PEPPER");
    }

    @Test
    @DisplayName("값이 있으면 지나간다 — 반대 방향(늘 멈추면 서비스가 뜨지 않는다)")
    void presentPepperPasses() {
        assertThatCode(() -> serviceWith("p").requirePepper()).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("🔴 그 검사는 @PostConstruct 다 — 애너테이션이 빠지면 아무도 부르지 않는다")
    void checkRunsAtStartup() throws NoSuchMethodException {
        Method check = VerificationService.class.getDeclaredMethod("requirePepper");
        assertThat(check.isAnnotationPresent(PostConstruct.class)).isTrue();
    }
}
