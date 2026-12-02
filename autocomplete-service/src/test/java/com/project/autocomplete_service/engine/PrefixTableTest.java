package com.project.autocomplete_service.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PrefixTable — 접두사마다 상위 K · 정규화 · 무게 순서")
class PrefixTableTest {

    private static PrefixTable.Entry e(String t, int w) {
        return new PrefixTable.Entry(t, w);
    }

    @Test
    @DisplayName("무게 → 짧은 것 → 글자 순, 접두사마다 K 개까지")
    void ordersByWeightThenLengthAndCapsAtK() {
        PrefixTable t = PrefixTable.build(List.of(e("laptop", 50), e("laptop stand", 50), e("lamp", 90), e("lantern", 10),
                e("label maker", 50)), 3, 30);

        assertThat(t.prefixes().get("la")).containsExactly("lamp", "laptop", "label maker");
        assertThat(t.prefixes().get("lap")).containsExactly("laptop", "laptop stand");
        assertThat(t.prefixes().get("l")).hasSize(3);
    }

    @Test
    @DisplayName("🔴 정규화 — 전각 · 대문자 · 공백이 다른 같은 검색어는 하나(무게가 큰 쪽), 조회도 같은 함수")
    void normalizesAndMergesDuplicates() {
        PrefixTable t = PrefixTable.build(List.of(e("Ｌａｐｔｏｐ", 5), e("  laptop ", 40), e("LAPTOP", 7)), 10, 30);

        assertThat(t.terms()).containsExactly(e("laptop", 40));
        assertThat(t.prefixes().get("lap")).containsExactly("laptop");
    }

    @Test
    @DisplayName("🔴 개인정보 꼴(이메일 · 숫자만 9자리 이상)과 무게 0 은 사전에 들어가지 않는다")
    void dropsPersonalDataShapedTerms() {
        PrefixTable t = PrefixTable.build(List.of(e("someone@example.com", 99), e("090 1234 5678", 99), e("zero", 0),
                e("4k tv", 3)), 10, 30);

        assertThat(t.terms()).extracting(PrefixTable.Entry::term).containsExactly("4k tv");
    }

    @Test
    @DisplayName("공백으로 끝나는 접두사는 만들지 않고, maxPrefix 보다 긴 입력은 그 길이의 키에서 앞이 맞는 것만")
    void longPrefixesFilterTheCappedKey() {
        PrefixTable t = PrefixTable.build(List.of(e("rain jacket", 9), e("rain jacket kids", 5), e("rainbow", 1)), 10, 6);

        assertThat(t.prefixes()).doesNotContainKey("rain ");
        assertThat(PrefixTable.lookup(t.prefixes(), "rain jacket k", 10, 6)).containsExactly("rain jacket kids");
        assertThat(PrefixTable.lookup(t.prefixes(), "rainb", 10, 6)).containsExactly("rainbow");
    }

    @Test
    @DisplayName("🔴 일본어 읽기 — 한자 검색어는 사전의 읽기(히라가나) 접두사로, 가타카나 검색어는 히라가나 꼴로도 나온다(변환 전 입력, docs/105 §16)")
    void japaneseReadingPrefixes() {
        PrefixTable t = PrefixTable.build(List.of(new PrefixTable.Entry("掃除機", 70, "そうじき"), e("キャンプ", 80),
                new PrefixTable.Entry("軽量ランニングシューズ", 30, "けいりょうらんにんぐしゅーず"), e("노트북", 90)), 10, 30);

        assertThat(PrefixTable.lookup(t.prefixes(), "そう", 8, 30)).containsExactly("掃除機");
        assertThat(PrefixTable.lookup(t.prefixes(), "掃", 8, 30)).containsExactly("掃除機");
        assertThat(PrefixTable.lookup(t.prefixes(), "きゃ", 8, 30)).containsExactly("キャンプ");
        assertThat(PrefixTable.lookup(t.prefixes(), "キャ", 8, 30)).containsExactly("キャンプ");
        assertThat(PrefixTable.lookup(t.prefixes(), "けいりょう", 8, 30)).containsExactly("軽量ランニングシューズ");
        assertThat(PrefixTable.lookup(t.prefixes(), "노트", 8, 30)).containsExactly("노트북");
        assertThat(t.terms()).as("사전 자체는 검색어 하나씩 — 읽기는 키만 늘린다").hasSize(4);
    }

    @Test
    @DisplayName("읽기 · 히라가나 꼴이 검색어와 같은 접두사를 만들어도 한 번만 · maxPrefix 보다 긴 히라가나 입력도 히라가나 꼴로 거른다")
    void readingKeysDoNotDuplicateAndLongKanaFilters() {
        PrefixTable t = PrefixTable.build(List.of(new PrefixTable.Entry("おむつ", 5, "おむつ"), e("ノートパソコン", 9), e("ノート", 3)), 10, 3);

        assertThat(t.prefixes().get("お")).containsExactly("おむつ");
        assertThat(PrefixTable.lookup(t.prefixes(), "のーとぱ", 8, 3)).containsExactly("ノートパソコン");
        assertThat(PrefixTable.lookup(t.prefixes(), "のー", 8, 3)).containsExactly("ノートパソコン", "ノート");
        assertThat(PrefixTable.hiragana("Tシャツ ヴィンテージ")).isEqualTo("Tしゃつ ゔぃんてーじ");
    }

    @Test
    @DisplayName("같은 입력이면 같은 표 — 다시 만들어도 제안이 흔들리지 않는다")
    void deterministic() {
        List<PrefixTable.Entry> in = List.of(e("b", 1), e("a", 1), e("c", 1));
        assertThat(PrefixTable.build(in, 10, 30).prefixes()).isEqualTo(PrefixTable.build(List.of(in.get(2), in.get(0), in.get(1)), 10, 30).prefixes());
    }
}
