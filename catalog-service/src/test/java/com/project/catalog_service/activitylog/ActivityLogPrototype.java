package com.project.catalog_service.activitylog;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 행동 로그(docs/138) P0 재현용 시안 — 설계 §5 의 원시 표와 집계 질의를 그대로 옮긴 것. 시험에만 있다: 운영 코드 · 마이그레이션은 P1 에서
 * 만들고, 그때 이 시험들이 시안 대신 운영 코드를 부르게 바꾼다.
 * [JA] 行動ログ(docs/138)P0 再現用の試案 — 設計 §5 の生の表と集計クエリをそのまま写したもの。テストにだけある(本番コードは P1 で作る)。
 */
final class ActivityLogPrototype {

    private ActivityLogPrototype() {
    }

    record Row(String session, String origin, long product, String type, String ref, Instant at) {
        LocalDate day() {
            return LocalDate.ofInstant(at, ZoneOffset.UTC);
        }
    }

    record Pair(long product, long other, long sessions, long origins) {
    }

    /** 해시를 담는 모양 — 검색 기록처럼 16진 글자(char 32) 또는 이진(bytea 16). [JA] ハッシュの持ち方 — 16 進文字か、バイナリか。 */
    enum Hash { HEX, BINARY }

    static void createTable(JdbcTemplate jdbc, String table, Hash hash, LocalDate firstDay, int days) {
        String type = hash == Hash.HEX ? "char(32)" : "bytea";
        jdbc.execute("CREATE TABLE " + table + " (day date NOT NULL, session " + type + " NOT NULL, origin " + type
                + " NOT NULL, product_id bigint NOT NULL, type varchar(8) NOT NULL, ref varchar(8) NOT NULL,"
                + " at timestamptz NOT NULL) PARTITION BY RANGE (day)");
        for (int i = 0; i < days; i++) {
            LocalDate d = firstDay.plusDays(i);
            jdbc.execute("CREATE TABLE " + partition(table, d) + " PARTITION OF " + table
                    + " FOR VALUES FROM ('" + d + "') TO ('" + d.plusDays(1) + "')");
        }
    }

    static String partition(String table, LocalDate day) {
        return table + "_" + day.toString().replace("-", "");
    }

    static void insert(JdbcTemplate jdbc, String table, Hash hash, List<Row> rows) {
        String h = hash == Hash.HEX ? "?" : "decode(?, 'hex')";
        jdbc.batchUpdate("INSERT INTO " + table + " (day, session, origin, product_id, type, ref, at) VALUES (?, " + h + ", "
                + h + ", ?, ?, ?, ?)", rows, rows.size(), (ps, r) -> {
                    ps.setDate(1, Date.valueOf(r.day()));
                    ps.setString(2, r.session());
                    ps.setString(3, r.origin());
                    ps.setLong(4, r.product());
                    ps.setString(5, r.type());
                    ps.setString(6, r.ref());
                    ps.setTimestamp(7, Timestamp.from(r.at()));
                });
    }

    /** 출처를 기간 전체에서 센다(설계 §5 의 글 그대로) 또는 한 주 안에서만 센다. [JA] 出所を期間全体で数えるか、一週の中だけで数えるか。 */
    enum OriginCount { WHOLE_PERIOD, WITHIN_A_WEEK }

    /**
     * '함께 본 상품' 쌍. {@code minOrigins} 1 이면 문턱 없음, {@code sessionCap} 0 이면 세션당 상품 수 상한 없음.
     * [JA] 「一緒に見た商品」の組。minOrigins 1 = しきい値なし、sessionCap 0 = セッションごとの商品数の上限なし。
     */
    static String pairsSql(String table, int minOrigins, int sessionCap, OriginCount count) {
        // 묶음이 하나(0)면 max(origins) 가 기간 전체의 수다. [JA] 束が一つなら max(origins) は期間全体の数。
        String bucket = count == OriginCount.WHOLE_PERIOD ? "0" : "date_trunc('week', a.day)";
        return """
                WITH seen AS (SELECT DISTINCT day, session, origin, product_id FROM %s),
                     s AS (SELECT * FROM (SELECT seen.*, row_number() OVER (PARTITION BY day, session ORDER BY product_id) AS n
                                          FROM seen) x WHERE %s),
                     w AS (SELECT %s AS bucket, a.product_id, b.product_id AS other_id,
                                  count(DISTINCT (a.day, a.session)) AS sessions, count(DISTINCT a.origin) AS origins
                           FROM s a JOIN s b ON a.day = b.day AND a.session = b.session AND a.product_id <> b.product_id
                           GROUP BY 1, 2, 3)
                SELECT product_id, other_id, sum(sessions) AS sessions, max(origins) AS origins
                FROM w GROUP BY 1, 2 HAVING max(origins) >= %d
                """.formatted(table, sessionCap == 0 ? "true" : "n <= " + sessionCap, bucket, minOrigins);
    }

    static List<Pair> pairsOf(JdbcTemplate jdbc, String sql, long product) {
        return jdbc.query("SELECT product_id, other_id, sessions, origins FROM (" + sql
                + ") q WHERE product_id = ? ORDER BY sessions DESC, other_id",
                (rs, i) -> new Pair(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)), product);
    }
}
