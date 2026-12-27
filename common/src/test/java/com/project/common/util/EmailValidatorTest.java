package com.project.common.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 이메일 · 숫자 id 판정(보안 감사 B5). [JA] メールアドレスと数字 id の判定 */
@DisplayName("EmailValidator — 이메일인가, 숫자 id 인가")
class EmailValidatorTest {

    @Test
    @DisplayName("🔴 이메일을 알아본다 — 하위 도메인 · 더하기 주소 · 긴 최상위 도메인")
    void acceptsEmails() {
        for (String ok : List.of("a@example.com", "first.last+coupon@mail.example.co.jp", "user@example.technology", "u_1@xn--example.com")) {
            assertThat(EmailValidator.isValidEmail(ok)).as(ok).isTrue();
        }
    }

    @Test
    @DisplayName("🔴 숫자 id · null · 빈 값 · 모양이 깨진 값 · 줄바꿈은 이메일이 아니다")
    void rejectsTheRest() {
        assertThat(EmailValidator.isValidEmail(null)).isFalse();
        for (String bad : List.of("", "42", "a@", "@example.com", "a@example", "a b@example.com", ".a@example.com", "a..b@example.com",
                "a@example.com\n", "a@example.com\r\nBcc: b@example.com", "a@example.com,b@example.com", "a@example.c0m")) {
            assertThat(EmailValidator.isValidEmail(bad)).as(bad).isFalse();
        }
    }

    @Test
    @DisplayName("긴 입력에도 금방 끝난다 — 정규식 되짚기로 스레드를 잡지 않는다")
    void doesNotBacktrackForever() {
        String local = "a".repeat(5_000);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertThat(EmailValidator.isValidEmail(local)).isFalse();
            assertThat(EmailValidator.isValidEmail("a@" + "a.".repeat(5_000) + "1")).isFalse();
        });
    }
}
