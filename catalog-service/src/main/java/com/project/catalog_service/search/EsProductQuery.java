package com.project.catalog_service.search;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;

import com.project.catalog_service.service.SearchService;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 검색 요청 → ES 질의(docs/112 §5-1). PostgreSQL 경로({@code SearchService.buildSearchPredicate} — 필터 키를 켠 상태)와 같은 뜻으로:
 *
 * <table>
 *   <tr><th>조건</th><th>ES</th></tr>
 *   <tr><td>검색어</td><td>{@code multi_match cross_fields AND} — 이름^3 · 한/일 별칭^3 · 브랜드^2 · 설명(관련도). PostgreSQL 은 이름 부분 일치라
 *       결과가 같지 않다 — 의도한 차이(형태소 · 관련도, §1 의 5)</td></tr>
 *   <tr><td>카테고리</td><td>숫자면 {@code categoryId}, 이름이면 {@code categoryName}(소문자 정확)</td></tr>
 *   <tr><td>하위 카테고리</td><td>{@code subcategoryIds}</td></tr>
 *   <tr><td>색상 · 사이즈(가격 없음)</td><td>하나면 {@code colorKeys} · {@code sizeKeys}, 둘이면 {@code variants} 의 같은 줄 — 필터 키
 *       {@code c:} · {@code s:} · {@code cs:} 와 같다(소문자 정확 일치)</td></tr>
 *   <tr><td>가격(+ 색상 · 사이즈)</td><td>{@code variants} 의 같은 줄에서 화면 가격 범위</td></tr>
 *   <tr><td>브랜드</td><td>소문자 앞부분 일치(PostgreSQL {@code lower(brand) LIKE '값%'})</td></tr>
 *   <tr><td>스타일 · 소재 · 성별</td><td>{@code details} 의 {@code 이름=값}(항목 안 · 항목끼리 OR — 지금과 같다)</td></tr>
 *   <tr><td>별점 · 배송비</td><td>{@code ≥} · {@code ≤}(배송비를 모르는 상품은 빠진다)</td></tr>
 * </table>
 * 모두 {@code bool.filter}(점수 없음 · 캐시됨) — 검색어만 {@code must}. 값 나누기 · 상한은 PostgreSQL 과 같은 함수({@code SearchService.filterValues}).
 *
 * <p>순서: 검색어가 있으면 관련도 → 상품 번호 내림차순, 없으면 상품 번호 내림차순(= PostgreSQL 의 최신순). 같은 값은 상품 번호로 깬다 —
 * 쪽을 넘겨도 겹치거나 빠지지 않는다.
 *
 * <p>[JA] 検索リクエスト → ES クエリ。PostgreSQL 経路(フィルターキー有効)と同じ意味で移す。並びは関連度(検索語あり)→ 商品番号の降順。
 */
public final class EsProductQuery {

    private EsProductQuery() {
    }

    /** 이름 검색의 필드와 무게 — 이름 3 · 별칭 3 · 브랜드 2 · 설명 1. */
    // [JA] 名前検索のフィールドと重み — 名前 3 · 別名 3 · ブランド 2 · 説明 1。
    public static final List<String> TEXT_FIELDS = List.of(
            "name^3", "name.english^3", "name.japanese^3", "nameKo^3", "nameJa^3",
            "brand^2", "brand.english^2", "brand.japanese^2",
            "description", "description.english", "description.japanese");

    /** 상세 메뉴 셋 — 요청 이름 → product_details.name(SearchService.detailGroups 와 같다). */
    // [JA] 詳細メニュー三つ — リクエスト名 → product_details.name(SearchService.detailGroups と同じ)。
    static String[][] detailGroups(SearchParamsRequest params) {
        return new String[][] { { "Style", params.getStyle() }, { "Material", params.getMaterial() }, { "Gender", params.getGender() } };
    }

    public static Query build(SearchParamsRequest params) {
        BoolQuery.Builder bool = new BoolQuery.Builder();

        String term = params.getSearch() == null || params.getSearch().isBlank() ? null : params.getSearch().strip();
        List<String> types = params.understoodTypes();
        if (!types.isEmpty()) {
            // 해석한 검색 — 상품 종류(이름의 구)로 거르고, 원래 검색어는 점수에만 쓴다(맞는 낱말이 있으면 앞으로). 영어 이름은 모든 상품에 있다.
            // [JA] 解釈した検索 — 商品種類(名前の句)で絞り、元の検索語は点数にだけ使う。英語名はすべての商品にある。
            BoolQuery.Builder any = new BoolQuery.Builder().minimumShouldMatch("1");
            for (String type : types) {
                any.should(s -> s.matchPhrase(p -> p.field("name.english").query(type)));
            }
            BoolQuery anyType = any.build();
            bool.filter(f -> f.bool(anyType));
            if (term != null) {
                bool.should(m -> m.multiMatch(mm -> mm.query(term).type(TextQueryType.CrossFields).operator(Operator.Or).fields(TEXT_FIELDS)));
            }
        } else if (term != null) {
            bool.must(m -> m.multiMatch(mm -> mm.query(term).type(TextQueryType.CrossFields).operator(Operator.And).fields(TEXT_FIELDS)));
        }

        String category = params.getCategory() == null ? null : params.getCategory().trim();
        if (category != null && !category.isEmpty()) {
            Long categoryId = SearchService.parseCategoryId(category);
            if (categoryId != null) {
                bool.filter(f -> f.term(t -> t.field("categoryId").value(categoryId)));
            } else {
                bool.filter(f -> f.term(t -> t.field("categoryName").value(lower(category))));
            }
        }
        Long subCategoryId = SearchService.parseCategoryId(params.getSubCategory());
        if (subCategoryId != null) {
            bool.filter(f -> f.term(t -> t.field("subcategoryIds").value(subCategoryId)));
        }

        Query sku = skuFilter(params);
        if (sku != null) {
            bool.filter(sku);
        }

        List<String> brands = SearchService.filterValues(params.getBrand());
        if (!brands.isEmpty()) {
            BoolQuery.Builder any = new BoolQuery.Builder().minimumShouldMatch("1");
            for (String b : brands) {
                any.should(s -> s.prefix(p -> p.field("brandKey").value(lower(b))));
            }
            BoolQuery built = any.build();
            bool.filter(f -> f.bool(built));
        }

        List<FieldValue> details = new ArrayList<>();
        for (String[] group : detailGroups(params)) {
            for (String v : SearchService.filterValues(group[1])) {
                details.add(FieldValue.of(SearchDocuments.detailKey(group[0], v)));
            }
        }
        if (!details.isEmpty()) {
            bool.filter(f -> f.terms(t -> t.field("details").terms(v -> v.value(details))));
        }

        if (params.getRating() != 0.0f) {
            double rating = params.getRating();
            bool.filter(f -> f.range(r -> r.number(n -> n.field("rating").gte(rating))));
        }
        if (params.getShipping() != null) {
            double shipping = params.getShipping().doubleValue();
            bool.filter(f -> f.range(r -> r.number(n -> n.field("shipping").lte(shipping))));
        }
        BoolQuery built = bool.build();
        return Query.of(q -> q.bool(built));
    }

    /**
     * 가격 · 사이즈 · 색상. 가격이 없으면 키(색상만 · 사이즈만은 nested 없이 — 더 싸다), 둘이거나 가격이 있으면 {@code variants} 의 같은 줄.
     * 조건이 없으면 null.
     * [JA] 価格 · サイズ · 色。価格がなければキー(色だけ · サイズだけは nested なし — より安い)、二つあるか価格があれば {@code variants} の同じ行。
     * 条件がなければ null。
     */
    static Query skuFilter(SearchParamsRequest params) {
        BigDecimal low = params.getLowPrice();
        BigDecimal high = params.getHighPrice();
        List<FieldValue> sizes = SearchService.filterValues(params.getSize()).stream().map(v -> FieldValue.of(lower(v))).toList();
        List<FieldValue> colors = SearchService.colorValues(params).stream().map(v -> FieldValue.of(lower(v))).toList();
        boolean priced = low != null || high != null;
        if (!priced && sizes.isEmpty() && colors.isEmpty()) {
            return null;
        }
        if (!priced && (sizes.isEmpty() || colors.isEmpty())) {
            return sizes.isEmpty()
                    ? Query.of(q -> q.terms(t -> t.field("colorKeys").terms(v -> v.value(colors))))
                    : Query.of(q -> q.terms(t -> t.field("sizeKeys").terms(v -> v.value(sizes))));
        }
        BoolQuery.Builder inner = new BoolQuery.Builder();
        if (!sizes.isEmpty()) {
            inner.filter(f -> f.terms(t -> t.field("variants.size").terms(v -> v.value(sizes))));
        }
        if (!colors.isEmpty()) {
            inner.filter(f -> f.terms(t -> t.field("variants.color").terms(v -> v.value(colors))));
        }
        if (low != null) {
            double l = low.doubleValue();
            inner.filter(f -> f.range(r -> r.number(n -> n.field("variants.shownPrice").gte(l))));
        }
        if (high != null) {
            double h = high.doubleValue();
            inner.filter(f -> f.range(r -> r.number(n -> n.field("variants.shownPrice").lte(h))));
        }
        BoolQuery built = inner.build();
        return Query.of(q -> q.nested(n -> n.path("variants").query(iq -> iq.bool(built))));
    }

    public static List<SortOptions> sort(SearchParamsRequest params) {
        List<SortOptions> sort = new ArrayList<>();
        if (params.getSearch() != null && !params.getSearch().isBlank()) {
            sort.add(SortOptions.of(s -> s.score(sc -> sc.order(SortOrder.Desc))));
        }
        sort.add(SortOptions.of(s -> s.field(f -> f.field("pid").order(SortOrder.Desc))));
        return sort;
    }

    private static String lower(String v) {
        return v.trim().toLowerCase(Locale.ROOT);
    }
}
