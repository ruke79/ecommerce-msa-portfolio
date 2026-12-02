package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AutocompleteTerms — 사전 표 + 검색 기록 후보를 하나로 · 금칙어 · 정규화 · 지문")
class AutocompleteTermsTest {

    private static AutocompleteTerms terms(List<AutocompleteTerms.Term> table, List<SearchSuggestionCandidates.Candidate> cands,
            String... blocked) {
        SearchSuggestionCandidates candidates = mock(SearchSuggestionCandidates.class);
        when(candidates.candidates(anyInt(), anyInt())).thenReturn(cands);
        SearchBlocklist blocklist = mock(SearchBlocklist.class);
        for (String b : blocked) {
            when(blocklist.blocks(b)).thenReturn(true);
        }
        return new AutocompleteTerms(() -> table, candidates, blocklist, 7, 100);
    }

    @Test
    @DisplayName("🔴 같은 검색어는 무게가 큰 쪽 · 후보의 무게는 출처 수 × 100 · 무게 순서")
    void mergesTableAndCandidates() {
        AutocompleteTerms.Snapshot s = terms(
                List.of(new AutocompleteTerms.Term("Laptop", "en", 300, "esci"), new AutocompleteTerms.Term("lamp", "en", 20, "catalog")),
                List.of(new SearchSuggestionCandidates.Candidate("laptop", 40, 6), new SearchSuggestionCandidates.Candidate("rain jacket", 9, 2)))
                .snapshot();

        assertThat(s.terms()).extracting(AutocompleteTerms.Term::term, AutocompleteTerms.Term::weight, AutocompleteTerms.Term::source)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("laptop", 600, "search-log"),
                        org.assertj.core.groups.Tuple.tuple("rain jacket", 200, "search-log"),
                        org.assertj.core.groups.Tuple.tuple("lamp", 20, "catalog"));
    }

    @Test
    @DisplayName("🔴 금칙어 · 개인정보 꼴은 사전 표에서 왔어도 빠진다")
    void blocklistAppliesToTheTableToo() {
        AutocompleteTerms.Snapshot s = terms(List.of(new AutocompleteTerms.Term("badword", "en", 99, "esci"),
                new AutocompleteTerms.Term("someone@example.com", "en", 99, "manual"),
                new AutocompleteTerms.Term("tent", "en", 1, "catalog")), List.of(), "badword").snapshot();

        assertThat(s.terms()).extracting(AutocompleteTerms.Term::term).containsExactly("tent");
    }

    @Test
    @DisplayName("지문 — 내용이 같으면 같고, 무게 하나만 바뀌어도 다르다(autocomplete-service 가 다시 만들지 정한다)")
    void fingerprintTracksContent() {
        String a = terms(List.of(new AutocompleteTerms.Term("tent", "en", 1, "catalog")), List.of()).snapshot().version();
        String b = terms(List.of(new AutocompleteTerms.Term("tent", "en", 1, "catalog")), List.of()).snapshot().version();
        String c = terms(List.of(new AutocompleteTerms.Term("tent", "en", 2, "catalog")), List.of()).snapshot().version();
        assertThat(a).isEqualTo(b).isNotEqualTo(c).hasSize(24);
    }

    @Test
    @DisplayName("🔴 일본어 읽기(V27)를 정규화해 넘기고, 읽기만 바뀌어도 지문이 바뀐다 · 읽기가 없으면 예전과 같은 지문(배포만으로 세대를 다시 만들지 않는다)")
    void readingIsPassedAndFingerprinted() {
        AutocompleteTerms.Snapshot s = terms(List.of(new AutocompleteTerms.Term("掃除機", "ja", 5, "catalog", " ソウジキ ")), List.of()).snapshot();
        assertThat(s.terms()).extracting(AutocompleteTerms.Term::term, AutocompleteTerms.Term::reading)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("掃除機", "ソウジキ".toLowerCase()));

        String none = terms(List.of(new AutocompleteTerms.Term("tent", "en", 1, "catalog")), List.of()).snapshot().version();
        String nullReading = terms(List.of(new AutocompleteTerms.Term("tent", "en", 1, "catalog", null)), List.of()).snapshot().version();
        String r1 = terms(List.of(new AutocompleteTerms.Term("掃除機", "ja", 5, "catalog", "そうじき")), List.of()).snapshot().version();
        String r2 = terms(List.of(new AutocompleteTerms.Term("掃除機", "ja", 5, "catalog", "そうじ")), List.of()).snapshot().version();
        // 읽기 없는 줄의 지문 = V27 전 공식(검색어 TAB 무게 줄바꿈의 SHA-256 앞 12바이트)
        // [JA] 読みのない行の指紋 = V27 以前の式(検索語 TAB 重み 改行の SHA-256 先頭 12 バイト)
        String before;
        try {
            before = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest("tent\t1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        assertThat(none).isEqualTo(nullReading).isEqualTo(before);
        assertThat(r1).isNotEqualTo(r2);
    }
}
