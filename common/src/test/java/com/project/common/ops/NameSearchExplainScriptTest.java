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
 * 공백 든 검색어도 열이 밀리지 않고 느린 순으로 ⑤ 백업 시간대 · 잘못된 상한은 DB 에 닿기 전에 거절
 * ⑥ NGRAMS=1 — 2글자 조각 스위치를 켠 앱과 같은 SQL(두 글자 말에만 조각 조건 · 비트맵 고정), 한글 · 가나는 로캘(C 포함)과 상관없이 글자로 센다.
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
        return run(env, terms());
    }

    private Run run(Map<String, String> env, Path terms) throws Exception {
        Path fake = tmp.resolve("fake-kubectl");
        Files.writeString(fake, "#!/usr/bin/env bash\ncat > \"$FAKE_DIR/sent.sql\"\necho \"$*\" > \"$FAKE_DIR/args\"\ncat \"$FAKE_DIR/psql.out\"\n",
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(tmp.resolve("psql.out"), PSQL_OUT, StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", repoRoot().resolve("ops/tools/name-search-explain.sh").toString(),
                terms.toString());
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
        // 목록은 앱의 BACKWARD_ONLY 와 같다 — 비트맵 · 표 훑기 둘 다 끔(2026-12-10 v2b 실패 고침 9c44b2866)
        // [JA] 一覧はアプリの BACKWARD_ONLY と同じ — ビットマップ · 表走査を両方切る(2026-12-10 v2b 失敗の修正)
        assertThat(sql).contains("set_config('enable_bitmapscan','off',true), set_config('enable_seqscan','off',true)");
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

    @Test
    @DisplayName("⑥ NGRAMS=1 — 조각 조건은 두 글자 말에만(앱 shortNameTerm · hasBigram), 그 말은 비트맵 고정 · 한글 · 가나는 로캘과 상관없이 글자")
    void ngramsModeMatchesApp() throws Exception {
        assumeTrue(posix());
        Path terms = Files.writeString(tmp.resolve("ngram-terms.txt"), "샌들\ngoods\nシャツ\nab c\n", StandardCharsets.UTF_8);
        // LC_ALL=C — 운영 노드의 비대화형 ssh 로캘은 정해져 있지 않다(C 면 grep [[:alnum:]] 이 한글 · 가나를 못 센다)
        // [JA] LC_ALL=C — 本番ノードの非対話 ssh のロケールは決まっていない(C だと grep [[:alnum:]] がハングル · かなを数えられない)
        Run on = run(Map.of("NGRAMS", "1", "LC_ALL", "C"), terms);
        assertThat(on.code()).as(on.out()).isZero();
        assertThat(on.out()).contains("NGRAMS=1");
        String sql = Files.readString(tmp.resolve("sent.sql"));
        String sandals = sql.substring(sql.indexOf("=== 샌들"), sql.indexOf("=== goods"));
        String goods = sql.substring(sql.indexOf("=== goods"), sql.indexOf("=== シャツ"));
        String shirt = sql.substring(sql.indexOf("=== シャツ"), sql.indexOf("=== ab c"));
        String abc = sql.substring(sql.indexOf("=== ab c"));
        String bitmapOnly = "set_config('enable_seqscan','off',true), set_config('enable_indexscan','off',true)";
        // 두 글자 말 — 앱의 name_ngrams_match 와 같은 꼴(연산자 — GIN), 먼저 읽기 비트맵 고정
        // [JA] 2 文字の語 — アプリの name_ngrams_match と同じ形(演算子 — GIN)、先読みはビットマップ固定
        assertThat(sandals).contains("p.name_ngrams @> product.name_bigrams(product.search_key('샌들'))").contains(bitmapOnly);
        // 세 글자 묶음이 있는 말은 trigram 경로 그대로 — 조각 조건 없음(v2b 첫 회차의 실패)
        // [JA] 3 文字の並びがある語は trigram 経路のまま — 断片条件なし(v2b 初回の失敗)
        assertThat(goods).doesNotContain("name_ngrams").contains(bitmapOnly);
        assertThat(shirt).doesNotContain("name_ngrams").contains(bitmapOnly);
        // 띄어 쓴 말 — 가장 긴 묶음이 ab(두 글자)라 조각 조건(앱 hasBigram 도 최장 묶음을 본다)
        // [JA] 空白入りの語 — 最長の並びが ab(2 文字)なので断片条件(アプリの hasBigram も最長の並びを見る)
        assertThat(abc).contains("name_ngrams").contains(bitmapOnly);

        Run off = run(Map.of("LC_ALL", "C"), terms);
        assertThat(off.code()).as(off.out()).isZero();
        String sqlOff = Files.readString(tmp.resolve("sent.sql"));
        assertThat(sqlOff).doesNotContain("name_ngrams");
        String sandalsOff = sqlOff.substring(sqlOff.indexOf("=== 샌들"), sqlOff.indexOf("=== goods"));
        assertThat(sandalsOff).doesNotContain(bitmapOnly);
        // 스위치 꺼짐에서도 세 글자 가나는 비트맵 고정 — 로캘과 상관없이 앱(Character.isLetterOrDigit)과 같게 센다
        // [JA] スイッチ無効でも 3 文字のかなはビットマップ固定 — ロケールに関係なくアプリ(Character.isLetterOrDigit)と同じに数える
        String shirtOff = sqlOff.substring(sqlOff.indexOf("=== シャツ"), sqlOff.indexOf("=== ab c"));
        assertThat(shirtOff).contains(bitmapOnly);

        Run bad = run(Map.of("NGRAMS", "yes"), terms);
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("NGRAMS は 0 または 1");
    }
}
