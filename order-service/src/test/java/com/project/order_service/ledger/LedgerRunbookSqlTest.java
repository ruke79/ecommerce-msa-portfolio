package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 원장 런북의 SQL(docs/129 · {@code ops/sql/ledger}) — 점검 질의가 앱의 대사 질의와 같은 글인지, 쓰는 파일이 원장을 고치거나 지우거나
 * 트리거를 끄지 않는지. 실제로 돌리는 것은 {@link LedgerRunbookSqlIntegrationTest}.
 *
 * <p>[JA] 元帳ランブックの SQL — 点検の質疑がアプリの照合質疑と同じ文か、書くファイルが元帳を直したり消したりトリガーを切ったりしないか。
 */
@DisplayName("원장 런북 SQL — 앱 대사 질의와 같고, 고치기 · 지우기 · 트리거 끄기 없음")
class LedgerRunbookSqlTest {

    static final Path DIR = Path.of("..", "ops", "sql", "ledger");

    static String norm(String s) {
        return s.replaceAll("--[^\n]*", " ").replaceAll("\\s+", " ").trim();
    }

    static String read(String f) throws IOException {
        return Files.readString(DIR.resolve(f));
    }

    @Test
    @DisplayName("점검 · 목록은 MISMATCHES 의 결제된 주문 · 잔액 · 판정을 그대로 쓴다")
    void checkAndListMatchTheAppQuery() throws IOException {
        String app = norm(LedgerReconciliation.MISMATCHES);
        String ctes = app.substring(app.indexOf("WITH paid AS ("), app.indexOf("SELECT p.order_id"));
        String where = app.substring(app.indexOf("WHERE (b.order_id IS NULL"), app.indexOf("ORDER BY p.order_id"));
        for (String f : List.of("check.sql", "list.sql")) {
            String sql = norm(read(f));
            assertThat(sql).as(f + " — 결제된 주문 · 잔액 CTE").contains(ctes.trim());
            assertThat(sql).as(f + " — 어긋남 판정").contains(where.trim());
        }
    }

    @Test
    @DisplayName("점검의 균형은 BALANCE 의 거래별 합을 그대로 쓰고, 줄 없는 거래 · 차변 ≠ 대변을 센다")
    void checkUsesTheAppBalance() throws IOException {
        String app = norm(LedgerReconciliation.BALANCE);
        String perTx = app.substring(app.indexOf("SELECT tx.transaction_id"), app.indexOf(") SELECT count(*)"));
        String sql = norm(read("check.sql"));
        assertThat(sql).contains(perTx.trim()).contains("WHERE n = 0 OR d <> c");
    }

    @Test
    @DisplayName("런북 SQL 은 원장을 고치지 · 지우지 않고 트리거를 끄지 않는다(B-125) — 쓰기는 INSERT 와 미리 보기(ROLLBACK)뿐")
    void noUpdateDeleteOrTriggerBypass() throws IOException {
        try (var files = Files.list(DIR)) {
            List<Path> sqls = files.filter(p -> p.toString().endsWith(".sql")).toList();
            assertThat(sqls).hasSizeGreaterThanOrEqualTo(5);
            for (Path p : sqls) {
                String sql = norm(Files.readString(p)).toLowerCase(Locale.ROOT);
                assertThat(sql).as(p.toString())
                        .doesNotContain("update ").doesNotContain("delete ").doesNotContain("truncate")
                        .doesNotContain("disable trigger").doesNotContain("session_replication_role")
                        .doesNotContain("drop ").doesNotContain("alter table");
            }
        }
        // 쓰는 두 파일은 apply 가 없으면 되돌린다 [JA] 書く二つは apply がなければ戻す
        for (String f : List.of("reverse.sql", "post.sql")) {
            String sql = read(f);
            assertThat(sql).as(f).contains("\\if :{?apply}").contains("ROLLBACK;").contains("BEGIN;");
            assertThat(sql.indexOf("ROLLBACK;")).as(f + " — ROLLBACK 은 \\else 안").isGreaterThan(sql.indexOf("\\else"));
        }
    }
}
