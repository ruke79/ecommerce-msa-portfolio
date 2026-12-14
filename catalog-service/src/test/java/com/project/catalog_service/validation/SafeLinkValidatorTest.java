package com.project.catalog_service.validation;

import static org.assertj.core.api.Assertions.assertThat;

import com.project.catalog_service.dto.ContentDtos.BannerRequest;
import com.project.catalog_service.dto.EventDtos.EventRequest;
import com.project.catalog_service.util.SafeLinks;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link SafeLink} — 규칙은 {@link SafeLinks} 한 벌이고, 그것이 실제로 DTO 에 붙어 있는지까지 본다.
 *
 * <p>DTO 에서 애노테이션을 떼면 "붙어 있다" 쪽 시험이 실패한다 — 그것이 이 제약의 존재 이유다.
 *
 * <p>[JA] 規則は {@link SafeLinks} 一組で、それが実際に DTO に付いているかまで見る。DTO から注釈を外すと
 * 「付いている」側のテストが失敗する — それがこの制約の存在理由だ。
 */
@DisplayName("@SafeLink — SafeLinks 규칙을 입구에서")
class SafeLinkValidatorTest {

    private final SafeLinkValidator validator = new SafeLinkValidator();

    @ParameterizedTest
    @ValueSource(strings = { "https://example.com/x", "http://example.com", "/sale", "/event/1?a=b" })
    @DisplayName("허용 모양은 통과")
    void allows(String link) {
        assertThat(validator.isValid(link, null)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = { "javascript:alert(1)", "//evil.example", "/\\evil.example", "data:text/html,x",
            "java\tscript:alert(1)", "https://", "ftp://example.com" })
    @DisplayName("거절 모양은 막는다 — SafeLinks 와 같은 판정")
    void rejects(String link) {
        assertThat(validator.isValid(link, null)).isFalse();
    }

    @Test
    @DisplayName("null · 공백은 통과 — 필수 여부는 @NotBlank 가 정한다(Bean Validation 관례)")
    void emptyIsLeftToNotBlank() {
        assertThat(validator.isValid(null, null)).isTrue();
        assertThat(validator.isValid("   ", null)).isTrue();
    }

    @Test
    @DisplayName("배너 · 기획전 요청의 linkUrl 에 실제로 붙어 있다 — 떼면 이 시험이 실패한다")
    void annotationIsOnTheRequestRecords() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator beanValidator = factory.getValidator();

            Set<ConstraintViolation<BannerRequest>> banner = beanValidator.validate(
                    new BannerRequest("제목", "https://img.example/x.png", "javascript:alert(1)", 0, false, null, null));
            assertThat(banner).extracting(v -> v.getPropertyPath().toString()).contains("linkUrl");
            assertThat(banner).extracting(ConstraintViolation::getMessage).contains(SafeLinks.MESSAGE);

            Set<ConstraintViolation<EventRequest>> event = beanValidator.validate(
                    new EventRequest("제목", null, null, null, "javascript:alert(1)", null, null, false,
                            null, null, null, null, null, null, null));
            assertThat(event).extracting(v -> v.getPropertyPath().toString()).contains("linkUrl");
        }
    }
}
