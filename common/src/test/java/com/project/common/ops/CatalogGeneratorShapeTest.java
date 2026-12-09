package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 상품 생성기의 데이터 모양(generate-catalog-data.py --skew · --long-names, ops/44 SKEW · LONG_NAMES, docs/83 §2.5) — CSV 모드로 돌려 본다.
 *
 * <p>기본값은 예전과 <b>같은 상품</b>이어야 한다 — 이미 넣은 데이터에 이어 넣기(--resume)는 묶음마다 같은 시드로 만든다. 쏠림 · 긴 이름이
 * 난수를 더 쓰면 그 뒤 모든 상품이 바뀐다.
 *
 * <p>[JA] 商品生成器のデータの形 — 既定は以前と同じ商品(続きの投入が同じシードで作る)。偏り · 長い名前は乱数を余分に使う。
 */
@DisplayName("generate-catalog-data.py — 쏠림 · 긴 이름 · 기본값은 그대로")
class CatalogGeneratorShapeTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean python() {
        try {
            Process p = new ProcessBuilder("python3", "--version").redirectErrorStream(true).start();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private record Run(int code, String out) {}

    private Run gen(String dir, String... more) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", "-I", "ops/tools/generate-catalog-data.py", "--products", "3000",
                "--out", tmp.resolve(dir).toString()));
        cmd.addAll(List.of(more));
        Process p = new ProcessBuilder(cmd).directory(repoRoot().toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** products.csv 의 (이름, 카테고리 id) — 이름은 따옴표 안의 쉼표가 있을 수 있어 csv 규칙대로 읽는다. */
    // [JA] products.csv の (名前、カテゴリ id) — 名前は引用符内にカンマがあり得るので csv のルールどおりに読む。
    private List<String[]> products(String dir) throws Exception {
        List<String[]> out = new ArrayList<>();
        List<String> lines = Files.readAllLines(tmp.resolve(dir).resolve("products.csv"));
        Pattern field = Pattern.compile("\"((?:[^\"]|\"\")*)\"|([^,]*)");
        for (String line : lines.subList(1, lines.size())) {
            List<String> f = new ArrayList<>();
            Matcher m = field.matcher(line);
            int pos = 0;
            while (pos <= line.length() && m.find(pos)) {
                f.add(m.group(1) != null ? m.group(1).replace("\"\"", "\"") : m.group(2));
                pos = m.end() + 1;
            }
            out.add(new String[] { f.get(1), f.get(5) });   // name, category_id(HEADERS 순서) ／ [JA] name, category_id(HEADERS の順)
        }
        return out;
    }

    private static double topShare(List<String[]> rows, String category) {
        return rows.stream().filter(r -> r[1].equals(category)).count() / (double) rows.size();
    }

    private static String top(List<String[]> rows) {
        Map<String, Integer> c = new HashMap<>();
        rows.forEach(r -> c.merge(r[1], 1, Integer::sum));
        return c.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
    }

    @Test
    @DisplayName("🔴 기본값은 예전과 같은 상품 — --skew 0 을 줘도 같다(이어 넣기의 전제)")
    void defaultIsUnchanged() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        assertThat(gen("a").code()).isZero();
        assertThat(gen("b", "--skew", "0").code()).isZero();
        assertThat(Files.readString(tmp.resolve("b/products.csv"))).isEqualTo(Files.readString(tmp.resolve("a/products.csv")));
        assertThat(Files.readString(tmp.resolve("b/product_sizes.csv"))).isEqualTo(Files.readString(tmp.resolve("a/product_sizes.csv")));
        List<String[]> rows = products("a");
        assertThat(topShare(rows, top(rows))).as("기본 분포 — 가장 큰 대분류도 2할 아래").isLessThan(0.2);
        // 2026-10-20(쏠림 · 긴 이름을 더하기 전)의 기본 상품 3,000개의 이름 · 카테고리 지문 — 날짜는 오늘 기준이라 뺀다.
        // 바뀌면 이미 넣은 데이터에 이어 넣은 묶음이 다른 상품이 된다. 일부러 바꿨다면 이 값을 새로 적고 docs/83 §2.5 에 남긴다.
        // [JA] 2026-10-20(偏り · 長い名前を足す前)のデフォルト商品 3,000 個の名前 · カテゴリのフィンガープリント — 日付は今日基準なので除く。
        //      変わると、すでに入れたデータに追加で入れたまとまりが別の商品になる。わざと変えたならこの値を書き直し、docs/83 §2.5 に残す。
        StringBuilder s = new StringBuilder();
        rows.forEach(r -> s.append(r[0]).append('\t').append(r[1]).append('\n'));
        String sha = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(s.toString().getBytes(StandardCharsets.UTF_8)));
        assertThat(sha).as("기본 상품이 예전과 같다").isEqualTo("bb5c2b63058ea02b02bc7fc18cc60d742030412544323d5c95f8ad4d971c3c8f");
    }

    @Test
    @DisplayName("🔴 --skew 0.5 — 한 대분류가 절반 넘게 · --skew-category 로 고른다 · 없는 이름 · 범위 밖은 거절")
    void skewConcentratesOneCategory() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        assertThat(gen("s", "--skew", "0.5").code()).isZero();
        List<String[]> s = products("s");
        assertThat(topShare(s, top(s))).isBetween(0.5, 0.65);

        assertThat(gen("f", "--skew", "0.5", "--skew-category", "fashion").code()).isZero();
        String fashion = Files.readAllLines(tmp.resolve("f/categories.csv")).stream()
                .filter(l -> l.contains(",fashion,")).findFirst().orElseThrow().split(",")[0];
        assertThat(topShare(products("f"), fashion)).as("fashion 이 절반 넘게").isGreaterThan(0.5);

        Run none = gen("n", "--skew", "0.5", "--skew-category", "nope");
        assertThat(none.code()).isNotZero();
        assertThat(none.out()).contains("--skew-category 'nope' がない");
        Run over = gen("o", "--skew", "1.5");
        assertThat(over.code()).isNotZero();
        assertThat(over.out()).contains("--skew は 0 ~ 1");
    }

    @Test
    @DisplayName("🔴 --long-names — 이름 100 ~ 180자(name · slug 255 안) · 앞부분은 그대로라 이름 검색어가 계속 맞는다")
    void longNamesKeepSearchTerms() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        assertThat(gen("l", "--long-names").code()).isZero();
        List<String[]> rows = products("l");
        double avg = rows.stream().mapToInt(r -> r[0].length()).average().orElse(0);
        assertThat(avg).isGreaterThan(100);
        assertThat(rows).allSatisfy(r -> assertThat(r[0].length()).isLessThanOrEqualTo(180));
        // 이름 검색어는 k6 의 browse 가 쓴다 — k6 도구가 없는 브랜치(cdc · jdk)에서는 그 부분만 건너뛴다
        // [JA] 名前の検索語は k6 の browse が使う — k6 ツールのないブランチ(cdc · jdk)ではその部分だけ飛ばす
        Path browse = repoRoot().resolve("ops/k6/browse.js");
        if (!Files.exists(browse)) {
            return;
        }
        Matcher terms = Pattern.compile("NAME_TERMS = \\[(.*?)\\]", Pattern.DOTALL).matcher(Files.readString(browse));
        assertThat(terms.find()).isTrue();
        Matcher t = Pattern.compile("'([^']+)'").matcher(terms.group(1));
        while (t.find()) {
            String term = t.group(1).toLowerCase();
            assertThat(rows).as("검색어 " + term).anySatisfy(r -> assertThat(r[0].toLowerCase()).contains(term));
        }
    }

    @Test
    @DisplayName("🔴 esci-data.py details — 상품마다 스펙 5 ~ 15줄(브랜드 · 메뉴 셋은 작은 낱말 목록에서) · 255자 안 · 문답은 치우치게(대부분 0, 많아야 3) · 다시 돌려도 같다")
    void detailsHaveRealisticShape() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Run g = gen("d");
        assertThat(g.code()).as(g.out()).isZero();
        // 표본(product_id · category_id · name · brand) · 카테고리(id|이름) — ops/69 prepare 가 DB 에서 뽑는 모양 그대로
        // [JA] 標本(product_id · category_id · name · brand) · カテゴリー(id|名前) — ops/69 prepare が DB から抜き出す形そのまま
        Pattern field = Pattern.compile("\"((?:[^\"]|\"\")*)\"|([^,]*)");
        java.util.function.Function<String, List<String>> split = line -> {
            List<String> f = new ArrayList<>();
            Matcher m = field.matcher(line);
            int pos = 0;
            while (pos <= line.length() && m.find(pos)) {
                f.add(m.group(1) != null ? m.group(1).replace("\"\"", "\"") : m.group(2));
                pos = m.end() + 1;
            }
            return f;
        };
        List<String> sample = new ArrayList<>();
        List<String> prod = Files.readAllLines(tmp.resolve("d/products.csv"));
        for (String line : prod.subList(1, prod.size())) {
            List<String> f = split.apply(line);
            sample.add(f.get(0) + "\t" + f.get(5) + "\t" + f.get(1) + "\t" + f.get(3));
        }
        Files.write(tmp.resolve("sample.tsv"), sample);
        List<String> cats = new ArrayList<>();
        List<String> cat = Files.readAllLines(tmp.resolve("d/categories.csv"));
        for (String line : cat.subList(1, cat.size())) {
            List<String> f = split.apply(line);
            cats.add(f.get(0) + "|" + f.get(1));
        }
        Files.write(tmp.resolve("categories.tsv"), cats);
        for (String n : List.of("1", "2")) {
            Process p = new ProcessBuilder("python3", "-I", "ops/tools/esci-data.py", "details", "--sample", tmp.resolve("sample.tsv").toString(),
                    "--categories", tmp.resolve("categories.tsv").toString(), "--out", tmp.resolve("details" + n + ".tsv").toString(),
                    "--qa-out", tmp.resolve("qa" + n + ".tsv").toString()).directory(repoRoot().toFile()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0).as(out).isTrue();
        }
        List<String> details = Files.readAllLines(tmp.resolve("details1.tsv"));
        assertThat(details).as("같은 표본이면 같은 결과(이어 넣기 · 다시 넣기)").isEqualTo(Files.readAllLines(tmp.resolve("details2.tsv")));
        Map<String, Integer> perProduct = new HashMap<>();
        Map<String, java.util.Set<String>> menuValues = new HashMap<>();
        for (String line : details) {
            String[] f = line.split("\t", -1);
            assertThat(f).as(line).hasSize(3);
            assertThat(f[1].length()).isBetween(1, 255);
            assertThat(f[2].length()).isBetween(1, 255);
            perProduct.merge(f[0], 1, Integer::sum);
            if (List.of("Style", "Material", "Gender").contains(f[1])) {
                menuValues.computeIfAbsent(f[1], k -> new java.util.HashSet<>()).add(f[2]);
            }
        }
        assertThat(perProduct.values()).allSatisfy(c -> assertThat(c).isBetween(5, 15));
        assertThat(perProduct.values().stream().distinct().count()).as("줄 수가 상품마다 다르다").isGreaterThanOrEqualTo(5);
        assertThat(java.util.Collections.min(perProduct.values())).isEqualTo(5);
        assertThat(java.util.Collections.max(perProduct.values())).as("ESCI 없이도 15줄 가까이").isGreaterThanOrEqualTo(13);
        assertThat(perProduct).hasSizeGreaterThan(2900);
        // 필터 메뉴(Style · Material · Gender)는 작은 낱말 목록 — 값이 수천이면 카테고리 메뉴가 부푼다
        // [JA] フィルタメニュー(Style · Material · Gender)は小さな語のリスト — 値が数千だとカテゴリーメニューが膨らむ
        assertThat(menuValues.keySet()).containsExactlyInAnyOrder("Style", "Material", "Gender");
        menuValues.forEach((k, v) -> assertThat(v.size()).as(k).isLessThanOrEqualTo(200));
        Map<String, Integer> qaPerProduct = new HashMap<>();
        for (String line : Files.readAllLines(tmp.resolve("qa1.tsv"))) {
            String[] f = line.split("\t", -1);
            assertThat(f).as(line).hasSize(3);
            qaPerProduct.merge(f[0], 1, Integer::sum);
        }
        double withQa = qaPerProduct.size() / (double) perProduct.size();
        assertThat(withQa).as("문답 있는 상품은 소수(약 15%)").isBetween(0.08, 0.25);
        assertThat(qaPerProduct.values()).allSatisfy(c -> assertThat(c).isBetween(1, 3));
        assertThat(qaPerProduct.values()).contains(3);
    }
}
