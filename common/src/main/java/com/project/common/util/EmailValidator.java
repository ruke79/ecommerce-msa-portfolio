package com.project.common.util;

import java.util.regex.Pattern;

/**
 * "이메일인가, 숫자 id 인가" 를 가르는 판정 — 쿠폰 발급이 받는 사람을 적은 칸 하나에 쓴다. 가입 입력의 검증은 {@code @Email} 이 한다.
 *
 * <p>최상위 도메인은 63자까지(DNS 라벨 상한) 받는다 — 예전 상한 7자는 가입은 되는 {@code user@example.technology} 를 이메일이 아니라고
 * 봐서, 그 손님에게 쿠폰을 발급하면 숫자로 읽다가 실패했다.
 *
 * <p>[JA] 「メールアドレスか数字の id か」を分ける判定 — クーポン発行の宛先欄だけが使う。登録の入力検証は {@code @Email}。
 * トップレベルドメインは 63 文字まで。以前の上限 7 文字では、登録できるアドレスをメールではないと判定していた。
 */
public final class EmailValidator {

    private static final Pattern EMAIL = Pattern.compile(
            "^[a-zA-Z0-9_+&*-]+(?:\\.[a-zA-Z0-9_+&*-]+)*@(?:[a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,63}$");

    /** 주소 전체의 상한(RFC 5321) — 정규식에 긴 값을 넣지 않는다. 묶음 반복은 재귀라 수천 자면 StackOverflowError 가 난다. */
    // [JA] アドレス全体の上限 — 長い値を正規表現に渡さない。グループの繰り返しは再帰なので数千文字で StackOverflowError になる。
    private static final int MAX_LENGTH = 254;

    private EmailValidator() {
    }

    public static boolean isValidEmail(String email) {
        return email != null && email.length() <= MAX_LENGTH && EMAIL.matcher(email).matches();
    }
}
