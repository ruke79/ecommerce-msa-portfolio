package com.project.catalog_service.understanding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("검색어 해석의 검증 — 모델의 출력은 믿지 않는 입력")
class UnderstandingParserTest {

    private final UnderstandingParser parser = new UnderstandingParser(UnderstandingParser.catalogTypes());

    private static String json(String types, String colors, String sizes, String min, String max) {
        return "{\"productTypes\":%s,\"colors\":%s,\"sizes\":%s,\"priceMin\":%s,\"priceMax\":%s}".formatted(types, colors, sizes, min, max);
    }

    @Test
    @DisplayName("🔴 상품 종류 목록은 카탈로그 낱말(ops/tools/catalog-i18n.tsv 의 noun)과 같다 — 어긋나면 새 종류를 못 찾는다")
    void typesMatchTheCatalogVocabulary() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (!Files.exists(root.resolve("settings.gradle"))) {
            root = root.getParent();
        }
        List<String> nouns = Files.readAllLines(root.resolve("ops/tools/catalog-i18n.tsv")).stream()
                .filter(l -> l.startsWith("noun\t")).map(l -> l.split("\t")[1]).toList();
        assertThat(UnderstandingParser.catalogTypes()).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(nouns);
    }

    @Test
    @DisplayName("🔴 아는 상품 종류 · 색 · 모양이 맞는 사이즈만 남는다 — 지어낸 값 · 조건을 잇는 글자는 사라진다")
    void onlyKnownValues() {
        QueryUnderstanding u = parser.parse(json("[\"running shoes\",\"Running Shoes\",\"Time Machine\",7]", "[\"red\",\"Mauve\"]",
                "[\"270\",\"XL|^S\",\"<script>\",\"512GB\"]", "null", "37"));
        assertThat(u.productTypes()).containsExactly("Running Shoes");
        assertThat(u.colorFamilies()).containsExactly("Red");
        assertThat(u.sizes()).containsExactly("270", "512GB");
        assertThat(u.priceMin()).isNull();
        assertThat(u.priceMax()).isEqualByComparingTo("37");
    }

    @Test
    @DisplayName("🔴 말이 안 되는 가격은 버리고, 뒤집힌 범위는 위쪽만 쓴다")
    void prices() {
        assertThat(parser.parse(json("[]", "[]", "[]", "-5", "1e30"))).satisfies(u -> {
            assertThat(u.priceMin()).isNull();
            assertThat(u.priceMax()).isNull();
        });
        assertThat(parser.parse(json("[]", "[]", "[]", "90", "30"))).satisfies(u -> {
            assertThat(u.priceMin()).isNull();
            assertThat(u.priceMax()).isEqualByComparingTo("30");
        });
    }

    @Test
    @DisplayName("🔴 JSON 이 아니거나 모양이 다르면 예외 — 빈 해석('상점에 없는 물건')으로 둔갑하지 않는다")
    void badShape() {
        for (String bad : new String[] { "sorry", "[]", "{}", "{\"productTypes\":\"Tent\"}" }) {
            assertThatThrownBy(() -> parser.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
