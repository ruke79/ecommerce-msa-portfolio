package com.project.catalog_service.repository.elasticsearch;

import com.project.catalog_service.document.ProductDocument;
import org.springframework.data.elasticsearch.repository.ElasticsearchRepository;

/**
 * 색인 문서 저장소 — 지금은 배치 설정이 받아 둘 뿐 읽지 않는다(색인 쓰기는 ElasticsearchOperations · ProductIndexService).
 *
 * <p>⚠️ 문서를 {@link ProductDocument} 전체로 <b>읽는</b> 조회 메서드를 더하지 않는다. 자정에 만든 상품은 색인의 {@code createdAt} 이 날짜만
 * ('2025-08-24' — {@code @Field(type = Date)} 의 기본 형식이 시각을 생략)이라 {@code LocalDateTime} 으로 바꾸다 실패한다 — 2026-11-24
 * 실습에서 ES 이름 검색이 늘 이것으로 실패해 PostgreSQL LIKE 로 폴백했다(docs/91 §4-1-1 ③). 필요한 필드만 받는 타입으로 읽는다
 * ({@code EsProductSearchService.ProductIdHit} 처럼). 2026-11-25 부르는 곳 없는 {@code findByBrand} · {@code findByCategory} 를 지웠다.
 *
 * <p>[JA] 文書を ProductDocument 全体で読む照会メソッドを足さない — 深夜 0 時に作った商品は createdAt が日付だけで LocalDateTime への変換に
 *      失敗する。必要なフィールドだけの型で読む。呼ぶ所のない findByBrand · findByCategory は削除した。
 */
public interface ProductDocumentRepository extends ElasticsearchRepository<ProductDocument, String> {
}
