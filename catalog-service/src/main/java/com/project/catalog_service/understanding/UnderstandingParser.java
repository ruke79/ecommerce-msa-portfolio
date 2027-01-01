package com.project.catalog_service.understanding;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 모델의 답 → {@link QueryUnderstanding}. 모델의 출력은 <b>믿지 않는 입력</b>이다 — 아는 상품 종류 · 아는 색 계열 · 모양이 맞는 사이즈 · 범위 안의
 * 가격만 남긴다(지어낸 값 · 검색어에 숨긴 지시가 만든 값은 여기서 사라진다). JSON 이 아니거나 모양이 다르면 예외 — 부르는 쪽이 버린다.
 * [JA] モデルの答え → 検証済みの解釈。出力は信用しない入力として扱い、知っている商品種類 · 色系統 · 形の合うサイズ · 範囲内の価格だけ残す。
 */
final class UnderstandingParser {

    static final List<String> COLORS = List.of("Red", "Blue", "Green", "Yellow", "Orange", "Purple", "Pink", "Brown", "Black", "White", "Gray");
    static final int MAX_TYPES = 40;
    static final int MAX_SIZES = 10;
    private static final BigDecimal MAX_PRICE = BigDecimal.valueOf(1_000_000);
    private static final Pattern SIZE = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}./ -]{0,19}");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<String, String> types;

    UnderstandingParser(List<String> productTypes) {
        this.types = index(productTypes);
    }

    /** 카탈로그의 상품 종류 — ops/tools/catalog-i18n.tsv 의 noun 과 같다(시험이 맞춘다). [JA] カタログの商品種類。 */
    static List<String> catalogTypes() {
        try (InputStream in = UnderstandingParser.class.getResourceAsStream("/ai/product-types.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    QueryUnderstanding parse(String text) {
        JsonNode n;
        try {
            n = JSON.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("not json");
        }
        if (n == null || !n.isObject() || !n.path("productTypes").isArray()) {
            throw new IllegalArgumentException("unexpected shape");
        }
        Map<String, String> colors = index(COLORS);
        BigDecimal min = price(n.path("priceMin"));
        BigDecimal max = price(n.path("priceMax"));
        if (min != null && max != null && min.compareTo(max) > 0) {
            min = null;   // 뒤집힌 범위 — 위쪽만 믿는다(넓은 쪽). [JA] 逆転した範囲 — 上限だけ使う。
        }
        return new QueryUnderstanding(pick(n.path("productTypes"), MAX_TYPES, types::get), pick(n.path("colors"), COLORS.size(), colors::get),
                pick(n.path("sizes"), MAX_SIZES, v -> SIZE.matcher(v).matches() ? v : null), min, max);
    }

    private static List<String> pick(JsonNode array, int limit, Function<String, String> known) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode v : array) {
            String value = v.isString() ? known.apply(v.asString("").strip()) : null;
            if (value != null && out.size() < limit) {
                out.add(value);
            }
        }
        return new ArrayList<>(out);
    }

    private static BigDecimal price(JsonNode n) {
        if (!n.isNumber()) {
            return null;
        }
        BigDecimal v = n.decimalValue();
        return v.signum() <= 0 || v.compareTo(MAX_PRICE) > 0 ? null : v;
    }

    private static Map<String, String> index(List<String> names) {
        Map<String, String> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        names.forEach(v -> m.put(v, v));
        return m;
    }
}
