package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 이름 검색 실행 계획 도구(ops/tools/name-search-explain.sh) — docs/106 §9.
 *
 * <p>가짜 kubectl 이 보낸 SQL 을 받아 두고, 정해 둔 psql 출력(계획 · 시간 초과 오류)을 돌려준다. 지키는 것:
 * ① 세션이 읽기 전용 · 질의마다 statement_timeout(TIMEOUT_MS) ② 검색어마다 many 를 f 로 되돌린다(시간 초과 뒤 앞 값이 남지 않게)
 * ③ 작은따옴표 검색어가 psql \echo 를 깨지 않는다 · like 이스케이프 ④ 시간 초과는 ⏱ 와 상한 값으로 표 · 요약에 남는다,
 * 공백 든 검색어도 열이 밀리지 않고 느린 순으로 ⑤ 백업 시간대 · 잘못된 상한은 DB 에 닿기 전에 거절.
 *
 * <p>[JA] 偽 kubectl が送られた SQL を受け取り、決めた psql 出力(計画 · タイムアウト)を返す。読み取り専用 · 上限 · many の初期化 ·
 * 引用符 · タイムアウトの表示 · 列のずれ · バックアップ時間帯の拒否を見る。
 */
@DisplayName("ops/tools/name-search-explain.sh — 이름 검색 실행 계획 (docs/106 §9)")
class NameSearchExplainScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash"));
    }

    private record Run(int code, String out) {
    }

    /** psql 이 내는 모양 — 흔한 말(목록까지) · 먼저 읽기 시간 초과 · 작은따옴표 든 드문 말. */
    // [JA] psql が出す形 — ありふれた語(一覧まで) · 先読みタイムアウト · 単引用符入りの珍しい語。
    private static final String PSQL_OUT = String.join("\n",
            "=== wireless earbuds",
            "--- probe",
            "                         QUERY PLAN",
            " Limit  (cost=12.0..40.1 rows=1001 width=8) (actual rows=1001 loops=1)",
            "   Buffers: shared hit=32 read=5",
            "   ->  Bitmap Heap Scan on product p  (cost=12.0..40.1 rows=1001 width=8) (actual rows=1001 loops=1)",
            "         Buffers: shared hit=32 read=5",
            " Planning:",
            "   Buffers: shared hit=7",
            " Execution Time: 95.812 ms",
            "--- list",
            " Limit  (cost=0.43..10.10 rows=11 width=100) (actual rows=11 loops=1)",
            "   Buffers: shared hit=4",
            " Execution Time: 0.087 ms",
            "=== hat",
            "--- probe",
            "psql:<stdin>:20: ERROR:  canceling statement due to statement timeout",
            "psql:<stdin>:21: ERROR:  current transaction is aborted, commands ignored until end of transaction block",
            "=== it's",
            "--- probe",
            " Limit  (cost=1.0..9.0 rows=3 width=8) (actual rows=3 loops=1)",
            "   Buffers: shared hit=2362",
            " Execution Time: 392.280 ms",
            "");

    private Path terms() throws IOException {
        return Files.writeString(tmp.resolve("terms.txt"), "# 머리\nwireless earbuds\n\nhat\nit's\n50%_off!\n", StandardCharsets.UTF_8);
    }

    private Run run(Map<String, String> env) throws Exception {
        Path fake = tmp.resolve("fake-kubectl");
        Files.writeString(fake, "#!/usr/bin/env bash\ncat > \"$FAKE_DIR/sent.sql\"\necho \"$*\" > \"$FAKE_DIR/args\"\ncat \"$FAKE_DIR/psql.out\"\n",
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(tmp.resolve("psql.out"), PSQL_OUT, StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", repoRoot().resolve("ops/tools/name-search-explain.sh").toString(),
                terms().toString());
        pb.environment().put("KUBECTL", fake.toString());
        pb.environment().put("FAKE_DIR", tmp.toString());
        pb.environment().put("OUT_DIR", tmp.toString());
        pb.environment().put("UTC_HHMM", "1200");
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("① ② ③ 보낸 SQL — 읽기 전용 · 상한 · 검색어마다 many=f · 따옴표 · like 이스케이프 · 세 글자 이상만 비트맵 고정")
    void sentSqlIsReadOnlyBoundedAndQuoted() throws Exception {
        assumeTrue(posix());
        Run r = run(Map.of("TIMEOUT_MS", "7000"));
        assertThat(r.code()).as(r.out()).isZero();
        String sql = Files.readString(tmp.resolve("sent.sql"));
        assertThat(sql).startsWith("set default_transaction_read_only = on;\nset statement_timeout = 7000;\n");
        assertThat(sql).doesNotContain("ON_ERROR_STOP 1");
        // 검색어 넷 — 각각 many 를 f 로 되돌린다
        // [JA] 検索語四つ — それぞれ many を f に戻す
        assertThat(sql.split("\\\\set many f", -1)).hasSize(5);
        assertThat(sql).contains("\\echo '=== it''s'").contains("product.search_key('it''s')");
        assertThat(sql).contains("product.search_key('50!%!_off!!')");
        // 'hat' 은 세 글자 — 비트맵 고정, 앱(SearchService.BITMAP_ONLY)과 같다
        // [JA] 'hat' は三文字 — ビットマップ固定、アプリ(SearchService.BITMAP_ONLY)と同じ
        String hat = sql.substring(sql.indexOf("=== hat"), sql.indexOf("=== it''s"));
        assertThat(hat).contains("set_config('enable_seqscan','off',true)").contains("set_config('enable_indexscan','off',true)");
        assertThat(sql).contains("set_config('enable_bitmapscan','off',true)");
        assertThat(Files.readString(tmp.resolve("args"))).contains("-n postgres exec -i deploy/postgres -c postgres -- psql -X -q -U postgres -d productdb");
    }

    @Test
    @DisplayName("④ 표 · 요약 — 시간 초과는 ⏱ · 상한 값, 공백 든 검색어도 열이 밀리지 않고 느린 순으로")
    void timeoutIsReportedAndRowsSortByTime() throws Exception {
        assumeTrue(posix());
        Run r = run(Map.of());
        assertThat(r.code()).as(r.out()).isZero();
        List<String> rows = r.out().lines().filter(l -> l.startsWith("hat") || l.startsWith("it's") || l.startsWith("wireless")).toList();
        assertThat(rows).hasSize(3);
        // 느린 순: 시간 초과(15000) → it's(392) → wireless earbuds(95.8 + 0.09)
        // [JA] 遅い順: タイムアウト(15000) → it's(392) → wireless earbuds(95.8 + 0.09)
        assertThat(rows.get(0)).startsWith("hat").contains("15000").contains("⏱先読");
        assertThat(rows.get(1)).startsWith("it's").contains("392.280").contains("2362");
        assertThat(rows.get(2)).startsWith("wireless earbuds").contains("1001").contains("95.812").contains("0.087")
                .doesNotContain("⏱");
        // 먼저 읽기의 버퍼는 Limit 줄 바로 아래(계획 전체)의 것 — Planning 의 hit=7 이 아니다
        // [JA] 先読みのバッファは Limit 行のすぐ下(プラン全体)のもの — Planning の hit=7 ではない
        assertThat(rows.get(2).split("\\s+")).contains("32", "5");
        assertThat(r.out()).contains(">>> 3個 · 平均 5163ms · 300ms 超え 2 · 1秒超え 1 · タイムアウト(15000ms) 1 · エラー 0");
    }

    @Test
    @DisplayName("⑤ 백업 · 정리 시간대 · 잘못된 상한은 DB 에 닿기 전에 거절")
    void refusesBackupWindowAndBadTimeout() throws Exception {
        assumeTrue(posix());
        Run window = run(Map.of("UTC_HHMM", "0300"));
        assertThat(window.code()).isNotZero();
        assertThat(window.out()).contains("バックアップ · 整理の時間帯");
        assertThat(tmp.resolve("sent.sql")).doesNotExist();

        Run bad = run(Map.of("TIMEOUT_MS", "0"));
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("TIMEOUT_MS は正の整数");
        assertThat(tmp.resolve("sent.sql")).doesNotExist();
    }
}
