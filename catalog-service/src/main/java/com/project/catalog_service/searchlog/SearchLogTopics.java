package com.project.catalog_service.searchlog;

/** 검색 기록 토픽 — ops/02 의 목록에도 있다(B-41, DLT 와 함께 만든다). [JA] 検索ログのトピック — ops/02 の一覧にもある。 */
public final class SearchLogTopics {

    public static final String TOPIC = "search-performed";
    public static final String GROUP = "search-log";

    private SearchLogTopics() {
    }
}
