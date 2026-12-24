package com.project.common.synthetic;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 매일 합성 고객 여정(docs/133)의 공용 판정 — 열쇠 · 합성 주소 · 게이트웨이 머리. 서비스마다 같은 규칙을 따로 두지 않는다.
 * [JA] 毎日の合成顧客ジャーニーの共通判定 — キー · 合成アドレス · ゲートウェイのヘッダー。サービスごとに同じ規則を別々に置かない。
 *
 * <p>⚠️ 합성 특권(합성 가입 · 우편함 · 합성 결제 · 모의 택배사)은 <b>비밀 열쇠</b>({@link #keyMatches}) 또는 게이트웨이가
 * 검증된 토큰 클레임에서만 쓰는 {@link #USER_HEADER} 에서만 나온다 — 이메일 도메인처럼 사용자가 정할 수 있는 값만으로는 열리지 않는다.
 * [JA] ⚠️ 合成の特権は秘密のキー、またはゲートウェイが検証済みクレームからだけ書くヘッダーからだけ出る — 利用者が決められる値だけでは開かない。
 */
public final class SyntheticJourney {

    /** 실행기가 싣는 비밀 머리. 값은 {@code k8s/20-secret} 의 {@code SYNTHETIC_JOURNEY_KEY}. [JA] 実行器が載せる秘密のヘッダー。 */
    public static final String KEY_HEADER = "X-Synthetic-Key";

    /** 게이트웨이가 검증된 클레임에서만 쓰는 머리(바깥 값은 지운다). [JA] ゲートウェイが検証済みクレームからだけ書くヘッダー。 */
    public static final String USER_HEADER = "User-Synthetic";

    /** 합성 계정의 이메일 도메인. [JA] 合成アカウントのメールドメイン。 */
    public static final String DOMAIN = "synthetic.invalid";

    /** 짧은 열쇠는 켜져 있어도 받지 않는다 — 빈 값 · 자리표시자로 켜지는 사고를 막는다. [JA] 短いキーは受け付けない。 */
    public static final int MIN_KEY_LENGTH = 32;

    private SyntheticJourney() {
    }

    /**
     * 열쇠가 맞는가 — 스위치가 켜졌고 설정된 열쇠가 {@link #MIN_KEY_LENGTH} 이상이며 고정 시간 비교로 같을 때만.
     * [JA] キーが合うか — スイッチが有効で、設定キーが最小長以上で、固定時間の比較で等しいときだけ。
     */
    public static boolean keyMatches(boolean enabled, String configuredKey, String presentedKey) {
        if (!enabled || configuredKey == null || presentedKey == null) {
            return false;
        }
        byte[] configured = configuredKey.trim().getBytes(StandardCharsets.UTF_8);
        if (configured.length < MIN_KEY_LENGTH) {
            return false;
        }
        return MessageDigest.isEqual(configured, presentedKey.trim().getBytes(StandardCharsets.UTF_8));
    }

    /** 게이트웨이가 합성 계정이라고 적은 요청인가. [JA] ゲートウェイが合成アカウントと書いたリクエストか。 */
    public static boolean isSyntheticCaller(String userSyntheticHeader) {
        return userSyntheticHeader != null && userSyntheticHeader.trim().equalsIgnoreCase("true");
    }

    /** 주소의 도메인 — 소문자 · 끝의 점을 뗀다. 없으면 빈 문자열. [JA] アドレスのドメイン — 小文字 · 末尾の点を外す。 */
    public static String domainOf(String email) {
        if (email == null) {
            return "";
        }
        int at = email.lastIndexOf('@');
        String d = at < 0 ? "" : email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        return d.endsWith(".") ? d.substring(0, d.length() - 1) : d;
    }

    /** 합성 도메인의 주소인가(그것만으로는 특권이 아니다 — 표시일 뿐). [JA] 合成ドメインのアドレスか(それだけでは特権ではない)。 */
    public static boolean isSyntheticAddress(String email) {
        return DOMAIN.equals(domainOf(email));
    }

    /** {@code .invalid}(RFC 2606 — 어디에도 배달되지 않는다)인가. [JA] .invalid(どこにも配達されない)か。 */
    public static boolean isInvalidDomain(String email) {
        String d = domainOf(email);
        return d.equals("invalid") || d.endsWith(".invalid");
    }
}
