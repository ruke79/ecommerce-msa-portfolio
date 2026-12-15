package com.project.common.observability;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 이 핸들러의 5xx 요청 지표를 기동 때 0 으로 만들어 둔다 — docs/118 §2-5(5단계).
 *
 * <p>Prometheus 의 {@code rate} · {@code increase} 는 사고 안에서 처음 생긴 시리즈의 첫 값을 증가로 세지 않는다(B-101 과 같은
 * 함정). 12-08 14:01 ~ 14:03 의 검색 503 은 격벽 계수기로 9건이었는데 SLI 의 {@code increase(…{status="503"})} 는 4 였다.
 * SLO 경로의 핸들러에 붙이면 {@link ErrorSeriesAutoConfiguration} 이 그 경로 · 메서드 · 상태마다 손님({@code traffic="customer"})
 * 시리즈를 0 으로 등록한다 — 첫 오류부터 센다.
 *
 * <p>미리 만들 수 있는 것은 <b>응답으로 돌려준</b> 5xx 다(컨트롤러가 직접 · {@code @ExceptionHandler} — 태그 {@code exception} ·
 * {@code error} 가 {@code none}). 처리되지 않은 예외의 500 은 {@code exception} 에 예외 클래스 이름이 들어가 미리 알 수 없다.
 *
 * <p>[JA] このハンドラの 5xx リクエスト指標を起動時に 0 で作っておく(docs/118 5段階)。事故の中で初めて生まれた系列の最初の値は
 *      rate · increase が数えない — 12-08 の検索 503 は 9 件なのに SLI は 4 件だった。作れるのは応答として返した 5xx だけ
 *      (exception · error が none)。処理されない例外の 500 は例外クラス名が入るので前もって分からない。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface PrecreateErrorSeries {

    /** 미리 만들 상태 코드 — 그 핸들러가 실제로 돌려주는 것만. [JA] 前もって作る状態コード — 実際に返すものだけ */
    int[] statuses();
}
