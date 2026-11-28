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
        SearchController controller = new SearchController(search, null, null, null, null, facets,
                mock(com.project.catalog_service.service.SearchEngineSelector.class),
                com.project.catalog_service.service.ReindexLock.LOCAL);

        ResponseEntity<?> r = controller.searchProducts(mock(SearchParamsRequest.class));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        SearchResultDto body = (SearchResultDto) r.getBody();
        assertThat(body.isSearchTimedOut()).isTrue();
        assertThat(body.getProduct().getContent()).isEmpty();
        org.mockito.Mockito.verify(facets).attach(any(), any());
    }
}
