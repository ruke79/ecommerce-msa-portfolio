package com.project.catalog_service.validation;

import com.project.catalog_service.util.SafeLinks;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * {@link SafeLink} 의 판정 — {@link SafeLinks#check(String)} 를 그대로 부른다.
 *
 * <p>검사 규칙(제어 문자 · 프로토콜 상대 주소 · 허용 스킴)을 여기에 다시 쓰지 않는다. 한 벌만 두면
 * {@code SafeLinksTest} 가 두 자리를 함께 지킨다.
 *
 * <p>[JA] 判定は {@link SafeLinks#check(String)} に委ねる — 規則を二重に書かない。
 */
public class SafeLinkValidator implements ConstraintValidator<SafeLink, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        try {
            // 비었으면 check 가 null 을 돌려주고 끝난다 — 필수 여부는 @NotBlank 가 본다.
            // [JA] 空なら check が null を返して終わる — 必須かどうかは @NotBlank が見る。
            SafeLinks.check(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
