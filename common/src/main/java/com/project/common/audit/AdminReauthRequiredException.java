package com.project.common.audit;

import java.time.Duration;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 최근에 로그인하지 않은 관리자의 돈 · 권한 작업 — 403. 업무 코드는 돌지 않았다(docs/141).
 *
 * <p>[JA] 最近ログインしていない管理者によるお金 · 権限の操作 — 403。業務コードは動いていない。
 */
public class AdminReauthRequiredException extends ResponseStatusException {

    private static final long serialVersionUID = 1L;

    /** 화면이 까닭을 가리는 표식 — 문구는 언어마다 달라 견줄 수 없다. [JA] 画面が理由を見分ける印 — 文言は言語ごとに違い比べられない。 */
    public static final String CODE = "admin_reauth_required";

    public AdminReauthRequiredException(Duration window) {
        super(HttpStatus.FORBIDDEN, "관리자 계정으로 돈이나 권한을 다룰 때는 다시 로그인해야 합니다. 로그아웃했다가 다시 로그인한 뒤 "
                + window.toMinutes() + "분 안에 처리해 주세요.");
    }
}
