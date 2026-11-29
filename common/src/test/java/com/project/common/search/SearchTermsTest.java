package com.project.common.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 검색어 정규화 — Java(catalog · autocomplete-service)와 사전을 만드는 파이썬 도구({@code ops/tools/esci-data.py normalize})가
 * 같은 모양을 내는가. 갈리면 "사전에는 있는데 키가 달라 못 찾는" 버그가 된다(docs/105 §1).
 * [JA] Java と Python ツールが同じ形を出すか — ずれると辞書にあるのに見つからない。
 */
@DisplayName("SearchTerms — NFKC · 소문자 · 공백 접기 · 100자, 파이썬 사전 도구와 같은 결과")
class SearchTermsTest {

    private static final List<String> INPUTS = List.of(
            "Ｌａｐｔｏｐ", "  Rain\tJacket  ", "　キャンプ　チェア　", "a b", "x\u001Fy", "",
            "   ", "ΟΔΟΣ", "İstanbul", "Straße", "4K TV", " nbsp ", "é", "①②③",
            "x".repeat(99) + " yz", "가방 · 지갑", "a\r\nb");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String escape(String s) {
        StringBuilder b = new StringBuilder();
        s.codePoints().forEach(cp -> {
            if (cp < 0x20 || cp == '\\' || cp > 0x7E) {
                b.append(cp > 0xFFFF ? String.format("\\U%08x", cp) : String.format("\\u%04x", cp));
            } else {
                b.appendCodePoint(cp);
            }
        });
        return b.toString();
    }

    @Test
    @DisplayName("기본 규칙")
    void basics() {
        assertThat(SearchTerms.normalize("Ｌａｐｔｏｐ")).isEqualTo("laptop");
        assertThat(SearchTerms.normalize("  Rain\tJacket  ")).isEqualTo("rain jacket");
        assertThat(SearchTerms.normalize("x\u001Fy")).isNull();
        assertThat(SearchTerms.normalize("y".repeat(150))).hasSize(100);
        assertThat(SearchTerms.personalDataShaped("090-1234-5678")).isTrue();
        assertThat(SearchTerms.personalDataShaped("4k tv")).isFalse();
    }

    @Test
    @DisplayName("🔴 파이썬 사전 도구(esci-data.py normalize)와 글자 하나까지 같다")
    void pythonToolAgrees() throws Exception {
        Path tool = repoRoot().resolve("ops/tools/esci-data.py");
        assumeTrue(Files.exists(tool), "도구가 없는 저장소(포트폴리오)");
        Process p;
        try {
            p = new ProcessBuilder("python3", "-I", tool.toString(), "normalize").redirectErrorStream(true).start();
        } catch (java.io.IOException e) {
            assumeTrue(false, "python3 가 없다");
            return;
        }
        StringBuilder in = new StringBuilder();
        for (String s : INPUTS) {
            in.append(escape(s)).append('\n');
        }
        p.getOutputStream().write(in.toString().getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        List<String> expected = new ArrayList<>();
        for (String s : INPUTS) {
            String n = SearchTerms.normalize(s);
            expected.add(n == null ? "" : escape(n));
        }
        assertThat(out.lines().toList()).isEqualTo(expected);
    }
}
