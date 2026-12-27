package com.project.common.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.sql.DataSource;

/**
 * 관리자 감사 표에 한 줄을 쌓는다 — 부르는 쪽의 트랜잭션과 상관없이 자기 연결에서 바로 커밋한다(업무가 롤백돼도 시도는 남는다).
 *
 * <p>[JA] 管理者監査テーブルに一行を積む — 呼び出し側のトランザクションとは別の接続で即コミットする(業務がロールバックしても試行は残る)。
 */
public class AdminAuditLog {

    /** 결과의 갈래. [JA] 結果の区分 */
    public enum Outcome { OK, REJECTED, FAILED }

    private static final Pattern TABLE = Pattern.compile("[a-z_]+\\.[a-z_]+");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    private static final int TIMEOUT_SECONDS = 3;

    private final DataSource dataSource;
    private final String insert;

    public AdminAuditLog(DataSource dataSource, String table) {
        if (table == null || !TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("admin-audit.table: " + table);
        }
        this.dataSource = dataSource;
        this.insert = "INSERT INTO " + table
                + " (request_id, phase, actor_id, action, target, detail, outcome, http_status, error, trace_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    }

    public void attempt(UUID requestId, String actorId, String action, String target, String detail, String traceId)
            throws SQLException {
        write(requestId, "ATTEMPT", actorId, action, target, detail, null, null, null, traceId);
    }

    public void result(UUID requestId, String actorId, String action, String target, String detail, Outcome outcome,
            Integer httpStatus, String error, String traceId) throws SQLException {
        write(requestId, "RESULT", actorId, action, target, detail, outcome.name(), httpStatus, error, traceId);
    }

    private void write(UUID requestId, String phase, String actorId, String action, String target, String detail,
            String outcome, Integer httpStatus, String error, String traceId) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(insert)) {
            ps.setQueryTimeout(TIMEOUT_SECONDS);
            ps.setObject(1, requestId);
            ps.setString(2, phase);
            ps.setString(3, clean(actorId, 64));
            ps.setString(4, action);
            ps.setString(5, clean(target, 200));
            ps.setString(6, clean(detail, 200));
            ps.setString(7, outcome);
            if (httpStatus == null) {
                ps.setNull(8, Types.INTEGER);
            } else {
                ps.setInt(8, httpStatus);
            }
            ps.setString(9, clean(error, 120));
            ps.setString(10, clean(traceId, 64));
            ps.executeUpdate();
            if (!c.getAutoCommit()) {
                c.commit();
            }
        }
    }

    /** 제어 문자(줄바꿈 · NUL)를 빼고 열 길이에서 자른다 — 긴 제목 때문에 작업이 막히지 않게. [JA] 制御文字を除き列の長さで切る */
    static String clean(String value, int max) {
        if (value == null) {
            return null;
        }
        String s = CONTROL.matcher(value).replaceAll(" ");
        if (s.length() <= max) {
            return s;
        }
        int end = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, end);
    }
}
