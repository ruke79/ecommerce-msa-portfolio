package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 검색 한계 조합 재기 · 비교(ops/tools/limit-run.py) — docs/111 §2-7.
 *
 * <p>JDK 의 작은 HTTP 서버가 검색 API 를 흉내 낸다. 지키는 것: ① 줄마다 db · cache(같은 쪽 크기) · db2(쪽 크기 + 1) 세 번, 모든 요청에
 * probe · JSON 요청 ② 503 · Retry-After · 엔진 머리를 남긴다 ③ 정답 건수와 받은 건수가 어긋나면 요약의 '건수틀림' 에 센다
 * ④ compare 는 필터 줄의 첫 쪽 id 가 순서까지 다르면 '다름' · 종료 코드 1, 이름 줄은 겹침만 ⑤ 백업 시간대는 요청 전에 거절.
 * [JA] 小さな HTTP サーバーが検索 API を真似る。三回の呼び出し · 503 の記録 · 件数の食い違い · 比較の判定 · バックアップ時間帯の拒否を見る。
 */
@DisplayName("ops/tools/limit-run.py — 검색 한계 조합 재기 · 두 엔진 비교 (docs/111 §2-7)")
class LimitRunScriptTest {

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

    private static final String SET = String.join("\n",
            "id\tclass\tcategory\texpect\tsame\tquery\twhy",
            "L001\tK1\t1\t3\tyes\tcategory=1&color=%5E%23aaa&size=%5Exl\t짝 3",
            "L002\tK0\t1\t0\tyes\tcategory=1&color=%5E%23bbb&size=%5Exl\t짝 0",
            "L003\tNC\t\t1001\tno\tsearch=cotton\t흔한 이름",
            "L004\tP0\t1\t0\tyes\tcategory=1&lowPrice=301&highPrice=301.99\t가격 띠 0",
            "");

    private record Run(int code, String out) {
    }

    private Run py(Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", "-I", repoRoot().resolve("ops/tools/limit-run.py").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(Map.of("SET", tmp.resolve("set.tsv").toString(), "GAP_MS", "1", "UTC_HHMM", "1200"));
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** K1 은 2개만 돌려준다(정답 3 — 건수틀림), K0 은 503, 이름은 3개. engine 이 다르면 K1 의 순서를 바꾼다. */
    // [JA] K1 は 2件だけ返す(正解 3 — 件数違い)、K0 は 503、名前は 3件。engine が違えば K1 の順序を変える。
    private HttpServer server(String engine, List<String> seen) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/catalog-service/api/search", ex -> {
            String q = ex.getRequestURI().getRawQuery();
            seen.add(q + " accept=" + ex.getRequestHeaders().getFirst("Accept"));
            String body;
            int code = 200;
            ex.getResponseHeaders().add("X-Search-Engine", engine);
            if (q.contains("lowPrice")) {
                body = "{\"product\":{\"content\":[]},\"totalProducts\":0,\"searchTimedOut\":true,\"timeoutReason\":\"too_slow\"}";
            } else if (q.contains("%23bbb")) {
                code = 503;
                ex.getResponseHeaders().add("Retry-After", "2");
                body = "{}";
            } else if (q.contains("%23aaa")) {
                body = engine.equals("es") ? "{\"product\":{\"content\":[{\"id\":\"9\"},{\"id\":\"8\"}]},\"totalProducts\":2}"
                        : "{\"product\":{\"content\":[{\"id\":\"8\"},{\"id\":\"9\"}]},\"totalProducts\":2}";
            } else {
                body = "{\"product\":{\"content\":[{\"id\":\"1\"},{\"id\":\"2\"},{\"id\":\"3\"}]},\"totalProducts\":4}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        return s;
    }

    @Test
    @DisplayName("줄마다 세 번 · probe · 503 · 건수틀림 · 두 엔진의 첫 쪽 순서 비교")
    void runsAndCompares() throws Exception {
        assumeTrue(python(), "python3 없음");
        Files.writeString(tmp.resolve("set.tsv"), SET, StandardCharsets.UTF_8);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        HttpServer pg = server("postgres", seen);
        HttpServer es = server("es", new ArrayList<>());
        try {
            String base = "http://127.0.0.1:";
            Run a = py(Map.of("BASE", base + pg.getAddress().getPort(), "OUT", tmp.resolve("pg.jsonl").toString()), "run");
            assertThat(a.code()).as(a.out()).isZero();
            Run b = py(Map.of("BASE", base + es.getAddress().getPort(), "OUT", tmp.resolve("es.jsonl").toString()), "run");
            assertThat(b.code()).as(b.out()).isZero();

            assertThat(seen).hasSize(12);
            assertThat(seen).allMatch(s -> s.contains("probe=limit-run") && s.endsWith("accept=application/json"));
            assertThat(seen.get(0)).contains("pageSize=20");
            assertThat(seen.get(1)).contains("pageSize=20");
            assertThat(seen.get(2)).contains("pageSize=21");

            List<String> lines = Files.readAllLines(tmp.resolve("pg.jsonl"));
            assertThat(lines).hasSize(12);
            assertThat(lines.get(3)).contains("\"id\": \"L002\"").contains("\"code\": 503").contains("\"retry_after\": \"2\"")
                    .contains("\"engine\": \"postgres\"");
            // 요약 — K1 은 정답 3 인데 2개(건수틀림 1, 세 회차 모두), K0 은 503 세 번
            // [JA] 要約 — K1 は正解 3 なのに 2件(件数違い 1、三回とも)、K0 は 503 が三回
            assertThat(a.out()).containsPattern("K1\\s+db\\s+1\\s+1\\s+0\\s+0\\s+0\\s+\\d+\\s+\\d+\\s+\\d+\\s+1");
            assertThat(a.out()).containsPattern("K0\\s+db\\s+1\\s+0\\s+0\\s+1\\s+0");
            // 상한을 넘은 '찾지 못함' 200 — 200 칸이 아니라 못찾음 칸, 건수틀림에도 세지 않는다
            // [JA] 上限を超えた『見つからない』200 — 200 欄ではなく未発見欄、件数違いにも数えない
            assertThat(a.out()).containsPattern("P0\\s+db\\s+1\\s+0\\s+1\\s+0\\s+0\\s+\\d+\\s+\\d+\\s+\\d+\\s+0");
            assertThat(Files.readAllLines(tmp.resolve("pg.jsonl")).get(9)).contains("\"timed_out\": \"too_slow\"");

            Run c = py(Map.of(), "compare", tmp.resolve("pg.jsonl").toString(), tmp.resolve("es.jsonl").toString());
            assertThat(c.code()).as(c.out()).isEqualTo(1);
            assertThat(c.out()).contains("L001").contains("違う").contains("比較不可(200 でない)")
                    .contains("名前: 件数 A 3 · B 3 · 重なり 3").contains("同じ 0 · 違う 1")
                    .contains("比較不可(見つからず — A はい · B はい)");

            Run same = py(Map.of(), "compare", tmp.resolve("pg.jsonl").toString(), tmp.resolve("pg.jsonl").toString());
            assertThat(same.code()).as(same.out()).isZero();
            assertThat(same.out()).contains("同じ 1 · 違う 0");
        } finally {
            pg.stop(0);
            es.stop(0);
        }
    }

    @Test
    @DisplayName("🔴 CONCURRENCY=2 — 엔진 요청이 실제로 둘씩 겹친다(기본 1 은 하나씩) · ONLY 로 갈래 고르기 · 줄마다 start · end · 요약의 '겹침'")
    void concurrencyOverlapsRequests() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Files.writeString(tmp.resolve("set.tsv"), SET);
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));   // 기본 실행기는 하나씩 — 겹침을 못 본다 [JA] 既定の実行器は一つずつ — 重なりが見えない
        s.createContext("/catalog-service/api/search", ex -> {
            seen.add(ex.getRequestURI().getRawQuery() + " synthetic=" + ex.getRequestHeaders().getFirst("X-Synthetic"));
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            byte[] b = "{\"product\":{\"content\":[]},\"totalProducts\":0}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            Run one = py(Map.of("BASE", base, "OUT", tmp.resolve("c1.jsonl").toString()), "run");
            assertThat(one.code()).as(one.out()).isZero();
            assertThat(peak.get()).as("기본은 하나씩").isEqualTo(1);
            assertThat(one.out()).doesNotContain("重なったもの");

            peak.set(0);
            seen.clear();
            Run two = py(Map.of("BASE", base, "OUT", tmp.resolve("c2.jsonl").toString(), "CONCURRENCY", "2", "ONLY", "K1,K0"), "run");
            assertThat(two.code()).as(two.out()).isZero();
            assertThat(peak.get()).as("두 줄기가 실제로 겹친다").isEqualTo(2);
            assertThat(seen).as("ONLY 갈래만 · 줄 둘 × 세 번").hasSize(6).allMatch(q -> q.contains("%23aaa") || q.contains("%23bbb"))
                    .allMatch(q -> q.endsWith("synthetic=limit-run"));
            assertThat(two.out()).contains("同時 2").containsPattern("db · db2 の回 4 のうち他の db · db2 と重なったもの [1-4]");
            List<String> lines = Files.readAllLines(tmp.resolve("c2.jsonl"));
            assertThat(lines).hasSize(6).allMatch(l -> l.contains("\"conc\": 2") && l.contains("\"start\": ") && l.contains("\"end\": "));

            Run none = py(Map.of("BASE", base, "OUT", tmp.resolve("c3.jsonl").toString(), "ONLY", "ZZ"), "run");
            assertThat(none.code()).isNotZero();
            assertThat(none.out()).contains("ONLY=ZZ に合う行がない");
        } finally {
            s.stop(0);
        }
    }

    @Test
    @DisplayName("백업 · 정리 시간대는 요청 전에 거절")
    void refusesBackupWindow() throws Exception {
        assumeTrue(python(), "python3 없음");
        Files.writeString(tmp.resolve("set.tsv"), SET, StandardCharsets.UTF_8);
        Run r = py(Map.of("UTC_HHMM", "0400", "BASE", "http://127.0.0.1:9", "OUT", tmp.resolve("x.jsonl").toString()), "run");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("バックアップ");
        assertThat(tmp.resolve("x.jsonl")).doesNotExist();
    }

    @Test
    @DisplayName("EXTRA — 고정 목록 뒤에 두 글자 줄을 덧붙여 잰다(정답 모름 — 건수틀림에서 빠짐) · id 가 겹치면 요청 전에 거절")
    void extraRowsAppendAfterTheFixedSet() throws Exception {
        assumeTrue(python(), "python3 없음");
        Files.writeString(tmp.resolve("set.tsv"), SET, StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("extra.tsv"), String.join("\n",
                "id\tclass\tcategory\texpect\tsame\tquery\twhy",
                "B001\tBK\t\t\tno\tsearch=%EA%B0%80%EB%B0%A9\t두 글자", ""), StandardCharsets.UTF_8);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        HttpServer pg = server("postgres", seen);
        try {
            String base = "http://127.0.0.1:" + pg.getAddress().getPort();
            Run r = py(Map.of("BASE", base, "OUT", tmp.resolve("v2b.jsonl").toString(), "EXTRA", tmp.resolve("extra.tsv").toString()), "run");
            assertThat(r.code()).as(r.out()).isZero();
            assertThat(seen).hasSize(15);
            assertThat(seen.get(12)).startsWith("search=%EA%B0%80%EB%B0%A9&");
            assertThat(r.out()).contains("5行 × 三回").containsPattern("BK\\s+db\\s+1\\s+1\\s+0\\s+0\\s+0\\s+\\d+\\s+\\d+\\s+\\d+\\s+0");

            Files.writeString(tmp.resolve("dup.tsv"), String.join("\n",
                    "id\tclass\tcategory\texpect\tsame\tquery\twhy", "L001\tBK\t\t\tno\tsearch=x\t겹침", ""), StandardCharsets.UTF_8);
            seen.clear();
            Run dup = py(Map.of("BASE", base, "OUT", tmp.resolve("dup.jsonl").toString(), "EXTRA", tmp.resolve("dup.tsv").toString()), "run");
            assertThat(dup.code()).isNotZero();
            assertThat(dup.out()).contains("id が重なる").contains("L001");
            assertThat(seen).as("요청 전에 거절").isEmpty();
        } finally {
            pg.stop(0);
        }
    }

    @Test
    @DisplayName("v2b 두 글자 목록 — 머리줄 · id 겹침 없음 · 모두 search= 두 글자 · 정답 비움 · 사전 낱말 줄은 catalog-i18n.tsv 에 있다")
    void bigramSetIsTwoCharacterNameSearches() throws Exception {
        List<String> lines = Files.readAllLines(repoRoot().resolve("ops/tools/limit-set-bigram.tsv"), StandardCharsets.UTF_8);
        assertThat(lines.get(0)).isEqualTo("id\tclass\tcategory\texpect\tsame\tquery\twhy");
        String dict = Files.readString(repoRoot().resolve("ops/tools/catalog-i18n.tsv"), StandardCharsets.UTF_8);
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] c = line.split("\t", -1);
            assertThat(ids.add(c[0])).as("id 겹침 " + c[0]).isTrue();
            assertThat(c[0]).startsWith("B").as("limit-set.tsv 의 L 줄과 겹치지 않게");
            assertThat(c[3]).as("정답 건수를 모른다 — 비워 건수틀림에서 뺀다").isEmpty();
            assertThat(c[5]).startsWith("search=");
            String word = java.net.URLDecoder.decode(c[5].substring("search=".length()), StandardCharsets.UTF_8);
            assertThat(word.codePointCount(0, word.length())).as(line).isEqualTo(2);
            if (c[6].contains("사전 낱말")) {
                assertThat(dict).as(word + " 는 상품 이름 사전에 있어야 한다").contains("\t" + word);
            }
        }
        assertThat(ids).hasSizeGreaterThanOrEqualTo(10);
    }
}
