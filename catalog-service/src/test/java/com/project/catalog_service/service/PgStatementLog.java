package com.project.catalog_service.service;

import java.util.regex.Pattern;

/**
 * 시험 PostgreSQL 의 문장 로그({@code log_statement=all})에서 바인딩된 {@code set_config($1, 'off', true)} 를 값이 든 모양으로 —
 * 계획 스위치를 켜고 끄는 순서를 보는 시험이 바인딩 전과 같은 패턴으로 읽게 한다(2026-12-05, SearchService.withPlanner 가 이름을 바인딩).
 * 로그 모양: {@code LOG:  execute <unnamed>: select set_config($1, 'off', true)} 다음 줄 {@code DETAIL:  Parameters: $1 = 'enable_seqscan'}.
 * [JA] 試験 PostgreSQL の文ログで、バインドされた set_config($1, …) を値の入った形に戻す。
 */
final class PgStatementLog {

    private static final Pattern BOUND_SET_CONFIG = Pattern.compile(
            "set_config\\(\\$1, '(on|off)', true\\)([^\\n]*)\\n[^\\n]*DETAIL:\\s+parameters: \\$1 = '([a-z_]+)'",
            Pattern.CASE_INSENSITIVE);

    private PgStatementLog() {
    }

    static String inline(String log) {
        return BOUND_SET_CONFIG.matcher(log).replaceAll("set_config('$3', '$1', true)$2");
    }
}
