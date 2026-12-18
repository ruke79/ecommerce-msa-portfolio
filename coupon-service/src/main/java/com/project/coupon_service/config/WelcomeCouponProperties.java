package com.project.coupon_service.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Getter;
import lombok.Setter;

/**
 * 가입 축하 쿠폰 정책.
 *
 * <p>이름·할인율·유효기간을 설정({@code coupon.welcome.*})으로 둔다 — 할인율을 바꾸려고 코드를 고쳐
 * 다시 빌드·배포하지 않는다. 판촉 정책은 코드가 아니라 설정이다.
 *
 * <p>"관리자 화면에서 가입 쿠폰 정책을 편집한다"까지 가려면 정책 테이블과 화면이 필요하다 —
 * 설정으로 충분한 지금 단계에서는 과하다.
 * [JA] 会員登録の歓迎クーポンの方針。名前・割引率・有効期間を設定({@code coupon.welcome.*})に置く — 割引率を変えるためにコードを直して再ビルド・デプロイしない。販促方針はコードではなく設定。
 * [JA] 「管理画面で方針を編集する」には方針テーブルと画面が要る — 設定で足りる今の段階では過剰。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "coupon.welcome")
public class WelcomeCouponProperties {

    /**
     * 가입 시 쿠폰을 발급할지.
     *
     * <p>끌 수 있어야 하는 이유: 발급이 실패하면 {@code UserMessageListener} 가 예외를
     * 던지고 그 레코드는 DLT 로 간다. 쿠폰 정책을 잠시 내리고 싶을 때 코드를 고치는 대신
     * 설정으로 끈다.
     *
     * <p>[JA] 登録時にクーポンを発行するか。
     * <p>無効化できるべき理由: 発行が失敗すると {@code UserMessageListener} が例外を投げ、そのレコードは DLT へ行く。クーポンポリシーを一時的に下げたいとき、コードを直す代わりに設定で無効にする。
     */
    private boolean enabled = true;

    /**
     * 쿠폰 이름. 사용자가 화면에서 보는 문자열이자 <b>적용할 때 서버가 찾는 키</b>다
     * ({@code uk_coupon_name_user_id}). 바꾸면 이후 가입자부터 새 이름으로 발급되고,
     * 이미 발급된 쿠폰은 발급 때의 이름 그대로 남아 계속 동작한다.
     * [JA] クーポン名。ユーザーが画面で見る文字列であり、<b>適用時にサーバーが探すキー</b>({@code uk_coupon_name_user_id})。
     * [JA] 変えると以後の登録者から新しい名前で発行され、発行済みクーポンは発行時の名前のまま動き続ける。
     */
    private String name = "웰컴 10% 할인 쿠폰";

    /** 할인율(%). */
    // [JA] 割引率(%)。
    private int discount = 10;

    /** 발급일로부터 며칠간 유효한가. */
    // [JA] 発行日から何日間有効か。
    private int validDays = 31;
}
