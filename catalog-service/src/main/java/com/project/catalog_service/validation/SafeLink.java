package com.project.catalog_service.validation;

import com.project.catalog_service.util.SafeLinks;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 화면이 {@code <a href>} 로 그리는 링크(배너 · 기획전)가 허용 모양인지 — 요청이 컨트롤러에 들어오기 <b>전에</b> 본다.
 *
 * <p>규칙 자체는 {@link SafeLinks} 한 곳에만 있다 — 이 제약은 그것을 부르기만 한다. 규칙을 여기에 복사하면
 * 두 벌이 되고, 한쪽만 고치면 입구와 저장 경로의 판정이 갈린다.
 *
 * <p>🐛 이것이 없을 때는 모양이 틀린 링크가 서비스까지 들어가 {@code IllegalArgumentException} 이 됐는데,
 * {@code ContentAdminController.updateBanner} 는 그 예외를 "없는 배너" 와 구별하지 못해 <b>404</b> 로 돌려줬다
 * (같은 예외 타입이다). 관리자 화면에는 "찾을 수 없습니다" 가 떠서 무엇이 틀렸는지 알 수 없었다.
 *
 * <p>⚠️ 서비스의 {@code SafeLinks.check()} 호출을 <b>대신하지 않는다</b>. 그쪽은 값을 다듬는 일(앞뒤 공백 제거 ·
 * 빈 값 → {@code null})을 겸하고, HTTP 를 거치지 않는 경로(일괄 등록 · 배치 · 다른 서비스)의 마지막 방어선이다.
 * 저장형 XSS 를 막는 검증이라 한 겹으로 줄이지 않는다.
 *
 * <p>값이 {@code null} 이거나 공백이면 통과시킨다 — 필수 여부는 {@code @NotBlank} 가 정한다(Bean Validation 관례).
 *
 * <p>[JA] 画面が {@code <a href>} として描くリンクの許容形を、コントローラーに入る<b>前</b>に見る制約。
 * 規則は {@link SafeLinks} 一箇所にあり、ここはそれを呼ぶだけ。サービス側の呼び出しは置き換えない
 * (正規化と、HTTP を経ない経路の最後の防御線を兼ねる)。
 */
@Documented
@Constraint(validatedBy = SafeLinkValidator.class)
@Target({ ElementType.FIELD, ElementType.PARAMETER, ElementType.METHOD, ElementType.ANNOTATION_TYPE,
        ElementType.TYPE_USE })
@Retention(RetentionPolicy.RUNTIME)
public @interface SafeLink {

    /** 메시지도 {@link SafeLinks#MESSAGE} 하나에서 — 입구에서 거절하든 서비스에서 거절하든 같은 문구여야 한다. */
    // [JA] メッセージも SafeLinks#MESSAGE 一つから — 入口で拒否しても、サービスで拒否しても同じ文言であるべきだ。
    String message() default SafeLinks.MESSAGE;

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
