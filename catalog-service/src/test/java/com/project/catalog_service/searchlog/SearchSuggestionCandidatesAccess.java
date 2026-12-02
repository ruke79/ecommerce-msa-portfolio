package com.project.catalog_service.searchlog;

import java.util.function.Predicate;

import javax.sql.DataSource;

/** 시험용 — 다른 패키지의 시험이 package-private {@link SearchSuggestionCandidates#productMatcher} 를 부른다. [JA] テスト用 — 別パッケージのテストが package-private な {@link SearchSuggestionCandidates#productMatcher} を呼ぶ。 */
public final class SearchSuggestionCandidatesAccess {

    private SearchSuggestionCandidatesAccess() {
    }

    public static Predicate<String> productMatcher(DataSource dataSource) {
        return SearchSuggestionCandidates.productMatcher(dataSource);
    }
}
