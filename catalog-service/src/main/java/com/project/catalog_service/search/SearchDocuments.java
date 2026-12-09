package com.project.catalog_service.search;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductDetails;
import com.project.catalog_service.model.ProductSize;
import com.project.catalog_service.model.ProductSku;
import com.project.catalog_service.service.EventPricing;

/**
 * 상품 → 검색 문서(docs/112 §4-2). 재색인과 릴레이가 <b>같은 함수</b>를 쓴다 — 둘이 다른 모양을 만들면 검색 결과가 어긋나도 아무도 모른다.
 *
 * <p>값의 뜻은 PostgreSQL 검색 경로와 같게:
 * <ul>
 *   <li>{@code colorKeys} · {@code sizeKeys} — 필터 키(V31)의 {@code c:} · {@code s:} 와 같은 값(소문자 · 빈 사이즈 없음). 색상은 사이즈가
 *       없는 SKU 의 것도.</li>
 *   <li>{@code variants} — 사이즈 줄마다(색상 · 사이즈 · 정가 · 화면 가격). 가격 · 색상 · 사이즈를 <b>같은 줄</b>로 맞춘다(V31 의 {@code cs:} ·
 *       PostgreSQL 의 SKU EXISTS 와 같다).</li>
 *   <li>{@code details} — {@code 이름=값} 소문자(V32 {@code d:} 와 같은 모양, 상세 필터는 항목 이름까지 같아야 맞는다).</li>
 *   <li>화면 가격 = {@code round(정가 × (100 − min(max(상시, 기획전), 100)) / 100, 2)} — 검색 식 · 카드와 같다.</li>
 * </ul>
 * 재고는 넣지 않는다 — 주문마다 바뀐다(카드의 재고는 응답마다 PostgreSQL 한 질의).
 *
 * <p>[JA] 商品 → 検索文書。再索引とリレーが同じ関数を使う。値の意味は PostgreSQL 経路と同じ(色 · サイズのキー、同じサイズ行の
 *      variants、詳細は「名前=値」の小文字、画面の価格)。在庫は入れない。
 */
public final class SearchDocuments {

    private SearchDocuments() {
    }

    public static Map<String, Object> toDocument(Product product, EventPricing.Rules rules) {
        Long categoryId = product.getCategory() != null ? product.getCategory().getCategoryId() : null;
        int eventRate = rateOf(rules, product.getProductId(), categoryId);

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("pid", product.getProductId());
        doc.put("status", product.getStatus());
        doc.put("name", product.getName());
        putIfPresent(doc, "nameKo", product.getNameKo());
        putIfPresent(doc, "nameJa", product.getNameJa());
        putIfPresent(doc, "description", product.getDescription());
        putIfPresent(doc, "brand", product.getBrand());
        if (product.getBrand() != null && !product.getBrand().isBlank()) {
            doc.put("brandKey", product.getBrand());
        }
        putIfPresent(doc, "categoryId", categoryId);
        if (product.getCategory() != null) {
            putIfPresent(doc, "categoryName", product.getCategory().getCategoryName());
        }
        doc.put("subcategoryIds", product.getSubcategories() == null ? List.of()
                : product.getSubcategories().stream()
                        .filter(s -> s.getSubcategory() != null && s.getSubcategory().getSubcategoryId() != null)
                        .map(s -> s.getSubcategory().getSubcategoryId()).distinct().toList());
        doc.put("details", details(product));

        Set<String> colors = new LinkedHashSet<>();
        Set<String> sizes = new LinkedHashSet<>();
        List<Map<String, Object>> variants = new ArrayList<>();
        BigDecimal min = null;
        BigDecimal max = null;
        long sold = 0;
        if (product.getSkus() != null) {
            for (ProductSku sku : product.getSkus()) {
                sold += Math.max(sku.getSold(), 0);
                String color = sku.getColor() != null ? lower(sku.getColor().getColor()) : null;
                if (color != null) {
                    colors.add(color);
                }
                if (sku.getSizes() == null) {
                    continue;
                }
                for (ProductSize size : sku.getSizes()) {
                    String z = lower(size.getSize());
                    if (z != null && !z.isEmpty()) {
                        sizes.add(z);
                    }
                    if (size.getPrice() == null) {
                        continue;
                    }
                    BigDecimal shown = shownPrice(size.getPrice(), sku.getDiscount(), eventRate);
                    min = min == null || shown.compareTo(min) < 0 ? shown : min;
                    max = max == null || shown.compareTo(max) > 0 ? shown : max;
                    Map<String, Object> v = new LinkedHashMap<>();
                    v.put("skuId", sku.getSkuproductId());
                    if (color != null) {
                        v.put("color", color);
                    }
                    if (z != null && !z.isEmpty()) {
                        v.put("size", z);
                    }
                    v.put("price", size.getPrice());
                    v.put("shownPrice", shown);
                    variants.add(v);
                }
            }
        }
        doc.put("colorKeys", List.copyOf(colors));
        doc.put("sizeKeys", List.copyOf(sizes));
        doc.put("variants", variants);
        putIfPresent(doc, "minShownPrice", min);
        putIfPresent(doc, "maxShownPrice", max);
        doc.put("eventRate", eventRate);
        doc.put("rating", product.getRating());
        putIfPresent(doc, "shipping", product.getShipping());
        doc.put("sold", sold);
        putIfPresent(doc, "createdAt", millis(product.getCreatedAt()));
        putIfPresent(doc, "updatedMillis", millis(product.getUpdatedAt()));
        return doc;
    }

    static List<String> details(Product product) {
        if (product.getDetails() == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (ProductDetails d : product.getDetails()) {
            if (d.getName() == null || d.getValue() == null || d.getValue().isBlank()) {
                continue;
            }
            out.add(detailKey(d.getName(), d.getValue()));
        }
        return List.copyOf(out);
    }

    /** 상세 키 — {@code 이름=값} 소문자(검색이 같은 함수로 만든다). */
    // [JA] 詳細キー — {@code 名前=値} の小文字(検索が同じ関数で作る)。
    public static String detailKey(String name, String value) {
        return name.trim().toLowerCase(Locale.ROOT) + "=" + value.trim().toLowerCase(Locale.ROOT);
    }

    static int rateOf(EventPricing.Rules rules, Long productId, Long categoryId) {
        if (rules == null) {
            return 0;
        }
        int rate = 0;
        Integer p = productId == null ? null : rules.products().get(productId);
        if (p != null) {
            rate = Math.max(rate, p);
        }
        Integer c = categoryId == null ? null : rules.categories().get(categoryId);
        if (c != null) {
            rate = Math.max(rate, c);
        }
        return rate;
    }

    /** 화면 가격 — PostgreSQL 검색 식(SearchService.shownPrice)과 같다. 반올림은 HALF_UP(PostgreSQL numeric round 와 같다 — 양수). */
    // [JA] 画面価格 — PostgreSQL 検索式(SearchService.shownPrice)と同じ。丸めは HALF_UP(PostgreSQL numeric round と同じ — 正数)。
    public static BigDecimal shownPrice(BigDecimal price, int skuDiscount, int eventRate) {
        int rate = Math.min(Math.max(Math.max(skuDiscount, 0), eventRate), 100);
        return price.multiply(BigDecimal.valueOf(100 - rate)).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    private static String lower(String v) {
        return v == null ? null : v.trim().toLowerCase(Locale.ROOT);
    }

    private static Long millis(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static void putIfPresent(Map<String, Object> doc, String key, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            doc.put(key, value);
        }
    }
}
