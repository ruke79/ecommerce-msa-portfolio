package com.project.catalog_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.catalog_service.service.ReindexLock;
import com.project.catalog_service.service.SearchEngine;
import com.project.catalog_service.service.SearchEngineSelector;
import com.project.catalog_service.service.SearchFilterFacets;
import com.project.catalog_service.service.SearchService;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 엔진 고르기 · 폴백(docs/112 §7) — ES 로 고른 검색이 ES 에서 답을 못 받으면 같은 요청을 PostgreSQL 로, 응답 머리에 누가 답했는지.
 * 이것이 '언제든 비율을 올리고 내릴 수 있다' 의 근거다(색인이 없어도 · ES 가 죽어도 손님은 PostgreSQL 결과를 받는다).
 * [JA] エンジン選択 · フォールバック — ES を選んだ検索が ES から答えを得られなければ同じ要求を PostgreSQL へ、応答ヘッダーに誰が答えたか。
 */
@DisplayName("검색 엔진 폴백 — ES 가 못 맡으면 같은 요청을 PostgreSQL 로")
class SearchEngineFallbackControllerTest {

    private final SearchService search = mock(SearchService.class);
    private final SearchEngineSelector selector = mock(SearchEngineSelector.class);

    private SearchController controller() {
        SearchFilterFacets facets = mock(SearchFilterFacets.class);
        when(facets.attach(any(), any())).thenAnswer(i -> i.getArgument(0));
        return new SearchController(search, null, null, null, facets, selector, ReindexLock.LOCAL);
    }

    private static SearchResultDto result() {
        return SearchResultDto.builder().totalProducts(0).product(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0)).build();
    }

    @Test
    @DisplayName("🔴 ES 로 골랐고 ES 가 답하면 PostgreSQL 을 부르지 않는다 — X-Search-Engine: es")
    void esAnswers() {
        when(selector.select(any())).thenReturn(SearchEngine.ES);
        when(search.searchViaEs(any())).thenReturn(result());

        ResponseEntity<?> r = controller().searchProducts(mock(SearchParamsRequest.class));

        assertThat(r.getHeaders().getFirst("X-Search-Engine")).isEqualTo("es");
        verify(search, never()).searchProducts(any(), any());
    }

    @Test
    @DisplayName("🔴 ES 가 못 맡으면(null) 같은 요청을 PostgreSQL 경로로 — X-Search-Engine: postgres-fallback")
    void esFallsBack() {
        when(selector.select(any())).thenReturn(SearchEngine.ES);
        when(search.searchViaEs(any())).thenReturn(null);
        when(search.searchProducts(any(), eq(SearchEngine.POSTGRES))).thenReturn(result());

        ResponseEntity<?> r = controller().searchProducts(mock(SearchParamsRequest.class));

        assertThat(r.getHeaders().getFirst("X-Search-Engine")).isEqualTo("postgres-fallback");
        assertThat(r.getBody()).isNotNull();
        verify(search).searchProducts(any(), eq(SearchEngine.POSTGRES));
    }

    @Test
    @DisplayName("PostgreSQL 로 고르면 ES 를 부르지 않는다 — X-Search-Engine: postgres")
    void postgresSelected() {
        when(selector.select(any())).thenReturn(SearchEngine.POSTGRES);
        when(search.searchProducts(any(), eq(SearchEngine.POSTGRES))).thenReturn(result());

        ResponseEntity<?> r = controller().searchProducts(mock(SearchParamsRequest.class));

        assertThat(r.getHeaders().getFirst("X-Search-Engine")).isEqualTo("postgres");
        verify(search, never()).searchViaEs(any());
    }

    @Test
    @DisplayName("🔴 ES 가 답한 것만 0건 재시도로 넘긴다 — 다시 찾았으면 X-Search-Engine: es-understood, 아니면 es")
    void zeroHitRescueOnlyAfterEs() {
        com.project.catalog_service.understanding.ZeroHitRescue rescue = mock(com.project.catalog_service.understanding.ZeroHitRescue.class);
        SearchController c = controller();
        c.zeroHitRescue = rescue;
        SearchResultDto zero = result();
        SearchResultDto rescued = result();
        when(selector.select(any())).thenReturn(SearchEngine.ES);
        when(search.searchViaEs(any())).thenReturn(zero);
        when(rescue.rescue(any(), any())).thenReturn(rescued);
        assertThat(c.searchProducts(mock(SearchParamsRequest.class)).getHeaders().getFirst("X-Search-Engine")).isEqualTo("es-understood");
        when(rescue.rescue(any(), any())).thenReturn(zero);
        assertThat(c.searchProducts(mock(SearchParamsRequest.class)).getHeaders().getFirst("X-Search-Engine")).isEqualTo("es");

        org.mockito.Mockito.clearInvocations(rescue);
        when(search.searchViaEs(any())).thenReturn(null);
        when(search.searchProducts(any(), eq(SearchEngine.POSTGRES))).thenReturn(result());
        c.searchProducts(mock(SearchParamsRequest.class));
        verify(rescue, never()).rescue(any(), any());
    }
}
