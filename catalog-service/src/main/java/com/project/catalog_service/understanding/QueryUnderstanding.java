package com.project.catalog_service.understanding;

import java.math.BigDecimal;
import java.util.List;

/**
 * 검색어의 해석 — 이미 검증된 값만(허용 목록 밖의 것은 {@link UnderstandingParser} 가 버렸다). 화면의 '다음 조건으로 찾았어요' 가 그대로 보인다.
 * 상점에 없는 물건이면 {@code productTypes} 가 비어 있다 — 그때는 0건 그대로 답한다.
 * [JA] 検索語の解釈 — 検証済みの値だけ。店にない物なら productTypes が空で、そのときは 0 件のまま答える。
 *
 * @param productTypes  카탈로그의 상품 종류(영어 — 이름에 그대로 들어 있다)
 * @param colorFamilies 색 계열 이름(ColorFamilies)
 * @param priceMin      상점 통화(USD), 없으면 null
 */
public record QueryUnderstanding(List<String> productTypes, List<String> colorFamilies, List<String> sizes, BigDecimal priceMin,
        BigDecimal priceMax) {

    public QueryUnderstanding {
        productTypes = productTypes == null ? List.of() : List.copyOf(productTypes);
        colorFamilies = colorFamilies == null ? List.of() : List.copyOf(colorFamilies);
        sizes = sizes == null ? List.of() : List.copyOf(sizes);
    }
}
