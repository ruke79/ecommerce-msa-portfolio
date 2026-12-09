package com.project.catalog_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.catalog_service.service.SearchService;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 짧은 이름 검색어(1 ~ 2 글자)의 시간 초과는 503 이 아니라 200 · 빈 결과 · {@code searchTimedOut} — 화면은 '더 길게'.
 *
 * <p>🐛 2026-11-28 운영 HAR: 일본어 두 글자 이름 검색이 5.05초 뒤 503 두 번 — trigram 인덱스를 못 써 상품 200만을 끝까지 훑었다
 * (실습 1,000만에서 {@code 財布} 30초 넘음 · {@code シャツ} 1.7ms).
 * [JA] 短い名前検索語のタイムアウトは 503 ではなく 200 · 空 · searchTimedOut。
 */
@DisplayName("짧은 이름 검색어의 시간 초과 — 200 · 빈 결과 · searchTimedOut")
class SearchShortTermControllerTest {

    @Test
    @DisplayName("🔴 ShortTermTimeout 이면 shortTermTimedOut 의 답을 200 으로 — 메뉴는 붙인다(첫 쪽)")
    void shortTermTimeoutAnswers200() {
        SearchService search = mock(SearchService.class);
        when(search.searchProducts(any(), any())).thenThrow(new SearchService.ShortTermTimeout(new RuntimeException("57014")));
        SearchResultDto empty = SearchResultDto.builder().searchTimedOut(true).totalProducts(0)
                .product(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0)).build();
        when(search.shortTermTimedOut(any())).thenReturn(empty);
        com.project.catalog_service.service.SearchFilterFacets facets = mock(com.project.catalog_service.service.SearchFilterFacets.class);
        when(facets.attach(any(), any())).thenAnswer(i -> i.getArgument(0));
        SearchController controller = new SearchController(search, null, null, null, facets,
                mock(com.project.catalog_service.service.SearchEngineSelector.class),
                com.project.catalog_service.service.ReindexLock.LOCAL);

        ResponseEntity<?> r = controller.searchProducts(mock(SearchParamsRequest.class));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        SearchResultDto body = (SearchResultDto) r.getBody();
        assertThat(body.isSearchTimedOut()).isTrue();
        assertThat(body.getProduct().getContent()).isEmpty();
        org.mockito.Mockito.verify(facets).attach(any(), any());
    }

    private static SearchController controller(SearchService search) {
        com.project.catalog_service.service.SearchFilterFacets facets = mock(com.project.catalog_service.service.SearchFilterFacets.class);
        when(facets.attach(any(), any())).thenAnswer(i -> i.getArgument(0));
        return new SearchController(search, null, null, null, facets,
                mock(com.project.catalog_service.service.SearchEngineSelector.class),
                com.project.catalog_service.service.ReindexLock.LOCAL);
    }

    /**
     * 🐛 2026-12-05 운영 PostgreSQL 최종 측정(docs/111 §3): 좁은 가격 띠 20줄 중 19줄 · 이름 0건 첫 요청 셋이 5초 503 — 손님에게는 오류 화면.
     * 검색 상한을 넘은 질의는 200 · 빈 결과 · {@code too_slow}. 시간 초과가 아닌 예외는 그대로 던진다(500 · 다른 처리기).
     * [JA] 🐛 2026-12-05 本番 PostgreSQL 最終計測(docs/111 §3): 狭い価格帯 20 行中 19 行 · 名前 0 件の初回リクエスト 3 つが 5 秒 503 — 客にはエラー画面。
     *      検索上限を超えたクエリは 200 · 空の結果 · {@code too_slow}。時間超過でない例外はそのまま投げる(500 · 別のハンドラ)。
     */
    @Test
    @DisplayName("🔴 검색 상한(5초)을 넘으면 503 이 아니라 200 · timedOut 의 답(too_slow) — 다른 예외는 그대로")
    void queryTimeoutAnswers200() {
        SearchService search = mock(SearchService.class);
        when(search.searchProducts(any(), any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("x",
                new java.sql.SQLException("canceling statement due to statement timeout", "57014")));
        SearchResultDto empty = SearchResultDto.builder().searchTimedOut(true).timeoutReason("too_slow").totalProducts(0)
                .product(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0)).build();
        when(search.timedOut(any())).thenReturn(empty);

        ResponseEntity<?> r = controller(search).searchProducts(mock(SearchParamsRequest.class));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        SearchResultDto body = (SearchResultDto) r.getBody();
        assertThat(body.isSearchTimedOut()).isTrue();
        assertThat(body.getTimeoutReason()).isEqualTo("too_slow");

        SearchService broken = mock(SearchService.class);
        when(broken.searchProducts(any(), any())).thenThrow(new org.springframework.dao.DataIntegrityViolationException("not a timeout"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller(broken).searchProducts(mock(SearchParamsRequest.class)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        org.mockito.Mockito.verify(broken, org.mockito.Mockito.never()).timedOut(any());
    }

    /**
     * 죽은 연결(소켓 읽기 상한 — 취소의 답도 오지 않았다)은 '조건이 무겁다' 가 아니라 인프라 장애 — 200 '찾지 못함' 이 아니라 503 처리기로.
     * 🐛 2026-12-06 첫 판(`8edb5e87c`)은 이것까지 200 으로 바꿔 CI 의 `SearchDeadConnectionIntegrationTest` 가 실패했다.
     * [JA] 死んだ接続(ソケット読み取り上限)はインフラ障害 — 200 ではなく 503 のハンドラーへ。
     */
    @Test
    @DisplayName("🔴 소켓 읽기 상한(죽은 연결)은 200 '찾지 못함' 이 아니다 — 예외 그대로(처리기가 503)")
    void deadConnectionStays503() {
        SearchService search = mock(SearchService.class);
        when(search.searchProducts(any(), any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("io",
                new java.sql.SQLException("An I/O error occurred", "08006", new java.net.SocketTimeoutException("Read timed out"))));
        SearchController c = controller(search);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> c.searchProducts(mock(SearchParamsRequest.class)))
                .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        org.mockito.Mockito.verify(search, org.mockito.Mockito.never()).timedOut(any());
        assertThat(c.searchTimedOut(new org.springframework.dao.DataAccessResourceFailureException("io",
                new java.net.SocketTimeoutException("Read timed out"))).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
