package com.project.catalog_service.service;

import java.util.List;

/**
 * 하위 카테고리에 있는 사이즈 · 색상 — **이미 계산된 값만** 읽는다(없으면 null, 기다리지 않는다). 검색이 '고른 값이 그 하위에 하나도
 * 없다' 를 DB 없이 판정한다(SearchService.skuValuesOutsideSubcategory, 2026-12-02 운영 503). 메뉴를 만드는 쪽(SearchFilterFacets)이
 * 구현하지만 검색은 이 읽기만 안다 — 검색 결과 캐시 안에서 메뉴를 만들지 않는 규칙은 그대로(SearchFilterFacetsCacheTest).
 * [JA] サブカテゴリのサイズ · 色 — 計算済みの値だけを読む(なければ null)。検索は読むだけでメニューは作らない。
 */
public interface KnownSubcategoryValues {

    List<String> knownSubcategorySizes(long subcategoryId);

    List<String> knownSubcategoryColors(long subcategoryId);

    List<String> knownSubcategoryBrands(long subcategoryId);

    /** 상세(스타일 · 소재 · 성별 …)의 값 — 이름 없이. */
    List<String> knownSubcategoryDetailValues(long subcategoryId);
}
