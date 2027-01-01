package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.project.catalog_service.service.ColorFamilies.Family;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/** 색 계열 나누기 · 펼치기. [JA] 色の系統の分け方 · 広げ方。 */
class ColorFamiliesTest {

    private static class Params extends SearchParamsRequest {
        Params(String family) {
            super();
            setColorFamily(family);
        }
    }

    @ParameterizedTest(name = "{0} → {1}")
    @DisplayName("hex 의 계열 — 채점기(search-eval.py color_family)의 답을 기대값으로")
    @CsvSource({
            "#940800, RED", "#1d4ed8, BLUE", "#15803d, GREEN", "#6b21a8, PURPLE",
            "#000000, BLACK", "#ffffff, WHITE", "#808080, GRAY", "#ffc0cb, PINK",
            "#ff8800, ORANGE", "#8b4513, BROWN", "#ffee00, YELLOW", "#ff00aa, PINK",
            "#f00, RED", "2e5a4e, GREEN", "#333333, GRAY", "#ff7373, RED",
            "#d6d3d1, GRAY", "#ffbf00, ORANGE", "#00ffff, BLUE", "#800080, PINK",
            "Red, RED", "gray, GRAY" })
    void familyOfHex(String color, Family family) {
        assertThat(ColorFamilies.familyOf(color)).isEqualTo(family);
    }

    @Test
    @DisplayName("hex 도 계열 이름도 아닌 색은 어느 계열에도 들지 않는다")
    void unknownColor() {
        assertThat(ColorFamilies.familyOf("Navy Blue")).isNull();
        assertThat(ColorFamilies.familyOf(null)).isNull();
    }

    @Test
    @DisplayName("계열 → 지금 있는 색 값(소문자) — 스무 개가 넘어도 자르지 않는다, 목록은 한 번만 읽는다")
    void expandsToAllValues() {
        AtomicInteger reads = new AtomicInteger();
        List<String> reds = java.util.stream.IntStream.range(0, 60).mapToObj(i -> String.format("#FF%02X00", i)).toList();
        ColorFamilies families = new ColorFamilies(() -> {
            reads.incrementAndGet();
            return java.util.stream.Stream.concat(reds.stream(), java.util.stream.Stream.of("#1D4ED8")).toList();
        });

        Params p = new Params("^red");
        families.expand(p);
        families.expand(new Params("Blue"));

        assertThat(SearchService.colorValues(p)).hasSize(60).contains("#ff0000", "#ff3b00").doesNotContain("#1d4ed8");
        assertThat(SearchService.filterKeysOf(p)).hasSize(60).contains("c:#ff0000");
        assertThat(reads).hasValue(1);
    }

    @Test
    @DisplayName("🔴 그 계열의 색이 없거나 모르는 이름이면 조건이 사라지지 않는다 — 전체가 아니라 0건")
    void emptyFamilyIsNotNoFilter() {
        ColorFamilies families = new ColorFamilies(() -> List.of("#1D4ED8"));
        for (String name : List.of("Red", "Mauve")) {
            Params p = new Params(name);
            families.expand(p);
            assertThat(SearchService.colorValues(p)).as(name).isNotEmpty().doesNotContain("#1d4ed8");
        }
    }

    @Test
    @DisplayName("펼치지 않은 계열로 검색하면 조용히 지나가지 않고 예외")
    void unexpandedFails() {
        assertThatThrownBy(() -> SearchService.colorValues(new Params("Red"))).isInstanceOf(IllegalStateException.class);
        assertThat(SearchService.colorValues(new Params(" "))).isEmpty();
    }

    @Test
    @DisplayName("색 계열은 캐시 키에 들고 펼친 값은 들지 않는다 · 계열만 골라도 '조건 없는 목록' 이 아니다")
    void cacheKeyAndRouting() {
        Params p = new Params("Red");
        String before = p.toString();
        p.expandColorFamily(List.of("#ff0000"));

        assertThat(p.toString()).isEqualTo(before).contains("colorFamily=Red");
        assertThat(SearchEngineSelector.isPlainListing(p)).isFalse();
        assertThat(SearchEngineSelector.targetingKey(p)).isNotEqualTo(SearchEngineSelector.targetingKey(new Params("Blue")));
    }
}
