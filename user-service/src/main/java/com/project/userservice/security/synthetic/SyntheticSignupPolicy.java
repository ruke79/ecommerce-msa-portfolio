package com.project.userservice.security.synthetic;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 가입이 합성 고객(매일 여정 실행기 — docs/133 §5-1)인지, 보통 손님인지, 거절인지 정한다.
 * [JA] 登録が合成顧客(毎日のジャーニー実行器 — docs/133 §5-1)か、普通の客か、拒否かを決める。
 *
 * <p>⚠️ 합성 계정의 특권(합성 결제 · 우편함 · 모의 택배사)은 <b>비밀 열쇠에서만</b> 나온다 — 이메일 도메인 · 머리처럼
 * 사용자가 정할 수 있는 값에서 나오면 누구나 {@code x@synthetic.invalid} 로 가입해 무료 주문을 만든다.
 * [JA] ⚠️ 合成アカウントの特権は秘密のキーからだけ出る — メールのドメインやヘッダーのように利用者が決められる値から出してはいけない。
 *
 * <p>{@code .invalid}(RFC 2606 — 어디에도 배달되지 않는 도메인)는 열쇠 없이는 가입하지 못한다. 받을 수 없는 주소로
 * 확인 메일을 보내면 반송이 쌓여 발신 도메인 평판이 떨어진다(docs/133 §7-1 ① · ⑤).
 * [JA] .invalid はキーなしでは登録できない。受け取れないアドレスへ確認メールを送ると返送が積もり、送信ドメインの評判が落ちる。
 */
@Component
public class SyntheticSignupPolicy {

    /** 실행기가 싣는 머리. 값은 {@code k8s/20-secret} 의 {@code SYNTHETIC_JOURNEY_KEY}. [JA] 実行器が載せるヘッダー。 */
    public static final String KEY_HEADER = "X-Synthetic-Key";

    /** 합성 계정의 이메일 도메인 — 열쇠가 맞아도 이 도메인이 아니면 거절한다. [JA] 合成アカウントのメールドメイン。 */
    public static final String SYNTHETIC_DOMAIN = "synthetic.invalid";

    /** 짧은 열쇠는 켜져 있어도 받지 않는다 — 빈 값 · 자리표시자로 켜지는 사고를 막는다. [JA] 短いキーは受け付けない。 */
    static final int MIN_KEY_LENGTH = 32;

    public enum Decision {
        /** 보통 손님 — 지금까지와 같다. [JA] 普通の客 — 今までと同じ。 */
        CUSTOMER,
        /** 합성 고객 — {@code sign_up_method='synthetic'}. [JA] 合成顧客。 */
        SYNTHETIC,
        /** 400 — 받을 수 없는 주소. [JA] 400 — 受け取れないアドレス。 */
        REJECT
    }

    private final boolean enabled;
    private final byte[] key;

    public SyntheticSignupPolicy(
            @Value("${SYNTHETIC_JOURNEY_ENABLED:false}") boolean enabled,
            @Value("${SYNTHETIC_JOURNEY_KEY:}") String key) {
        this.enabled = enabled;
        this.key = key == null ? new byte[0] : key.trim().getBytes(StandardCharsets.UTF_8);
    }

    /** 스위치가 꺼진 정책 — 빈이 없는 곳(슬라이스 시험)의 기본값. [JA] スイッチが切れたポリシー — Bean の無い所の既定値。 */
    public static SyntheticSignupPolicy disabled() {
        return new SyntheticSignupPolicy(false, "");
    }

    public Decision decide(String email, String presentedKey) {
        String domain = domainOf(email);
        if (keyMatches(presentedKey)) {
            return SYNTHETIC_DOMAIN.equals(domain) ? Decision.SYNTHETIC : Decision.REJECT;
        }
        if (domain.equals("invalid") || domain.endsWith(".invalid")) {
            return Decision.REJECT;
        }
        return Decision.CUSTOMER;
    }

    /** 고정 시간 비교 — 열쇠를 한 글자씩 맞혀 보지 못하게. [JA] 固定時間の比較 — キーを一文字ずつ当てられないように。 */
    private boolean keyMatches(String presented) {
        if (!enabled || key.length < MIN_KEY_LENGTH || presented == null) {
            return false;
        }
        return MessageDigest.isEqual(key, presented.trim().getBytes(StandardCharsets.UTF_8));
    }

    private static String domainOf(String email) {
        if (email == null) {
            return "";
        }
        int at = email.lastIndexOf('@');
        String d = at < 0 ? "" : email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        return d.endsWith(".") ? d.substring(0, d.length() - 1) : d;
    }
}
