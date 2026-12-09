package com.project.catalog_service.service;

/**
 * 텍스트 검색을 무엇으로 하는가. 검색 결과 캐시 키의 일부다 — 같은 검색어라도 엔진이 다르면 결과가 다르다(docs/74).
 *
 * <p>[JA] テキスト検索を何で行うか。検索結果キャッシュのキーの一部である — 同じ検索語でもエンジンが違えば結果が違う(docs/74)。
 */
public enum SearchEngine {
    /** PostgreSQL 경로(이름 LIKE · 필터 키 · 결과 캐시). ES 가 없는 배포의 유일한 경로 · ES 의 폴백. */
    // [JA] PostgreSQL 経路(名前 LIKE · フィルターキー · 結果キャッシュ)。ES のない配備の唯一の経路 · ES のフォールバック。
    POSTGRES,
    /** ES 검색(docs/112) — 조건 · 순서 · 쪽을 ES 에서, 카드는 기본 키로. ES 가 맡지 못하면 그 요청은 POSTGRES 경로로 폴백한다. */
    // [JA] ES 検索(docs/112)— 条件 · 順序 · ページを ES で、カードは主キーで。ES が受け持てなければそのリクエストは POSTGRES 経路へフォールバックする。
    ES
}
