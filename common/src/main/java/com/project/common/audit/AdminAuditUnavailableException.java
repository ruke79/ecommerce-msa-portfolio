package com.project.common.audit;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 감사 기록을 남기지 못해 관리자 작업을 시작하지 않았다 — 503. 업무 코드는 아직 돌지 않았으므로 다시 해도 된다.
 *
 * <p>[JA] 監査記録を残せなかったので管理者の操作を始めなかった — 503。業務コードはまだ動いていないのでやり直してよい。
 */
public class AdminAuditUnavailableException extends ResponseStatusException {

    private static final long serialVersionUID = 1L;

    public AdminAuditUnavailableException(Throwable cause) {
        super(HttpStatus.SERVICE_UNAVAILABLE, "작업 기록을 남기지 못해 처리하지 않았습니다. 잠시 뒤 다시 시도해 주세요.", cause);
    }
}
