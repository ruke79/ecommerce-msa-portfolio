package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

@DisplayName("제안 후보 — 금칙어 · 짧은 검색어 · 상품 없는 검색어는 빠진다(화면의 결과 수는 믿지 않는다)")
class SearchSuggestionCandidatesTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC);
    private final SearchLogStore store = mock(SearchLogStore.class);

    private SearchSuggestionCandidates candidates(Set<String> withProducts) {
        return new SearchSuggestionCandidates(store, new SearchBlocklist(store, CLOCK), withProducts::contains, 5, CLOCK);
    }

    @Test
    @DisplayName("출처 조건은 저장소에 넘기고, 금칙어 포함 · 2글자 · 서버가 찾아 0건인 검색어는 뺀다")
    void filters() {
        when(store.popular(eq(LocalDate.parse("2026-10-30")), eq(5), anyInt())).thenReturn(List.of(
                new SearchLogStore.Popular("red dress", 40, 9),
                new SearchLogStore.Popular("buy spamword now", 30, 8),
                new SearchLogStore.Popular("ab", 20, 7),
                new SearchLogStore.Popular("zzqqxx fake", 15, 6),
                new SearchLogStore.Popular("wool coat", 10, 5)));
        when(store.blockedTerms()).thenReturn(List.of("SpamWord"));
        assertThat(candidates(Set.of("red dress", "buy spamword now", "ab", "wool coat")).candidates(30, 10))
                .extracting(SearchSuggestionCandidates.Candidate::term).containsExactly("red dress", "wool coat");
    }

    @Test
    @DisplayName("limit 까지만")
    void limit() {
        when(store.popular(any(), anyInt(), anyInt())).thenReturn(List.of(
                new SearchLogStore.Popular("red dress", 40, 9), new SearchLogStore.Popular("wool coat", 10, 5)));
        when(store.blockedTerms()).thenReturn(List.of());
        assertThat(candidates(Set.of("red dress", "wool coat")).candidates(30, 1)).hasSize(1);
    }

    @Test
    @DisplayName("금칙어를 읽지 못하면 빈 목록으로 넘어가지 않고 실패한다 — 걸러지지 않은 제안이 나가지 않게")
    void blocklistFailureFails() {
        when(store.popular(any(), anyInt(), anyInt())).thenReturn(List.of(new SearchLogStore.Popular("red dress", 40, 9)));
        when(store.blockedTerms()).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(() -> candidates(Set.of("red dress")).candidates(30, 10))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }
}
