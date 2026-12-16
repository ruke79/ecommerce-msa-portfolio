package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/77-bulk-reviews.sh · generate-demo-reviews.py(docs/122) — 운영 load 거절, 데모 상품 범위에만, 끊긴 적재는 이어서, 스탠바이가 밀리면
 * 멈춘다. 가짜 kubectl 이 받은 SQL 의 첫 줄과 DB 를 남긴다. 실제 스키마 · 별점 되돌리기는 user-service 의 DemoReviewGeneratorIntegrationTest.
 *
 * <p>[JA] 本番の load は拒否、デモ商品の範囲だけ、途切れた投入は続きから、スタンバイが遅れたら止まる。偽の kubectl が受けた SQL の先頭行と DB を残す。
 */
@DisplayName("ops/77 — 리뷰 대량 시드(docs/122)")
class BulkReviewsScriptTest {

    private static final long REVIEWER_LO = 6_000_000_000L;

    @TempDir
    Path tmp;

    @BeforeEach
    void needsBashAndPython() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                && Files.isExecutable(Path.of("/bin/bash")) && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
    }

    private static Path repoRoot() {
        Path p = Paths.get("").toAbsolutePath();
        return Files.exists(p.resolve("ops")) ? p : p.getParent();
    }

    private record Run(int code, String out) {}

    private static Run exec(ProcessBuilder pb) throws Exception {
        Process p = pb.redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** 리뷰 3,000 · 묶음 500 · 상한 1,010 — 사다리(0 · 10 · 100 · 1,000 · 1,010)의 합 2,120 보다 많게. */
    // [JA] レビュー 3,000 · 束 500 · 上限 1,010 — はしごの合計 2,120 より多く。
    private Run run(Map<String, String> env, String... args) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        executable(bin.resolve("kubectl"), """
                #!/bin/bash
                echo "kubectl $*" >> "$FAKE/kubectl.log"
                db=""; prev=""
                for a in "$@"; do [ "$prev" = "-d" ] && db="$a"; prev="$a"; done
                case "$*" in
                  *"get configmap ecommerce-config"*) printf '%s' "${FAKE_URL-https://shop.lab}" ;;
                  *"config current-context"*) echo lab ;;
                  *"FROM product.product WHERE"*) printf '%s' "${FAKE_PRODUCTS:-10000}" ;;
                  *"pg_get_serial_sequence"*) printf 'product.product_product_id_seq' ;;
                  *"SELECT last_value"*) printf '%s' "${FAKE_SEQ:-1010000}" ;;
                  *"pg_stat_replication"*) printf '%s' "${FAKE_LAG:-0}" ;;
                  *"FROM users.users WHERE"*) printf '%s' "${FAKE_REVIEWERS:-1500}" ;;
                  *"SELECT count(*) FROM users.review WHERE review_id"*)
                    if [ -f "$FAKE/loaded" ]; then printf 3000; else printf '%s' "${FAKE_HAVE:-0}"; fi ;;
                  *"COPY (SELECT product_id, avg"*) [ "${FAKE_EXPORT:-ok}" = ok ] && echo "1000007,4.2" ;;
                  *"psql"*" -c "*) ;;
                  *"psql"*) IFS= read -r first; echo "$db | $first" >> "$FAKE/sql.log"; cat > "$FAKE/last-$db.sql"
                    case "$first" in *"束 5 "*) touch "$FAKE/loaded" ;; esac ;;
                esac
                """);
        executable(bin.resolve("cache-tool"), "#!/bin/bash\necho \"APPLY=$APPLY $*\" >> \"$FAKE/cache.log\"\n");
        List<String> cmd = new ArrayList<>(List.of("bash", repoRoot().resolve("ops/77-bulk-reviews.sh").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(Files.writeString(tmp.resolve("stdin"), "").toFile()));
        Map<String, String> e = pb.environment();
        e.put("PATH", bin + ":" + System.getenv("PATH"));
        e.putAll(Map.of("FAKE", tmp.toString(), "YES", "1", "FORCE", "1", "CACHE_TOOL", bin.resolve("cache-tool").toString(),
                "REVIEWS", "3000", "PRODUCTS", "10000", "PER_PRODUCT_CAP", "1010", "REVIEWERS", "1500", "CHUNK", "500"));
        e.putAll(env);
        return exec(pb);
    }

    private static void executable(Path f, String body) throws Exception {
        Files.writeString(f, body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private String log(String name) throws Exception {
        Path f = tmp.resolve(name);
        return Files.exists(f) ? Files.readString(f) : "";
    }

    @Test
    @DisplayName("🔴 운영에서 load 는 ALLOW_PROD=1 이어도 거절(R4 수정 전) · purge 와 ratings 는 ALLOW_PROD=1 로만 · 알 수 없는 클러스터도 거절")
    void refusesProduction() throws Exception {
        Map<String, String> prod = Map.of("FAKE_URL", "https://www.ysyproject.com");
        Run load = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "ALLOW_PROD", "1"), "load");
        assertThat(load.code()).isNotZero();
        assertThat(load.out()).contains("本番クラスタだ").contains("R4");
        for (String cmd : List.of("purge", "ratings")) {
            Run r = run(prod, cmd);
            assertThat(r.code()).as(cmd).isNotZero();
            assertThat(r.out()).contains("ALLOW_PROD=1");
        }
        Run unknown = run(Map.of("FAKE_URL", ""), "load");
        assertThat(unknown.code()).isNotZero();
        assertThat(unknown.out()).contains("APP_PUBLIC_URL が空だ");
        assertThat(log("sql.log")).as("SQL 을 한 줄도 보내지 않았다").isEmpty();
    }

    @Test
    @DisplayName("🔴 데모 상품 범위가 아니면 아무것도 넣지 않는다 — 범위가 비었거나(개수) 시퀀스가 범위 안이면(진짜 상품이 생길 수 있다), FORCE 로도")
    void onlyDemoProducts() throws Exception {
        Run few = run(Map.of("FAKE_PRODUCTS", "9999"), "load");
        assertThat(few.code()).isNotZero();
        assertThat(few.out()).contains("9999 個").contains("ops/44");
        Run inside = run(Map.of("FAKE_SEQ", "1009999"), "load");
        assertThat(inside.code()).isNotZero();
        assertThat(inside.out()).contains("シーケンス(1009999)").contains("偽のレビューは入れない");
        assertThat(log("sql.log")).isEmpty();
    }

    @Test
    @DisplayName("🔴 끊긴 적재는 다 들어간 묶음 다음부터 — 1,000개면 묶음 2 ~ 5 만, 그 뒤 별점(catalog DB)과 별점이 든 캐시 넷")
    void resumesThenSyncsRatings() throws Exception {
        Run r = run(Map.of("FAKE_HAVE", "1000"), "load");
        assertThat(r.code()).as(r.out()).isZero();
        String sql = log("sql.log");
        assertThat(sql).contains("userdb | -- generate-demo-reviews: 投稿者 1500 名")
                .doesNotContain("束 0 ").doesNotContain("束 1 ").contains("束 2 ").contains("束 5 ");
        assertThat(sql.lines().filter(l -> l.startsWith("productdb | ")).toList())
                .containsExactly("productdb | -- generate-demo-reviews: 評価を合わせる");
        assertThat(log("last-productdb.sql")).contains("1000007,4.2\n\\.\n").contains("COMMIT;");
        assertThat(log("cache.log").lines().toList()).containsExactly("APPLY=1 flush products", "APPLY=1 flush product",
                "APPLY=1 flush products_by_category", "APPLY=1 flush search_cache");

        Run odd = run(Map.of("FAKE_HAVE", "700"), "status");
        assertThat(odd.code()).as(odd.out()).isZero();
        Files.delete(tmp.resolve("loaded"));
        Run mismatch = run(Map.of("FAKE_HAVE", "700"), "load");
        assertThat(mismatch.code()).isNotZero();
        assertThat(mismatch.out()).contains("割り切れない");
    }

    @Test
    @DisplayName("스탠바이 재생이 밀리면 기다리고, 기다려도 그대로면 멈춘다 — 리뷰 묶음은 하나도 넣지 않았다")
    void stopsWhenStandbyLags() throws Exception {
        Run r = run(Map.of("FAKE_LAG", "400", "LAG_WAIT_S", "1", "LAG_POLL_S", "1"), "load");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("400 秒遅れ").contains("止まる");
        assertThat(log("sql.log")).doesNotContain("束");
    }

    @Test
    @DisplayName("평균 읽기가 비면 별점을 건드리지 않는다 · purge 는 리뷰 → 별점 순 · 숫자가 아닌 값은 거절")
    void ratingsAndPurgeOrder() throws Exception {
        Run empty = run(Map.of("FAKE_EXPORT", "none"), "ratings");
        assertThat(empty.code()).isNotZero();
        assertThat(log("sql.log")).isEmpty();

        Run purge = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "ALLOW_PROD", "1"), "purge");
        assertThat(purge.code()).as(purge.out()).isZero();
        List<String> order = log("sql.log").lines().filter(l -> l.contains("generate-demo-reviews")).toList();
        assertThat(order).hasSize(2);
        assertThat(order.get(0)).startsWith("userdb | -- generate-demo-reviews: 削除");
        assertThat(order.get(1)).startsWith("productdb | -- generate-demo-reviews: 評価を戻す");

        Run bad = run(Map.of("REVIEWS", "10; rm -rf /"), "estimate");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("REVIEWS は 0 以上の整数");
    }

    // ── 생성기 ────────────────────────────────────────────────────────────

    private static Run gen(String... more) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", "-I", repoRoot().resolve("ops/tools/generate-demo-reviews.py").toString(),
                "--products", "10000", "--cap", "1010", "--reviewers", "1500"));
        cmd.addAll(List.of(more));
        return exec(new ProcessBuilder(cmd));
    }

    private static List<String[]> rows(String sql, String stage) {
        int from = sql.indexOf('\n', sql.indexOf("COPY " + stage + " ")) + 1;
        String body = sql.substring(from, sql.indexOf("\\.\n", from));
        return body.lines().map(l -> l.split(",")).toList();   // 문장 틀에 쉼표가 없다
        // [JA] 文のひな形にカンマはない
    }

    @Test
    @DisplayName("🔴 합이 정확하고 · 사다리가 정확하고 · 상한을 지키고 · 한 상품에 같은 작성자가 없고(V18) · 자기 리뷰에 좋아요가 없다 — 묶음 경계를 넘어서도")
    void generatedRowsKeepTheRules() throws Exception {
        Map<Long, Integer> perProduct = new HashMap<>();
        Set<String> pairs = new HashSet<>();
        Map<String, String> author = new HashMap<>();
        int likes = 0;
        for (int i = 0; i < 12; i++) {
            Run r = gen("--reviews", "8000", "--chunk", "700", "--chunk-index", String.valueOf(i));
            assertThat(r.code()).as(r.out()).isZero();
            for (String[] v : rows(r.out(), "demo_review_stage")) {
                assertThat(v).hasSize(13);
                long product = Long.parseLong(v[3]);
                assertThat(product).isBetween(1_000_001L, 1_010_000L);
                assertThat(Long.parseLong(v[2])).isBetween(REVIEWER_LO, REVIEWER_LO + 1499);
                assertThat(Integer.parseInt(v[4])).isBetween(1, 5);
                assertThat(v[5].length()).isBetween(20, 302);
                perProduct.merge(product, 1, Integer::sum);
                assertThat(pairs.add(v[2] + "/" + product)).as("작성자 · 상품 한 쌍에 리뷰 하나").isTrue();
                assertThat(author.put(v[0], v[2])).as("리뷰 id 유일").isNull();
            }
            for (String[] v : rows(r.out(), "demo_like_stage")) {
                assertThat(author.get(v[1])).as("같은 묶음의 리뷰 · 자기 리뷰가 아니다").isNotNull().isNotEqualTo(v[2]);
                likes++;
            }
        }
        assertThat(author).hasSize(8000);
        assertThat(likes).as("평균 0.5").isBetween(3600, 4400);
        assertThat(perProduct.values()).allMatch(n -> n <= 1010);
        List<String> ladder = gen("--reviews", "8000", "--ladder").out().lines().toList();
        assertThat(ladder.stream().map(l -> l.split(" ")[1])).containsExactly("0", "10", "100", "1000", "1010");
        for (String l : ladder) {
            String[] v = l.split(" ");
            assertThat(perProduct.getOrDefault(Long.parseLong(v[0]), 0)).as(l).isEqualTo(Integer.parseInt(v[1]));
        }
    }

    @Test
    @DisplayName("상한에 묶인 몫은 나머지 순위에 인기순(1/순위)대로 다시 나눈다 — 고르게 퍼뜨리면 쏠림이 사라진다")
    void overflowKeepsTheSkew() throws Exception {
        Run r = exec(new ProcessBuilder("python3", "-I", "-c", """
                import runpy, sys
                c = runpy.run_path(sys.argv[1])['allocate'](100_000, 1000, 1500, 1.0)
                print(sum(c), max(c), c == sorted(c, reverse=True), round(c[199] / c[799]))
                """, repoRoot().resolve("ops/tools/generate-demo-reviews.py").toString()));
        assertThat(r.out().strip()).isEqualTo("100000 1500 True 4");
    }

    @Test
    @DisplayName("작성자보다 큰 상한 · 담을 수 없는 수는 거절한다")
    void rejectsImpossiblePlans() throws Exception {
        Run cap = gen("--reviews", "8000", "--cap", "1501", "--estimate");
        assertThat(cap.code()).isNotZero();
        assertThat(cap.out()).contains("V18");
        Run full = gen("--reviews", "9000000", "--share", "0.1", "--estimate");
        assertThat(full.code()).isNotZero();
        assertThat(full.out()).contains("収まらない");
    }

    @Test
    @DisplayName("🔴 인기 순위 → 상품 id 가 k6 의 PRODUCT_PICK=zipf 와 같다 — 어긋나면 k6 가 리뷰 없는 상품만 읽는다")
    void sameHotProductsAsK6() throws Exception {
        Path node = Path.of("/usr/local/bin/node");
        assumeTrue(Files.isExecutable(node) || Files.isExecutable(Path.of("/usr/bin/node")), "node 가 없다");
        for (int products : new int[] { 10_000, 2_000_000 }) {
            Path js = tmp.resolve("rank.mjs");
            Files.writeString(js, "import { productPicker } from '" + repoRoot().resolve("ops/k6/product-pick.js").toUri() + "';\n"
                    + "const p = productPicker({ products: " + products + ", offset: 1000000, mode: 'zipf' });\n"
                    + "console.log([0, 1, 2, 999, " + (products - 1) + "].map(p.rankToId).join(' '));\n");
            Run k6 = exec(new ProcessBuilder("node", js.toString()));
            assertThat(k6.code()).as(k6.out()).isZero();
            Run py = exec(new ProcessBuilder("python3", "-I", "-c", """
                    import runpy, sys
                    m = runpy.run_path(sys.argv[1])
                    n = int(sys.argv[2])
                    class A: products = n; product_offset = 1000000; cap = 5000; share = 0.3; reviews = 100000; zipf = 1.0
                    plan = m['Plan'](A)
                    print(*[plan.pid(r) for r in (0, 1, 2, 999, n - 1)])
                    """, repoRoot().resolve("ops/tools/generate-demo-reviews.py").toString(), String.valueOf(products)));
            assertThat(py.code()).as(py.out()).isZero();
            assertThat(py.out().lines().reduce((a, b) -> b)).isEqualTo(k6.out().lines().reduce((a, b) -> b));
        }
    }
}
