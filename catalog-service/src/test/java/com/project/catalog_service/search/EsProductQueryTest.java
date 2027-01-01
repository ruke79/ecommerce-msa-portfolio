package com.project.catalog_service.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.model.Category;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductColor;
import com.project.catalog_service.model.ProductDetails;
import com.project.catalog_service.model.ProductSize;
import com.project.catalog_service.model.ProductSku;
import com.project.catalog_service.service.EventPricing;
import com.project.common.dto.catalog.request.SearchParamsRequest;

import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;

/**
 * ES 질의 · 문서가 PostgreSQL 경로와 같은 뜻인가(docs/112 §4-2 · §5-1) — 실제 ES 결과는 {@code EsCatalogSearchIntegrationTest}(컨테이너).
 * [JA] ES のクエリ · 文書が PostgreSQL 経路と同じ意味か。
 */
@DisplayName("ES 질의 · 문서 — PostgreSQL 경로와 같은 뜻")
class EsProductQueryTest {

    static class Params extends SearchParamsRequest {
        Params() {
            super();
            setPage(1);
            setPageSize(10);
        }
    }

    private static String json(SearchParamsRequest p) {
        return JsonpUtils.toJsonString(EsProductQuery.build(p), new JacksonJsonpMapper());
    }

    @Test
    @DisplayName("🔴 색상만 · 사이즈만은 키(nested 없이), 둘이면 같은 사이즈 줄(nested) — 필터 키 c: · s: · cs: 와 같다, 값은 소문자")
    void colorSizeKeys() {
        Params family = new Params();
        family.setColor("^Red");
        family.setColorFamily("Blue");
        family.expandColorFamily(java.util.List.of("#1d4ed8"));
        assertThat(json(family)).contains("\"colorKeys\":[\"red\",\"#1d4ed8\"]");

        Params color = new Params();
        color.setColor("^Red|^Navy Blue");
        assertThat(json(color)).contains("\"colorKeys\":[\"red\",\"navy blue\"]").doesNotContain("nested");

        Params size = new Params();
        size.setSize("^XL");
        assertThat(json(size)).contains("\"sizeKeys\":[\"xl\"]").doesNotContain("nested");

        Params both = new Params();
        both.setColor("^Red");
        both.setSize("^M");
        assertThat(json(both)).contains("\"nested\"").contains("\"variants.color\":[\"red\"]").contains("\"variants.size\":[\"m\"]");
    }

    @Test
    @DisplayName("🔴 해석한 검색 — 상품 종류(이름의 구) 중 하나로 거르고, 원래 검색어는 점수에만(모든 낱말을 요구하지 않는다)")
    void understoodTypes() {
        Params p = new Params();
        p.setSearch("빨간 wireless 러닝화");
        String plain = json(p);
        assertThat(plain).contains("\"must\"").contains("\"operator\":\"and\"").doesNotContain("match_phrase");

        String understood = json(p.understoodAs(List.of("Running Shoes", "Trail Shoes"), null, null, null, null));
        assertThat(understood).contains("\"match_phrase\":{\"name.english\":{\"query\":\"Running Shoes\"}}", "Trail Shoes",
                "\"minimum_should_match\":\"1\"", "\"operator\":\"or\"").doesNotContain("\"must\"");
    }

    @Test
    @DisplayName("🔴 가격은 같은 사이즈 줄의 화면 가격 — 색상과 함께면 같은 줄에서")
    void priceOnSameVariant() {
        Params p = new Params();
        p.setLowPrice(new BigDecimal("10"));
        p.setHighPrice(new BigDecimal("50"));
        p.setColor("^Red");
        String q = json(p);
        assertThat(q).contains("\"path\":\"variants\"").contains("\"variants.shownPrice\"").contains("\"variants.color\":[\"red\"]")
                .doesNotContain("colorKeys");
    }

    @Test
    @DisplayName("🔴 브랜드는 소문자 앞부분 일치(PostgreSQL lower(brand) LIKE '값%'), 상세는 '이름=값' 정확 — Men 이 Women 에 맞지 않는다")
    void brandAndDetails() {
        Params p = new Params();
        p.setBrand("^NorthPeak");
        p.setGender("^Men");
        p.setStyle("^Casual");
        String q = json(p);
        assertThat(q).contains("\"brandKey\":{\"value\":\"northpeak\"}");
        assertThat(q).contains("\"details\":[\"style=casual\",\"gender=men\"]");
        assertThat(q).doesNotContain("wildcard");
    }

    @Test
    @DisplayName("검색어는 cross_fields AND(뜻 없는 말이 한 글자 조각으로 맞지 않게) · 이름 · 별칭 · 브랜드 · 설명, 순서는 관련도 → 상품 번호")
    void termAndSort() {
        Params p = new Params();
        p.setSearch("padding jacket");
        String q = json(p);
        assertThat(q).contains("\"cross_fields\"").contains("\"operator\":\"and\"").contains("nameKo^3").contains("nameJa^3");
        assertThat(EsProductQuery.sort(p)).hasSize(2);
        assertThat(EsProductQuery.sort(new Params())).as("검색어가 없으면 최신(상품 번호)만").hasSize(1);
    }

    @Test
    @DisplayName("카테고리는 숫자면 번호, 이름이면 소문자 정확 · 하위는 번호 · 별점 ≥ · 배송비 ≤")
    void categoryAndRanges() {
        Params p = new Params();
        p.setCategory("16");
        p.setSubCategory("102");
        p.setRating(4.0f);
        p.setShipping(BigDecimal.ZERO);
        String q = json(p);
        assertThat(q).contains("\"categoryId\":{\"value\":16}").contains("\"subcategoryIds\":{\"value\":102}");
        assertThat(q).contains("\"rating\":{\"gte\":4.0}").contains("\"shipping\":{\"lte\":0.0}");

        Params named = new Params();
        named.setCategory(" Shoes ");
        assertThat(json(named)).contains("\"categoryName\":{\"value\":\"shoes\"}");
    }

    // ── 문서 ─────────────────────────────────────────────────────────────────────────────────────────
    // [JA] ── ドキュメント ──

    private static Product product() {
        Category cat = Category.builder().categoryId(7L).categoryName("Clothing").build();
        Product p = Product.builder().productId(42L).name("Winter Jacket").brand("NorthPeak").category(cat).rating(4.5f)
                .shipping(new BigDecimal("3.00")).build();
        ProductSku red = ProductSku.builder().skuproductId(1L).discount(10).sold(3).product(p)
                .color(ProductColor.builder().colorId(1L).color("Red").build()).build();
        red.getSizes().add(ProductSize.builder().sizeId(11L).size("M").price(new BigDecimal("100.00")).sku(red).build());
        red.getSizes().add(ProductSize.builder().sizeId(12L).size("").price(new BigDecimal("80.00")).sku(red).build());
        ProductSku blue = ProductSku.builder().skuproductId(2L).product(p)
                .color(ProductColor.builder().colorId(2L).color("Blue").build()).build();
        blue.getSizes().add(ProductSize.builder().sizeId(21L).size("L").price(new BigDecimal("120.00")).sku(blue).build());
        p.getSkus().add(red);
        p.getSkus().add(blue);
        p.getDetails().add(ProductDetails.builder().pdetailId(1L).name("Gender").value("Men").product(p).build());
        p.getDetails().add(ProductDetails.builder().pdetailId(2L).name("Spec").value(" ").product(p).build());
        return p;
    }

    @Test
    @DisplayName("🔴 문서 — 키는 소문자 · 빈 사이즈 없음, 사이즈 줄마다 variants(색상 · 사이즈 · 화면 가격), 기획전 율이 크면 그 율, 상세는 '이름=값'")
    @SuppressWarnings("unchecked")
    void documentShape() {
        EventPricing.Rules rules = new EventPricing.Rules(Map.of(), Map.of(7L, 20));
        Map<String, Object> d = SearchDocuments.toDocument(product(), rules);

        assertThat(d.get("pid")).isEqualTo(42L);
        assertThat((List<String>) d.get("colorKeys")).containsExactlyInAnyOrder("red", "blue");
        assertThat((List<String>) d.get("sizeKeys")).containsExactlyInAnyOrder("m", "l");
        assertThat((List<String>) d.get("details")).containsExactly("gender=men");
        assertThat(d.get("eventRate")).isEqualTo(20);
        assertThat(d.get("sold")).isEqualTo(3L);

        List<Map<String, Object>> variants = (List<Map<String, Object>>) d.get("variants");
        assertThat(variants).hasSize(3);
        // 상시 10% < 기획전 20% — 화면 가격은 20% 할인
        // [JA] 常時 10% < 企画展 20% — 画面価格は 20% 割引
        assertThat(variants).anySatisfy(v -> {
            assertThat(v.get("color")).isEqualTo("red");
            assertThat(v.get("size")).isEqualTo("m");
            assertThat(v.get("shownPrice")).isEqualTo(new BigDecimal("80.00"));
        });
        assertThat(variants).anySatisfy(v -> {
            assertThat(v).doesNotContainKey("size");
            assertThat(v.get("shownPrice")).isEqualTo(new BigDecimal("64.00"));
        });
        assertThat(d.get("minShownPrice")).isEqualTo(new BigDecimal("64.00"));
        assertThat(d.get("maxShownPrice")).isEqualTo(new BigDecimal("96.00"));
        assertThat(Set.copyOf(d.keySet())).as("매핑(strict)에 없는 필드를 만들지 않는다").isSubsetOf(mappingFields());
    }

    @Test
    @DisplayName("화면 가격 식 — PostgreSQL round(정가 × (100 − least(greatest(상시, 기획전), 100)) / 100, 2)")
    void shownPriceFormula() {
        assertThat(SearchDocuments.shownPrice(new BigDecimal("19.99"), 15, 0))
                .isEqualTo(new BigDecimal("19.99").multiply(new BigDecimal("85")).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP));
        assertThat(SearchDocuments.shownPrice(new BigDecimal("10"), 0, 150)).isEqualByComparingTo("0");
        assertThat(SearchDocuments.shownPrice(new BigDecimal("10"), -5, 0)).isEqualByComparingTo("10");
    }

    @SuppressWarnings("unchecked")
    static Set<String> mappingFields() {
        try (var in = EsProductQueryTest.class.getResourceAsStream("/es/products-mapping.json")) {
            Map<String, Object> m = com.project.common.json.PlainJson.MAPPER.readValue(in, Map.class);
            return ((Map<String, Object>) m.get("properties")).keySet();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
