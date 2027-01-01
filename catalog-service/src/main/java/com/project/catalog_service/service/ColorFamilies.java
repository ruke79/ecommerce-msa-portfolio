package com.project.catalog_service.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 색 계열(빨강 · 파랑 …) → 지금 상품에 있는 색 값. 상품의 색은 이름이 아니라 hex({@code #940800})라 '빨간 신발' 을 그대로는 찾을 수 없다 —
 * 검색 직전에 계열을 그 계열의 hex 들로 펼쳐 ES · PostgreSQL 두 경로에 같은 조건을 건다(docs/103 §3 단계 1-0).
 *
 * <p>색인 문서에 계열 필드를 두지 않는 까닭: 매핑이 {@code dynamic: strict} 라 새 이미지가 뜬 뒤 재색인이 끝날 때까지 옛 세대가 새 필드를
 * 거절해 그동안의 색인이 실패한다. 펼치기는 재색인이 필요 없다.
 *
 * <p>색 목록은 {@code product_color} 의 색 인덱스를 값마다 한 번씩만 건너뛰며 읽고(행 수와 무관), 파드 메모리에 {@link #TTL} 둔다 —
 * 새로 생긴 색은 길어야 그만큼 늦게 계열에 든다.
 *
 * <p>[JA] 色の系統 → 今の商品にある色の値。商品の色は名前ではなく hex なので、検索の直前に系統をその hex に広げ、ES · PostgreSQL の両方に同じ
 * 条件を掛ける。索引文書に系統のフィールドを置かないのは、マッピングが strict で再索引が終わるまで旧世代が新しいフィールドを拒むから。
 */
@Component
public class ColorFamilies {

    /** 계열 이름 — API 의 {@code colorFamily} 값(대소문자 무시). 나누는 규칙은 채점기 {@code ops/tools/search-eval.py} 의 color_family 와 같다. [JA] 系統の名前 — API の {@code colorFamily} の値(大文字小文字は無視)。分ける規則は採点ツールの color_family と同じ。 */
    public enum Family {
        RED, ORANGE, YELLOW, GREEN, BLUE, PURPLE, PINK, BROWN, BLACK, WHITE, GRAY
    }

    static final Duration TTL = Duration.ofMinutes(10);

    private static final Pattern HEX = Pattern.compile("#?([0-9a-fA-F]{3}|[0-9a-fA-F]{6})");

    /** 색 인덱스를 값마다 한 번씩 건너뛰며 읽는다 — DISTINCT 는 표 전체를 훑는다. [JA] 色の索引を値ごとに一度だけ読む。 */
    private static final String DISTINCT_COLORS = """
            with recursive c as (
              (select color from product.product_color where color is not null order by color limit 1)
              union all
              select (select p.color from product.product_color p where p.color > c.color order by p.color limit 1) from c where c.color is not null
            ) select color from c where color is not null""";

    private record Loaded(Map<Family, List<String>> values, long atNanos) {
    }

    private final Supplier<List<String>> colors;
    private volatile Loaded loaded;

    @Autowired
    public ColorFamilies(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(2);
        this.colors = () -> jdbc.queryForList(DISTINCT_COLORS, String.class);
    }

    ColorFamilies(Supplier<List<String>> colors) {
        this.colors = colors;
    }

    /** 요청의 {@code colorFamily} 를 실제 색 값(소문자)으로 펼쳐 요청에 얹는다. 없으면 아무 일도 하지 않는다. [JA] 系統を実際の色の値に広げる。 */
    void expand(SearchParamsRequest params) {
        List<String> names = SearchService.filterValues(params.getColorFamily());
        if (names.isEmpty()) {
            return;
        }
        List<String> out = new ArrayList<>();
        for (String name : names) {
            Family family = byName(name);
            if (family != null) {
                out.addAll(current().getOrDefault(family, List.of()));
            }
        }
        params.expandColorFamily(out);
    }

    private Map<Family, List<String>> current() {
        Loaded l = loaded;
        if (l == null || System.nanoTime() - l.atNanos() >= TTL.toNanos()) {
            l = new Loaded(group(colors.get()), System.nanoTime());
            loaded = l;
        }
        return l.values();
    }

    static Map<Family, List<String>> group(List<String> colors) {
        Map<Family, List<String>> out = new EnumMap<>(Family.class);
        for (String color : colors) {
            Family family = familyOf(color);
            if (family != null) {
                String value = color.toLowerCase(Locale.ROOT);
                List<String> values = out.computeIfAbsent(family, f -> new ArrayList<>());
                if (!values.contains(value)) {
                    values.add(value);
                }
            }
        }
        return out;
    }

    private static Family byName(String name) {
        for (Family f : Family.values()) {
            if (f.name().equalsIgnoreCase(name)) {
                return f;
            }
        }
        return null;
    }

    /** 색 값의 계열 — hex 는 HSV 로 나누고, 계열 이름 그대로 저장된 색은 그 계열. 그 밖은 null. [JA] hex は HSV で分ける。 */
    static Family familyOf(String color) {
        if (color == null) {
            return null;
        }
        Matcher m = HEX.matcher(color.strip());
        if (!m.matches()) {
            return byName(color.strip());
        }
        String h = m.group(1);
        if (h.length() == 3) {
            h = "" + h.charAt(0) + h.charAt(0) + h.charAt(1) + h.charAt(1) + h.charAt(2) + h.charAt(2);
        }
        int r = Integer.parseInt(h.substring(0, 2), 16);
        int g = Integer.parseInt(h.substring(2, 4), 16);
        int b = Integer.parseInt(h.substring(4, 6), 16);
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        double d = max - min;
        double val = max / 255.0;
        double sat = max == 0 ? 0 : d / max;
        double hue = 0;
        if (d > 0) {
            hue = max == r ? (g - b) / d : max == g ? 2 + (b - r) / d : 4 + (r - g) / d;
            hue = (hue * 60 + 360) % 360;
        }
        if (val < 0.2) {
            return Family.BLACK;
        }
        if (sat < 0.15) {
            return val > 0.85 ? Family.WHITE : Family.GRAY;
        }
        if (hue >= 15 && hue < 45 && val < 0.6) {
            return Family.BROWN;
        }
        if (hue < 15 || hue >= 345) {
            return sat < 0.45 && val > 0.7 ? Family.PINK : Family.RED;
        }
        if (hue < 45) {
            return Family.ORANGE;
        }
        if (hue < 70) {
            return Family.YELLOW;
        }
        if (hue < 170) {
            return Family.GREEN;
        }
        if (hue < 255) {
            return Family.BLUE;
        }
        return hue < 290 ? Family.PURPLE : Family.PINK;
    }
}
