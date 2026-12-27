package com.project.common.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 관리자가 부르면 감사 표에 남기는 컨트롤러 메서드(보안 감사 D1, docs/140). 관리자가 상태를 바꾸는 핸들러에는 모두 붙인다(가드 B-128).
 *
 * <p>{@code target} · {@code detail} 은 SpEL 이고 변수는 메서드의 인자 이름이다({@code "#request?.trackingId"}).
 * ⚠️ 비밀번호 · 이메일 · 전화번호 · 자유 입력 사유는 적지 않는다 — 지울 수 없는 표다.
 *
 * <p>[JA] 管理者が呼ぶと監査テーブルに残すコントローラーメソッド。状態を変える管理者ハンドラーにはすべて付ける(ガード B-128)。
 * パスワード · メールアドレス · 電話番号 · 自由入力の理由は書かない — 消せないテーブルである。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AdminAudited {

    /** 작업 이름 — 대문자 · 밑줄({@code ORDER_REFUND}). [JA] 操作名 */
    String action();

    /** 대상의 id(SpEL) — 없으면 비운다. [JA] 対象の id */
    String target() default "";

    /** 바뀌는 값(SpEL) — 역할 이름 · 수량처럼 짧은 것만. [JA] 変わる値 — 短いものだけ */
    String detail() default "";

    /**
     * 돈 · 권한이 바뀌는 작업 — 최근에 로그인한 관리자만(기본 10분, docs/141). 아니면 403 이고 거절도 감사 표에 남는다.
     * [JA] お金 · 権限が変わる操作 — 最近ログインした管理者だけ(既定 10 分)。違えば 403 で、拒否も監査テーブルに残る。
     */
    boolean recentLogin() default false;
}
