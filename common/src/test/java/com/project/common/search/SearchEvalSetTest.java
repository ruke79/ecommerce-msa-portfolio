package com.project.common.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 검색 품질 평가셋의 정답 유도 — {@code ops/tools/esci-data.py parse} 가 검색어를 (명사 · 형용사 · 브랜드)로 읽는가(docs/103 §4).
 *
 * <p>왜 이것을 지키는가: 평가셋의 정답은 <b>카탈로그의 생성 규칙에서</b> 끌어낸다. 지금 검색
 * ({@code search_key(이름) LIKE '%검색어%'})으로 정답을 잡으면 지금 검색을 지금 검색으로 재는 순환논법이라
 * 어떤 개선도 0 으로 나온다. 이 해석이 어긋나면 평가셋이 조용히 쓸모없어진다 — 숫자는 계속 나온다.
 *
 * <p>특히 '어순이 달라도 같은 정답'(laptop wireless = wireless laptop)이 핵심이다. 그 줄들이 바로
 * '정답은 있는데 지금의 이름 검색은 0건' 인 검색어이고, 동의어 · 정규화 · LLM 이 고칠 자리다.
 * [JA] 検索品質の評価セットの正解導出 — 検索語を(名詞・形容詞・ブランド)に読めるか。
 * 正解は生成規則から導く。今の検索で正解を取ると循環論法になり、どんな改善も 0 と出る。
 */
@DisplayName("검색 평가셋 — 검색어를 분류(명사 · 형용사 · 브랜드)로 읽는다, 어순과 무관하게")
class SearchEvalSetTest {

    /** 검색어 → 기대하는 "명사\t형용사\t브랜드". 모두 실제 분류(generate-catalog-data.py)의 값이다. ／ [JA] 検索語 → 期待する「名詞\t形容詞\tブランド」。すべて実際の分類の値 */
    private static final Map<String, String> CASES = new LinkedHashMap<>();

    static {
        // ① 기본 ／ [JA] 基本
        CASES.put("wireless laptop", "Laptop\tWireless\t");
        CASES.put("laptop", "Laptop\t\t");
        // ② ★어순이 달라도 같은 정답 — LIKE '%laptop wireless%' 는 0건이지만 정답은 있다 ／ [JA] 語順が違っても同じ正解
        CASES.put("laptop wireless", "Laptop\tWireless\t");
        // ③ 낱말 경계 — 통째 부분 문자열로 맞추면 이것이 Laptop 으로 샌다 ／ [JA] 語の境界 — 部分文字列で合わせると Laptop に漏れる
        CASES.put("laptopx", "\t\t");
        CASES.put("xlaptop", "\t\t");
        // ④ 긴 것부터 — 짧은 것부터 맞추면 'Laptop' · 'Organic' 으로 샌다 ／ [JA] 長いものから — 短いものから合わせると漏れる
        CASES.put("gaming laptop", "Gaming Laptop\t\t");
        CASES.put("infrared thermometer", "Infrared Thermometer\t\t");
        CASES.put("organic cotton t-shirt", "T-Shirt\tOrganic Cotton\t");
        CASES.put("organic t-shirt", "T-Shirt\tOrganic\t");
        // ⑤ 브랜드 ／ [JA] ブランド
        CASES.put("acme wireless laptop", "Laptop\tWireless\tAcme");
        // ⑥ 정답을 끌어낼 수 없는 검색어는 빈 줄 — 평가셋에서 빠진다 ／ [JA] 正解を導けない検索語は空行 — 評価セットから外れる
        CASES.put("sdfdfdf", "\t\t");
        CASES.put("ノートパソコン", "\t\t");   // 상품 이름이 영어라 일본어는 모두 빠진다(docs/105 §15) ／ [JA] 商品名が英語なので日本語はすべて外れる
        // ⑦ 정규화를 거친다 — 전각 · 여러 공백 · 대문자 ／ [JA] 正規化を通す — 全角 · 複数の空白 · 大文字
        CASES.put("WIRELESS   LAPTOP", "Laptop\tWireless\t");
        CASES.put("Ｗｉｒｅｌｅｓｓ Ｌａｐｔｏｐ", "Laptop\tWireless\t");
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("🔴 명사 · 형용사 · 브랜드를 긴 것부터 · 낱말 경계로 · 어순과 무관하게 읽는다")
    void parsesQueriesByTaxonomy() throws Exception {
        Path tool = repoRoot().resolve("ops/tools/esci-data.py");
        assumeTrue(Files.exists(tool), "도구가 없는 저장소(포트폴리오)");
        assumeTrue(Files.exists(repoRoot().resolve("ops/tools/generate-catalog-data.py")), "분류가 없다");
        Process p;
        try {
            p = new ProcessBuilder("python3", "-I", tool.toString(), "parse", "--brands", "Acme,Globex").start();
        } catch (java.io.IOException e) {
            assumeTrue(false, "python3 가 없다");
            return;
        }
        p.getOutputStream().write(String.join("\n", CASES.keySet()).concat("\n").getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).as(err).isTrue();
        assertThat(p.exitValue()).as(err).isZero();
        assertThat(out.lines().toList()).as(err).isEqualTo(CASES.values().stream().toList());
    }
}
