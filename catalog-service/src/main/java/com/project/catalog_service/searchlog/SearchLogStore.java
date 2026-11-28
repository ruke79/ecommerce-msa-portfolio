package com.project.catalog_service.searchlog;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 검색 기록 집계 표(catalog V25 — {@code product.search_term_daily} · {@code search_term_origin} · {@code search_blocklist}).
 *
 * <p>컨슈머의 한 묶음은 한 트랜잭션 — 날짜 · 검색어마다 횟수를 더하고(upsert) 출처를 넣는다(이미 있으면 그대로). 묶음 안에서
 * 먼저 합쳐 문장 수를 줄인다. 실패하면 묶음이 다시 오는데, 같은 트랜잭션이라 반쯤 더해진 채 남지 않는다.
 *
 * <p>[JA] 検索ログの集計表。コンシューマの一束は一トランザクション — 日付 · 語ごとに回数を足し(upsert)、出所を入れる。
 */
@Repository
public class SearchLogStore {

    /** 많이 찾은 검색어 한 줄. [JA] よく探された語の一行。 */
    public record TermCount(String term, long searches, long zeroResults) {
    }

    /** 제안 후보 한 줄 — {@code origins} 는 한 주 안에서 센 서로 다른 출처의 최댓값. [JA] 提案候補の一行。 */
    public record Popular(String term, long searches, long origins) {
    }

    /** 기간 합계. [JA] 期間の合計。 */
    public record Totals(long searches, long zeroResults) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    @Autowired
    public SearchLogStore(DataSource dataSource, PlatformTransactionManager transactionManager) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = new TransactionTemplate(transactionManager);
    }

    public static LocalDate dayOf(long epochMillis) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    }

    /** 컨슈머 한 묶음을 더한다. [JA] コンシューマの一束を足す。 */
    public void record(List<SearchPerformedEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        Map<List<Object>, long[]> daily = new LinkedHashMap<>();
        Set<List<Object>> origins = new LinkedHashSet<>();
        for (SearchPerformedEvent e : events) {
            long[] c = daily.computeIfAbsent(List.of(dayOf(e.at()), e.term()), k -> new long[2]);
            c[0]++;
            if (e.zero()) {
                c[1]++;
            }
            origins.add(List.of(SearchOriginHasher.weekOf(Instant.ofEpochMilli(e.at())), e.term(), e.origin()));
        }
        List<Object[]> dailyRows = new ArrayList<>();
        daily.forEach((k, c) -> dailyRows.add(new Object[] { Date.valueOf((LocalDate) k.get(0)), k.get(1), c[0], c[1] }));
        List<Object[]> originRows = new ArrayList<>();
        origins.forEach(k -> originRows.add(new Object[] { Date.valueOf((LocalDate) k.get(0)), k.get(1), k.get(2) }));
        tx.executeWithoutResult(status -> {
            jdbc.batchUpdate("""
                    INSERT INTO product.search_term_daily (day, term, searches, zero_results) VALUES (?, ?, ?, ?)
                    ON CONFLICT (day, term) DO UPDATE
                    SET searches = search_term_daily.searches + EXCLUDED.searches,
                        zero_results = search_term_daily.zero_results + EXCLUDED.zero_results
                    """, dailyRows);
            jdbc.batchUpdate("""
                    INSERT INTO product.search_term_origin (week, term, origin) VALUES (?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """, originRows);
        });
    }

    /** {@code since} 부터의 합계. [JA] since からの合計。 */
    public Totals totals(LocalDate since) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(searches), 0), coalesce(sum(zero_results), 0)
                FROM product.search_term_daily WHERE day >= ?
                """, (rs, i) -> new Totals(rs.getLong(1), rs.getLong(2)), Date.valueOf(since));
    }

    /** 많이 찾은 검색어 — {@code zeroOnly} 면 0건이 많은 순서. [JA] よく探された語 — zeroOnly ならゼロ件の多い順。 */
    public List<TermCount> top(LocalDate since, int limit, boolean zeroOnly) {
        String order = zeroOnly ? "zero_results DESC, searches DESC" : "searches DESC, zero_results DESC";
        return jdbc.query("""
                SELECT term, sum(searches) AS searches, sum(zero_results) AS zero_results
                FROM product.search_term_daily WHERE day >= ?
                GROUP BY term
                """ + (zeroOnly ? "HAVING sum(zero_results) > 0\n" : "") + "ORDER BY " + order + ", term LIMIT ?",
                (rs, i) -> new TermCount(rs.getString(1), rs.getLong(2), rs.getLong(3)), Date.valueOf(since), limit);
    }

    /**
     * 한 주 안에서 서로 다른 출처가 {@code minOrigins} 이상인 검색어 — 횟수 순서. 한 사람(한 IP)은 몇 주를 찾아도 한 주에 1 이다.
     * [JA] 一週の中で異なる出所が minOrigins 以上の語 — 回数順。一人(一つの IP)は何週探しても一週に 1。
     */
    public List<Popular> popular(LocalDate since, int minOrigins, int limit) {
        return jdbc.query("""
                SELECT o.term, coalesce(d.searches, 0), o.origins
                FROM (SELECT term, max(n) AS origins
                      FROM (SELECT week, term, count(*) AS n FROM product.search_term_origin
                            WHERE week >= ? GROUP BY week, term) w
                      GROUP BY term HAVING max(n) >= ?) o
                LEFT JOIN (SELECT term, sum(searches) AS searches FROM product.search_term_daily
                           WHERE day >= ? GROUP BY term) d ON d.term = o.term
                ORDER BY 2 DESC, o.term LIMIT ?
                """, (rs, i) -> new Popular(rs.getString(1), rs.getLong(2), rs.getLong(3)),
                Date.valueOf(SearchOriginHasher.weekOf(since.atStartOfDay().toInstant(ZoneOffset.UTC))), minOrigins,
                Date.valueOf(since), limit);
    }

    /** 보존 기간이 지난 줄을 지운다 — 지운 줄 수. [JA] 保存期間を過ぎた行を消す — 消した行数。 */
    public int purgeBefore(LocalDate cutoff) {
        return tx.execute(status -> jdbc.update("DELETE FROM product.search_term_daily WHERE day < ?", Date.valueOf(cutoff))
                + jdbc.update("DELETE FROM product.search_term_origin WHERE week < ?", Date.valueOf(cutoff)));
    }

    public List<String> blockedTerms() {
        return jdbc.queryForList("SELECT term FROM product.search_blocklist ORDER BY term", String.class);
    }

    public void block(String term, String reason) {
        jdbc.update("""
                INSERT INTO product.search_blocklist (term, reason) VALUES (?, ?)
                ON CONFLICT (term) DO UPDATE SET reason = EXCLUDED.reason
                """, term, reason);
    }

    public boolean unblock(String term) {
        return jdbc.update("DELETE FROM product.search_blocklist WHERE term = ?", term) > 0;
    }
}
