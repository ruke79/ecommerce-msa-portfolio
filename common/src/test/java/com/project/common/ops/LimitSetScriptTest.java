package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
 * 검색 한계 조합 목록(ops/tools/limit-set.py) — docs/111 §2-7.
 *
 * <p>가짜 kubectl(파이썬)이 보낸 SQL 을 받아 두고 정해 둔 집계 · 건수를 돌려준다. 지키는 것:
 * ① 세션이 읽기 전용 · 질의마다 statement_timeout ② 같은 SKU 의 색상 × 사이즈가 0 · 드문 짝(메뉴에는 둘 다 있음)을 고른다
 * ③ 브랜드는 앱과 같은 앞부분 일치로 센다 — 'Arbellu' 는 'Arbellu Co' 도 포함(정확 비교면 0 으로 잘못 세 D0 이 된다)
 * ④ 가격 0 띠는 범위 안의 빈 띠 · 시간 초과는 ⏱ ⑤ 작은 카테고리는 고르지 않는다 ⑥ 백업 시간대는 DB 에 닿기 전에 거절.
 * [JA] 偽 kubectl が SQL を受け取り決まった集計 · 件数を返す。読み取り専用 · 上限 · 同じ SKU の組 · ブランドの前方一致 · 価格の空き帯 ·
 * タイムアウト · 小さいカテゴリー除外 · バックアップ時間帯の拒否を見る。
 */
@DisplayName("ops/tools/limit-set.py — 검색 한계 조합 목록 (docs/111 §2-7)")
class LimitSetScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean python() {
        try {
            return new ProcessBuilder("python3", "--version").start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** 집계(A) — 카테고리 1(2만)만 고를 만큼 크다, 2 는 작다. */
    // [JA] 集計(A) — カテゴリー 1(2 万)だけを選べるほど大きい、2 は小さい。
    private static final String AGG = String.join("\n",
            "@@ categories", "1\t20000", "2\t500",
            "@@ keys",
            "1\tc:#aaa\t5000", "1\tc:#bbb\t3", "1\ts:m\t8000", "1\ts:xl\t100",
            "1\tcs:#aaa|m\t4000", "1\tcs:#bbb|m\t3", "1\tcs:#aaa|xl\t7",
            "1\td:gender=men\t6000",
            "2\tc:#bbb\t90000",
            "@@ brands", "1\tArbellu\t50", "1\tArbellu Co\t70", "1\tZeta\t900",
            "@@ brand-details", "1\tArbellu Co\td:gender=men\t5", "1\tZeta\td:gender=men\t400",
            "@@ prices", "1\t10\t500", "1\t13\t2", "1\t20\t300",
            "@@ names", "cotton shirt blue", "cotton shirt red", "linen table",
            "@@ end", "");

    /** 가짜 kubectl — 보낸 SQL 을 sent-<표지>.sql 로 남기고 표지마다 답한다. 가격 첫 질의(p0)는 시간 초과(값 없음). */
    // [JA] 偽の kubectl — 送った SQL を sent-<標識>.sql に残し、標識ごとに答える。価格の最初のクエリ(p0)はタイムアウト(値なし)。
    private static final String FAKE = String.join("\n",
            "#!/usr/bin/env python3",
            "import os, re, sys",
            "sql = sys.stdin.read()",
            "marker = re.search(r'-- limit-set:(\\w)', sql).group(1)",
            "d = os.environ['FAKE_DIR']",
            "open(os.path.join(d, 'sent-' + marker + '.sql'), 'w').write(sql)",
            "if marker == 'A':",
            "    sys.stdout.write(open(os.path.join(d, 'agg.out')).read())",
            "    sys.exit(0)",
            "counts = {'cotton': 1001, 'shirt': 1001, 'linen': 3, 'table': 3, 'cotton shirt': 2}",
            "lines = sql.splitlines()",
            "for i, line in enumerate(lines):",
            "    m = re.match(r\"\\\\echo '@@ (\\w+)'\", line)",
            "    if not m:",
            "        continue",
            "    tag = m.group(1)",
            "    print('@@ ' + tag)",
            "    if marker == 'C':",
            "        print('1:40')",
            "    elif tag == 'p0':",
            "        print('ERROR:  canceling statement due to statement timeout', file=sys.stderr)",
            "    elif tag.startswith('p'):",
            "        print(2)",
            "    else:",
            "        t = re.search(r\"search_key\\('([^']*)'\\)\", lines[i + 1]).group(1)",
            "        print(counts.get(t, 0))",
            "");

    private record Run(int code, String out) {
    }

    private Run run(Map<String, String> env) throws Exception {
        Files.writeString(tmp.resolve("agg.out"), AGG, StandardCharsets.UTF_8);
        Path fake = Files.writeString(tmp.resolve("kubectl"), FAKE, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwxr-xr-x"));
        ProcessBuilder pb = new ProcessBuilder("python3", "-I", repoRoot().resolve("ops/tools/limit-set.py").toString())
                .redirectErrorStream(true);
        pb.environment().putAll(Map.of("KUBECTL", fake.toString(), "FAKE_DIR", tmp.toString(),
                "OUT_DIR", tmp.resolve("out").toString(), "MIN_CATEGORY", "10000", "UTC_HHMM", "1200"));
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private List<String> rows() throws IOException {
        return Files.readAllLines(tmp.resolve("out/limit-set.tsv"), StandardCharsets.UTF_8);
    }

    private String row(String cls) throws IOException {
        return rows().stream().filter(r -> r.split("\t")[1].equals(cls)).findFirst().orElse(null);
    }

    @Test
    @DisplayName("읽기 전용 세션 · 질의마다 상한, 짝 · 브랜드 앞부분 · 가격 빈 띠 · 시간 초과 · 작은 카테고리 제외")
    void picksLimitCombinations() throws Exception {
        assumeTrue(python(), "python3 없음");
        Run r = run(Map.of("AGG_TIMEOUT_MS", "600000", "QUERY_TIMEOUT_MS", "20000"));
        assertThat(r.code()).as(r.out()).isZero();

        for (String m : List.of("A", "B", "C")) {
            String sql = Files.readString(tmp.resolve("sent-" + m + ".sql"));
            assertThat(sql).as(m).contains("set default_transaction_read_only = on;");
        }
        assertThat(Files.readString(tmp.resolve("sent-A.sql"))).contains("set statement_timeout = 600000;");
        assertThat(Files.readString(tmp.resolve("sent-B.sql"))).contains("set statement_timeout = 20000;")
                .contains("limit 1001");

        assertThat(rows().get(0)).isEqualTo("id\tclass\tcategory\texpect\tsame\tquery\twhy");
        // 같은 SKU 짝 — 메뉴에 둘 다 있는데 0 · 드문 겹침 7
        // [JA] 同じ SKU の組 — メニューに両方あるのに 0 · 珍しい重なり 7
        assertThat(row("K0")).contains("\t1\t0\tyes\tcategory=1&color=%5E%23bbb&size=%5Exl\t");
        assertThat(row("K1")).contains("\t1\t7\tyes\tcategory=1&color=%5E%23aaa&size=%5Exl\t");
        // 이 카테고리에 3개뿐 · 다른 곳에 9만 — 작은 카테고리 2 는 행이 없다
        // [JA] このカテゴリーに 3 個だけ · 他所に 9 万 — 小さいカテゴリー 2 は行がない
        assertThat(row("R1")).contains("\t1\t3\tyes\tcategory=1&color=%5E%23bbb\t");
        assertThat(rows()).noneMatch(x -> x.split("\t")[2].equals("2"));
        // 브랜드는 앞부분 일치 — Arbellu 는 Arbellu Co 의 Men 5 를 포함하므로 0 이 아니다
        // [JA] ブランドは前方一致 — Arbellu は Arbellu Co の Men 5 を含むので 0 ではない
        assertThat(row("D0")).isNull();
        assertThat(row("D1")).contains("\t5\tyes\tcategory=1&brand=%5EArbellu&gender=%5Emen\t");
        // 가격: 범위 10 ~ 20 안의 빈 띠(붐비는 10 에 가장 가까운 11) — 그 건수 세기는 시간 초과 → ⏱
        // [JA] 価格: 範囲 10 ~ 20 内の空き帯(混んでいる 10 に最も近い 11) — その件数カウントはタイムアウト → ⏱
        assertThat(row("P0")).contains("\t⏱\tyes\tcategory=1&lowPrice=11&highPrice=11.99\t");
        assertThat(row("P1")).contains("\t2\tyes\tcategory=1&lowPrice=13&highPrice=13.99\t");
        // 이름 — 드문 말 · 흔한 말 · 뒤집어 0건, 결과 비교 대상 아님(same=no)
        // [JA] 名前 — 珍しい語 · ありふれた語 · 反転 0 件、結果比較の対象外(same=no)
        assertThat(row("N1")).contains("\tno\t");
        assertThat(row("NC")).contains("\t1001\tno\tsearch=cotton\t");
        assertThat(row("N0")).contains("\t0\tno\tsearch=shirt+cotton\t");
        assertThat(r.out()).contains("limit-set.tsv");
    }

    @Test
    @DisplayName("백업 · 정리 시간대는 DB 에 닿기 전에 거절")
    void refusesBackupWindow() throws Exception {
        assumeTrue(python(), "python3 없음");
        Run r = run(Map.of("UTC_HHMM", "0300"));
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("バックアップ");
        assertThat(tmp.resolve("sent-A.sql")).doesNotExist();
    }
}
