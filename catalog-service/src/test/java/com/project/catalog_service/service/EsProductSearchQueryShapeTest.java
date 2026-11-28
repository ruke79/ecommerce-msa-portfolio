package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.Query;
import org.springframework.data.elasticsearch.core.query.SourceFilter;
import org.springframework.test.util.ReflectionTestUtils;


/**
 * 이름 검색이 ES 에 묻는 모양 — productId 만 받고 전체 건수를 세지 않는다.
 *
 * <p>🐛 2026-11-23 · 24 실습(상품 1,000만): 문서 전체를 ProductDocument 로 바꾸다 날짜만 있는 createdAt 에서 실패해
 * 이름 검색이 모두 LIKE 로 폴백했다. 11-23 의 첫 고침은 fetchSource=true 라 includes 가 버려져 효과가 없었다 — 실제 ES 로 보는 쪽은
 * {@code EsProductSearchServiceIntegrationTest}(컨테이너).
 * [JA] 名前検索が ES に問う形 — productId だけを受け取り、総件数を数えない。
 */
@DisplayName("ES 이름 검색 — 질의 모양")
class EsProductSearchQueryShapeTest {

    @Test
    @DisplayName("🔴 _source 는 productId 만 · track_total_hits 끔 · 후보 수는 limit — 문서 전체를 받으면 1,000건 변환에 0.5초")
    @SuppressWarnings("unchecked")
    void fetchesOnlyProductIds() {
        ElasticsearchOperations ops = mock(ElasticsearchOperations.class);
        SearchHits<EsProductSearchService.ProductIdHit> hits = mock(SearchHits.class);
        SearchHit<EsProductSearchService.ProductIdHit> hit = mock(SearchHit.class);
        EsProductSearchService.ProductIdHit doc = new EsProductSearchService.ProductIdHit("42");
        when(hit.getContent()).thenReturn(doc);
        when(hits.getSearchHits()).thenReturn(List.of(hit));
        when(ops.search(any(Query.class), eq(EsProductSearchService.ProductIdHit.class), any(IndexCoordinates.class))).thenReturn(hits);

        EsProductSearchService service = new EsProductSearchService(ops, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        ReflectionTestUtils.setField(service, "productAliasName", "product-alias");

        assertThat(service.searchProductIds("Sofa", 1000)).containsExactly(42L);

        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<IndexCoordinates> index = ArgumentCaptor.forClass(IndexCoordinates.class);
        verify(ops).search(query.capture(), eq(EsProductSearchService.ProductIdHit.class), index.capture());

        assertThat(index.getValue().getIndexName()).isEqualTo("product-alias");
        SourceFilter source = query.getValue().getSourceFilter();
        assertThat(source).as("문서 전체를 받지 않는다").isNotNull();
        assertThat(source.getIncludes()).containsExactly("productId");
        // fetchSource 가 있으면 Spring Data ES 5.5 는 includes 를 버린다(RequestConverter.getSourceConfig) — 비어 있어야 한다
        // [JA] fetchSource があると Spring Data ES 5.5 は includes を捨てる(RequestConverter.getSourceConfig) — 空でなければならない
        assertThat(source.fetchSource()).as("fetchSource 를 주면 includes 가 무시돼 문서 전체가 온다").isNull();
        assertThat(query.getValue().getTrackTotalHits()).as("전체 건수는 쓰지 않는다").isFalse();
        assertThat(query.getValue().getPageable().getPageSize()).isEqualTo(1000);
    }
}
