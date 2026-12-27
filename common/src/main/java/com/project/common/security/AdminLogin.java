package com.project.common.security;

import java.time.Duration;
import java.util.OptionalLong;

/**
 * 관리자의 로그인이 언제 시작됐나 — 돈 · 권한을 바꾸는 작업의 "최근 로그인" 판정(보안 감사 D2, docs/141).
 *
 * <p>시각의 출처는 액세스 토큰의 {@value #CLAIM} 클레임 하나다. 게이트웨이가 검증된 토큰에서만 {@value #HEADER} 로 옮기고,
 * 바깥에서 온 같은 이름은 지운다. 토큰을 갱신해도 처음 로그인한 시각 그대로다.
 *
 * <p>[JA] 管理者のログインがいつ始まったか — お金 · 権限を変える操作の「最近のログイン」判定。時刻の出どころはアクセストークンの
 * {@value #CLAIM} クレーム一つ。ゲートウェイが検証済みトークンからだけ {@value #HEADER} に移し、外から来た同名は消す。更新しても最初の時刻のまま。
 */
public final class AdminLogin {

    public static final String CLAIM = "auth_time";
    public static final String HEADER = "User-Auth-Time";

    /** 노드 사이 시계 차이 — 이보다 먼 미래의 시각은 믿지 않는다. [JA] ノード間の時計のずれ — これより先の時刻は信じない */
    private static final long SKEW_SECONDS = 60;

    private AdminLogin() {
    }

    /** 시각이 없으면 최근이 아니다(닫힌 쪽). [JA] 時刻がなければ「最近」ではない(閉じる側) */
    public static boolean isRecent(OptionalLong loginAtEpochSec, long nowEpochSec, Duration window) {
        if (loginAtEpochSec.isEmpty()) {
            return false;
        }
        long age = nowEpochSec - loginAtEpochSec.getAsLong();
        return age >= -SKEW_SECONDS && age <= window.toSeconds();
    }

    public static OptionalLong parse(String epochSec) {
        try {
            return epochSec == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(epochSec.trim()));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }
}
