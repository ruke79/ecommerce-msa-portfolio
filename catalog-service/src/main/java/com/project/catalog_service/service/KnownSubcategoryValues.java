package com.project.catalog_service.service;

import java.util.List;

/**
 * 하위 카테고리에 있는 사이즈 · 색상 — **이미 계산된 값만** 읽는다(없으면 null, 기다리지 않는다). 검색이 '고른 값이 그 하위에 하나도
 * 없다' 를 DB 없이 판정한다(SearchService.filterValuesOutsideScope, 2026-12-02 운영 503). 메뉴를 만드는 쪽(SearchFilterFacets)이
 * 구현하지만 검색은 이 읽기만 안다 — 검색 결과 캐시 안에서 메뉴를 만들지 않는 규칙은 그대로(SearchFilterFacetsCacheTest).
 * [JA] サブカテゴリのサイズ · 色 — 計算済みの値だけを読む(なければ null)。検索は読むだけでメニューは作らない。
 */
public interface KnownSubcategoryValues {

    List<String> knownSubcategorySizes(long subcategoryId);

    List<String> knownSubcategoryColors(long subcategoryId);

    List<String> knownSubcategoryBrands(long subcategoryId);

    /** 상세(스타일 · 소재 · 성별 …)의 값 — 이름 없이. */
    // [JA] 詳細(スタイル · 素材 · 性別 …)の値 — 名前なしで。
    List<String> knownSubcategoryDetailValues(long subcategoryId);

    // 카테고리 전체의 같은 넷 — 하위 카테고리를 고르지 않은 검색의 0건 판정(2026-12-05 운영: 카테고리 2 · 3 에 사이즈 M 이 0개인데
    // 카테고리 16만 · 26만 상품을 끝까지 훑어 14초). 메뉴(SearchFilterFacets.attach)와 같은 캐시 키.
    // [JA] カテゴリ全体の同じ四つ — サブカテゴリなしの検索の 0 件判定。メニューと同じキャッシュキー。
    List<String> knownCategorySizes(long categoryId);

    List<String> knownCategoryColors(long categoryId);

    List<String> knownCategoryBrands(long categoryId);

    List<String> knownCategoryDetailValues(long categoryId);

    /**
     * 이름(대소문자 무시 · 앞뒤 공백 무시)으로 받은 카테고리의 번호 — 모르는 이름이면 null. 이름 표를 한 번도 읽지 못했으면
     * {@link #knownCategoryNamesLoaded()} 가 false(그때 null 은 '모름' 이 아니라 '판정 못 함'). 이름 표는 작다(카테고리 수십 개) —
     * 메뉴를 만드는 계산이 아니라 읽기다.
     * [JA] 名前で受けたカテゴリの番号 — 知らない名前なら null。表を一度も読めていなければ knownCategoryNamesLoaded() が false。
     */
    Long knownCategoryId(String name);

    boolean knownCategoryNamesLoaded();
}
