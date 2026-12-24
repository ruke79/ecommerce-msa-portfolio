package com.project.common.observability;

import java.util.Locale;
import java.util.Set;

/**
 * 합성 요청(시험 · 탐침)을 손님 요청과 가르는 지표 태그 {@code traffic} — docs/118 §2-2.
 *
 * <p>시험 · 탐침은 머리 {@link #HEADER} 에 자기 이름을 싣는다(1단계 — k6 · limit-run · search-eval · blackbox · 셸 스크립트).
 * 그 값이 {@link #ALLOWED} 에 있으면 {@code traffic="synthetic"}, 아니면(머리 없음 · 모르는 값) {@code customer}.
 * 태그 값은 둘뿐이다 — 이름은 지표에 올리지 않는다(시리즈가 많아야 두 배, 이름은 로그 · 추적에서 본다).
 *
 * <p>위조: 손님이 머리를 흉내 내면 <b>자기 요청만</b> SLI 에서 빠진다 — 남의 오류를 숨기거나 부풀릴 수 없다(받아들인다).
 * 허용 목록은 아무 값이나 합성으로 세지 않게 — 오타 · 새 도구는 손님으로 남아 SLI 에서 보인다.
 *
 * <p>[JA] 合成リクエスト(試験 · プローブ)を客のリクエストと分ける指標タグ traffic。ヘッダー X-Synthetic の値が許可リストに
 *      あれば synthetic、なければ customer。値は二つだけ(名前は指標に載せない)。偽装しても自分のリクエストが SLI から外れるだけ。
 */
public final class SyntheticTraffic {

    /** 시험 · 탐침이 싣는 머리. [JA] 試験 · プローブが載せるヘッダー */
    public static final String HEADER = "X-Synthetic";

    /** 지표 태그 이름. [JA] 指標タグの名前 */
    public static final String TAG = "traffic";

    public static final String SYNTHETIC = "synthetic";
    public static final String CUSTOMER = "customer";

    /**
     * 합성으로 셀 머리 값 — docs/118 §2-2. 새 도구는 여기와 문서에 함께 더한다.
     * {@code ops} 는 셸 스크립트(ops/*.sh)의 curl 스모크 · 사전 점검.
     * [JA] 合成として数えるヘッダー値。新しい道具はここと文書に一緒に足す。ops はシェルスクリプトの curl。
     */
    public static final Set<String> ALLOWED = Set.of(
            "k6", "daily-load", "limit-run", "search-eval", "site-probe", "search-canary", "ops",
            // 매일 합성 고객 여정(docs/133 §5-1 — ops/80). [JA] 毎日の合成顧客ジャーニー。
            "daily-journey");

    private SyntheticTraffic() {
    }

    /** 머리 값 → 태그 값. 앞뒤 공백 · 대소문자는 무시한다. [JA] ヘッダー値 → タグ値 */
    public static String classify(String headerValue) {
        if (headerValue == null) {
            return CUSTOMER;
        }
        return ALLOWED.contains(headerValue.trim().toLowerCase(Locale.ROOT)) ? SYNTHETIC : CUSTOMER;
    }
}
