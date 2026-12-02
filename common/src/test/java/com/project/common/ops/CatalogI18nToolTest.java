package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 상품 이름의 한국어 · 일본어 별칭 도구(ops/tools/catalog-i18n.py · 낱말 표 catalog-i18n.tsv, docs/105 §16).
 *
 * <p>생성기의 이름 '브랜드 형용사 명사 모델' 을 낱말 표로 옮긴다 — 생성기에 낱말이 늘었는데 표에 없으면 그 상품은 별칭이 없다(조용히).
 * 그래서 낱말 표가 생성기를 빠짐없이 덮는지 · 한자가 든 일본어에 읽기가 있는지(없으면 변환 전 입력으로 못 찾는다)를 지킨다.
 *
 * <p>[JA] 商品名の韓国語 · 日本語の別名ツール。単語表が生成器を漏れなく覆うか · 漢字を含む日本語に読みがあるかを守る。
 */
@DisplayName("상품 이름 별칭 도구 — 낱말 표가 생성기를 덮는다 · 이름 · 사전 · 일본어 ESCI")
class CatalogI18nToolTest {

    @TempDir
    Path tmp;

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean python() {
        return Stream.of(System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator))
                .anyMatch(d -> Files.isExecutable(Path.of(d, "python3")));
    }

    private record Run(int code, String out) {
    }

    private Run tool(String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>(List.of("python3", "-I", root().resolve("ops/tools/catalog-i18n.py").toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("🔴 낱말 표가 생성기의 형용사 · 명사를 빠짐없이 덮고, 한자가 든 일본어에는 히라가나 읽기가 있다")
    void vocabularyCoversTheGenerator() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Run r = tool("check");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("문제 0");
    }

    @Test
    @DisplayName("🔴 이름 — '브랜드 형용사 명사 모델' 을 옮기고(일본어는 붙여 쓴다) 긴 이름의 꼬리는 버린다 · 읽지 못한 이름은 별칭 없음")
    void translatesGeneratorNames() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Path cats = Files.writeString(tmp.resolve("c.tsv"), "1|fashion\n2|consumer electronics\n3|home & kitchen\n");
        Path products = Files.writeString(tmp.resolve("p.tsv"), String.join("\n",
                "10\t1\tArbel Co. Lightweight Running Shoes A123\tArbel Co.",
                "11\t2\tKalu Labs Wireless Laptop Z77 Premium Edition Series - Ships fast\tKalu Labs",
                "12\t3\tDafin Non-Stick Robot Vacuum R10\tDafin",
                "13\t3\tSome Real Seed Product #13\tAcme") + "\n");
        Path out = tmp.resolve("n.tsv");
        Run r = tool("names", "--products", products.toString(), "--categories", cats.toString(), "--out", out.toString());
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readAllLines(out)).containsExactly(
                "10\tArbel Co. 경량 러닝화 A123\tArbel Co. 軽量ランニングシューズ A123",
                "11\tKalu Labs 무선 노트북 Z77\tKalu Labs ワイヤレスノートパソコン Z77",
                "12\tDafin 논스틱 로봇청소기 R10\tDafin 焦げ付かないロボット掃除機 R10");
    }

    @Test
    @DisplayName("🔴 사전 — 한국어 · 일본어 '명사' · '형용사 명사', 일본어는 읽기(형용사 + 명사), 가타카나만인 말은 읽기를 비운다(서비스가 바꾼다)")
    void termsCarryJapaneseReadings() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Path out = tmp.resolve("t.tsv");
        Run r = tool("terms", "--out", out.toString());
        assertThat(r.code()).as(r.out()).isZero();
        List<String> lines = Files.readAllLines(out);
        assertThat(lines).contains("러닝화\tko\t1\tcatalog\t\\N", "경량 러닝화\tko\t1\tcatalog\t\\N",
                "ロボット掃除機\tja\t1\tcatalog\tろぼっとそうじき",
                "軽量ランニングシューズ\tja\t1\tcatalog\tけいりょうらんにんぐしゅーず",
                "ランニングシューズ\tja\t1\tcatalog\t\\N");
        assertThat(lines).allSatisfy(l -> assertThat(l.split("\t", -1)).hasSize(5));
    }

    @Test
    @DisplayName("일본어 ESCI 검색어 거르기용 낱말열 — 별칭과 같은 정규화(소문자 · NFKC)")
    void phrasesAreNormalized() throws Exception {
        assumeTrue(python(), "python3 이 없다");
        Run r = tool("phrases");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out().lines().toList()).contains("ランニングシューズ", "軽量ランニングシューズ", "tシャツ", "usb-cハブ");
    }
}
