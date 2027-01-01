package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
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
 * 검색 골든 셋 평가(ops/tools/search-eval.py · ops/search-eval/golden.jsonl) — docs/103 §3 단계 0.
 *
 * <p>지키는 것: ① 저장소의 골든 셋이 모양 · 낱말(catalog-i18n.tsv) 검사를 통과하고 세 언어 · 모든 종류를 덮는다 ② 잘못된 질의(모르는 낱말 ·
 * 겹친 id · 정답 조건이 있는 0건 질의)는 거절 ③ run 은 질의마다 probe · JSON 으로 부르고 카드에 등급(3 · 2 · 1 · 0)을 매기며, 0건이 정답인
 * 질의에 무엇이든 내면 false_hit ④ STRUCTURED=1 은 검색어 대신 조건을 필터로 ⑤ compare 는 두 회차의 정답을 모아 recall@50 ⑥ 백업 시간대 거절.
 * JDK 의 작은 HTTP 서버가 검색 API 를 흉내 낸다.
 * [JA] ゴールデンセットの検査 · 等級付け · 0 件が正解の質問の誤ヒット · 条件モード · 二回分をまとめた recall · バックアップ時間帯の拒否を見る。
 */
@DisplayName("ops/tools/search-eval.py — 검색 골든 셋 평가 (docs/103 §3 단계 0)")
class SearchEvalScriptTest {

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

    private record Run(int code, String out) {
    }

    private Run py(Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", "-I", repoRoot().resolve("ops/tools/search-eval.py").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(Map.of("GAP_MS", "1", "UTC_HHMM", "1200", "OUT", tmp.resolve("run.jsonl").toString()));
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private static String card(int id, String name, String color, int price, String size) {
        return "{\"id\":" + id + ",\"name\":\"" + name + "\",\"skus\":[{\"color\":{\"color\":\"" + color
                + "\"},\"sizes\":[{\"size\":\"" + size + "\",\"price\":" + price + "}]}]}";
    }

    /** 검색어에 'shoes' 가 있으면 등급이 다른 카드 넷, 'nothing' 이면 카드 하나(0건이 정답인 질의의 오답), 그 밖은 0건. */
    // [JA] 検索語に 'shoes' があれば等級の違うカード四つ、'nothing' ならカード一つ(0件が正解のクエリの誤答)、それ以外は 0件。
    private HttpServer server(List<String> seen) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/catalog-service/api/search", ex -> {
            String q = URLDecoder.decode(ex.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            seen.add(q + " accept=" + ex.getRequestHeaders().getFirst("Accept"));
            String content;
            if (q.toLowerCase().contains("shoes")) {
                content = String.join(",",
                        card(11, "Lumo Classic Hiking Boots H1", "#940800", 30, "260"),       // 0 — 종류가 다름
                        // [JA] 0 — 種類が違う
                        card(12, "Lumo Classic Running Shoes R1", "#0368ef", 30, "260"),     // 1 — 색 계열이 다름(파랑)
                        // [JA] 1 — 色系統が違う(青)
                        card(13, "Lumo Lightweight Running Shoes R2", "#940800", 39, "260"),  // 3 — must + soft
                        card(14, "Lumo Classic Running Shoes R3", "#c04f44", 40, "260"));     // 2 — must(#c04f44 = 빨강 계열)
                        // [JA] 2 — must(#c04f44 = 赤系統)
            } else if (q.contains("nothing")) {
                content = card(21, "Lumo Classic Tote Bag T1", "#1a1c08", 50, "");
            } else {
                content = "";
            }
            byte[] b = ("{\"product\":{\"content\":[" + content + "]},\"totalProducts\":0}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("X-Search-Engine", "postgres");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        return s;
    }

    private static final String SMALL = String.join("\n",
            "{\"id\":\"en-01\",\"lang\":\"en\",\"kind\":\"natural_filter\",\"q\":\"red running shoes under $40\","
                    + "\"must\":{\"noun\":[\"Running Shoes\"],\"color\":[\"Red\"],\"price_max\":40},\"soft\":{\"adj\":[\"Lightweight\"]}}",
            "{\"id\":\"en-02\",\"lang\":\"en\",\"kind\":\"zero_expected\",\"q\":\"nothing here\",\"expect_zero\":true}",
            "{\"id\":\"ko-01\",\"lang\":\"ko\",\"kind\":\"plain\",\"q\":\"등산화\",\"must\":{\"noun\":[\"Hiking Boots\"]}}",
            "");

    @Test
    @DisplayName("저장소의 골든 셋 — 검사 통과 · 세 언어 · 모든 종류 · 200개 이상, selftest(색 계열 포함) 통과")
    void repoGoldenSetIsValid() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Run v = py(Map.of(), "validate");
        assertThat(v.code()).as(v.out()).isZero();
        assertThat(v.out()).contains("合格").contains("plain", "synonym", "typo", "natural_filter", "mixed_lang", "semantic",
                "zero_expected");
        List<String> lines = Files.readAllLines(repoRoot().resolve("ops/search-eval/golden.jsonl")).stream()
                .filter(l -> !l.isBlank()).toList();
        assertThat(lines).hasSizeGreaterThanOrEqualTo(200);   // docs/103 §3 단계 0 의 목표
        // [JA] docs/103 §3 段階 0 の目標
        assertThat(lines).anyMatch(l -> l.contains("\"lang\":\"ko\"")).anyMatch(l -> l.contains("\"lang\":\"ja\""))
                .anyMatch(l -> l.contains("\"lang\":\"en\""));
        Run t = py(Map.of(), "selftest");
        assertThat(t.code()).as(t.out()).isZero();
    }

    @Test
    @DisplayName("잘못된 질의는 거절 — 모르는 낱말 · 계열 밖 색 이름 · 겹친 id · 조건이 있는 0건 질의")
    void rejectsBadQueries() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Path bad = tmp.resolve("bad.jsonl");
        Files.writeString(bad, String.join("\n",
                "{\"id\":\"en-01\",\"lang\":\"en\",\"kind\":\"plain\",\"q\":\"x\",\"must\":{\"noun\":[\"Flux Capacitor\"]}}",
                "{\"id\":\"en-01\",\"lang\":\"en\",\"kind\":\"plain\",\"q\":\"y\",\"must\":{\"noun\":[\"Backpack\"],\"color\":[\"Crimson\"]}}",
                "{\"id\":\"en-02\",\"lang\":\"en\",\"kind\":\"zero_expected\",\"q\":\"z\",\"expect_zero\":true,"
                        + "\"must\":{\"noun\":[\"Backpack\"]}}",
                ""));
        Run r = py(Map.of(), "validate", bad.toString());
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("Flux Capacitor").contains("重なる").contains("expect_zero").contains("Crimson");
    }

    @Test
    @DisplayName("run — probe · JSON, 카드 등급 [0,1,3,2], 0건이 정답인 질의의 오답은 false_hit, 결과 없음은 zero_rate")
    void runGradesCards() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Path golden = tmp.resolve("golden.jsonl");
        Files.writeString(golden, SMALL);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        HttpServer s = server(seen);
        try {
            Run r = py(Map.of("BASE", "http://127.0.0.1:" + s.getAddress().getPort()), "run", golden.toString());
            assertThat(r.code()).as(r.out()).isZero();
            assertThat(seen).hasSize(3).allMatch(q -> q.contains("probe=search-eval") && q.contains("pageSize=50")
                    && q.endsWith("accept=application/json"));
            assertThat(seen.get(0)).contains("search=red running shoes under $40");
            List<String> out = Files.readAllLines(tmp.resolve("run.jsonl"));
            assertThat(out.get(0)).contains("\"grades\": [0, 1, 3, 2]").contains("\"engine\": \"postgres\"");
            assertThat(out.get(1)).contains("\"expect_zero\": true").contains("\"n\": 1");
            assertThat(r.out().replace(" ", "")).contains("\"false_hit\":1").contains("\"zero_rate\":0.5");
        } finally {
            s.stop(0);
        }
    }

    @Test
    @DisplayName("STRUCTURED=1 — 검색어 대신 조건(noun · highPrice)을 필터로, 색은 계열 이름으로(COLOR_FILTER=0 이면 보내지 않는다)")
    void structuredSendsFilters() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Path golden = tmp.resolve("golden.jsonl");
        Files.writeString(golden, SMALL);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        HttpServer s = server(seen);
        try {
            Run r = py(Map.of("BASE", "http://127.0.0.1:" + s.getAddress().getPort(), "STRUCTURED", "1"), "run", golden.toString());
            assertThat(r.code()).as(r.out()).isZero();
            assertThat(seen.get(0)).contains("search=Running Shoes").contains("highPrice=40").contains("colorFamily=Red").doesNotContain("color=")
                    .doesNotContain("under");
            assertThat(seen.get(1)).contains("search=nothing here");   // 0건 질의는 검색어 그대로
            // [JA] 0件クエリは検索語そのまま
            assertThat(Files.readString(tmp.resolve("run.jsonl"))).contains("\"mode\": \"structured\"");

            seen.clear();
            r = py(Map.of("BASE", "http://127.0.0.1:" + s.getAddress().getPort(), "STRUCTURED", "1", "COLOR_FILTER", "0"), "run", golden.toString());
            assertThat(r.code()).as(r.out()).isZero();
            assertThat(seen.get(0)).contains("highPrice=40").doesNotContain("colorFamily");
        } finally {
            s.stop(0);
        }
    }

    @Test
    @DisplayName("compare — 두 회차의 정답(등급 ≥ 2)을 모아 recall@50 · 이상 DCG")
    void comparePoolsRelevant() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Path a = tmp.resolve("a.jsonl");
        Path b = tmp.resolve("b.jsonl");
        Files.writeString(a, "{\"id\":\"en-01\",\"lang\":\"en\",\"kind\":\"plain\",\"expect_zero\":false,\"code\":200,\"ms\":10,"
                + "\"n\":2,\"ids\":[1,2],\"grades\":[2,0]}\n");
        Files.writeString(b, "{\"id\":\"en-01\",\"lang\":\"en\",\"kind\":\"plain\",\"expect_zero\":false,\"code\":200,\"ms\":10,"
                + "\"n\":2,\"ids\":[3,1],\"grades\":[3,2]}\n");
        Run r = py(Map.of(), "compare", a.toString(), b.toString());
        assertThat(r.code()).as(r.out()).isZero();
        String o = r.out().replace(" ", "").replace("\n", "");
        // 모은 정답 {1, 3} — a 는 1 만(0.5), b 는 둘 다(1.0); a 의 nDCG 는 모은 이상(3, 2) 대비라 1 보다 작다
        // [JA] 集めた正解 {1, 3} — a は 1 だけ(0.5)、b は両方(1.0); a の nDCG は集めた理想(3, 2)比なので 1 より小さい
        assertThat(o).contains("\"a\":{\"all\":{\"queries\":1,\"errors\":0,\"zero_rate\":0.0,\"ndcg10\":0.3374")
                .contains("\"recall50\":0.5").contains("\"recall50\":1.0");
    }

    @Test
    @DisplayName("백업 시간대(02:45 ~ 05:15 UTC)에는 run 을 요청 전에 거절")
    void refusesBackupWindow() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Run r = py(Map.of("UTC_HHMM", "0300", "BASE", "http://127.0.0.1:9"), "run");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("バックアップ");
    }
}
