package com.project.catalog_service.service;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.FetchSourceFilter;
import org.springframework.stereotype.Service;


import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 상품 텍스트 검색의 Elasticsearch 경로 (docs/07 R-C1).
 *
 * search.engine=es 일 때만 빈이 생성된다(기본은 postgres — 기존 LIKE 경로 유지).
 * 패턴: "ES 로 관련도 검색 → productId 목록 → Postgres 에서 상세/파셋 하이드레이션".
 * SearchService 가 이 목록을 IN 조건으로 사용하므로 응답 형태(SearchResultDto)는 변하지 않고,
 * 선행 와일드카드 LIKE 풀스캔(docs/06 CAT-1)만 관련도 기반 전문 검색으로 대체된다.
 *
 * 대상 인덱스는 배치가 롤오버하는 alias(product-alias)이며, 필드는 ProductDocument 의
 * 한/영/일 멀티필드(nori·standard·kuromoji — 배치의 명시적 매핑 생성으로 실제 적용됨)를 사용한다.
 *
 * <p>[JA] 商品テキスト検索の Elasticsearch 経路(docs/07 R-C1)。
 * search.engine=es のときだけ Bean が作られる(デフォルトは postgres — 既存の LIKE 経路を維持)。
 * パターン: 「ES で関連度検索 → productId 一覧 → Postgres で詳細/ファセットのハイドレーション」。
 * SearchService がこの一覧を IN 条件に使うのでレスポンスの形(SearchResultDto)は変わらず、前方ワイルドカード LIKE のフルスキャン(docs/06 CAT-1)だけが
 * 関連度ベースの全文検索に置き換わる。
 * 対象インデックスはバッチがロールオーバーするエイリアス(product-alias)で、フィールドは ProductDocument の
 * 韓/英/日マルチフィールド(nori・standard・kuromoji — バッチの明示的なマッピング生成で実際に適用される)を使う。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "search.engine", havingValue = "es")
@RequiredArgsConstructor
public class EsProductSearchService {

    private final ElasticsearchOperations elasticsearchOperations;

    /**
     * ES 이름 검색 한 번의 시간 — {@code catalog_search_es_seconds}(outcome = success · error). 부하 중 ES 가 느려지는지를 이것으로 본다.
     * 🐛 2026-11-24: 부하 중 name_search p99 3.2초의 몫을 ES · SQL · 격벽 대기로 나눌 숫자가 없었다.
     * [JA] ES 名前検索一回の時間 — 負荷中に ES が遅くなるかをこれで見る。
     */
    private final MeterRegistry meterRegistry;

    @Value("${elasticsearch.alias.name.product:product-alias}")
    private String productAliasName;

    /**
     * 검색어에 매칭되는 productId 목록을 관련도 순으로 반환한다.
     * 실패 시 예외를 그대로 던진다 — 폴백(기존 LIKE 경로) 판단은 호출자(SearchService)가 한다.
     *
     * <p>[JA] 検索語にマッチする productId 一覧を関連度順に返す。
     * 失敗時は例外をそのまま投げる — フォールバック(既存の LIKE 経路)の判断は呼び出し元(SearchService)が行う。
     */
    public List<Long> searchProductIds(String term, int limit) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "error";
        try {
            List<Long> ids = query(term, limit);
            outcome = "success";
            return ids;
        } finally {
            sample.stop(Timer.builder("catalog.search.es")
                    .description("ES 이름 검색 한 번(후보 productId) — 격벽 · 트랜잭션 밖")
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }

    /** 검색하는 필드와 무게 — 이름 3 · 브랜드 2 · 설명 1. [JA] 検索するフィールドと重み。 */
    static final List<String> SEARCH_FIELDS = List.of(
            "name^3", "name.english^3", "name.japanese^3",
            "brand^2", "brand.english^2", "brand.japanese^2",
            "description", "description.english", "description.japanese");

    private List<Long> query(String term, int limit) {
        NativeQuery query = NativeQuery.builder()
                // 🐛 2026-11-25 운영: 뜻 없는 검색어 'fっdっfcdsw' 에도 상품이 나왔다 — multi_match 기본값은 낱말 사이 OR 라, 분석기가
                //    쪼갠 한 글자 조각('f' · 'd') 하나가 설명 어딘가에 있으면 결과에 들어갔다. 이제 낱말이 **모두** 맞아야 하고(AND),
                //    이름 · 브랜드 · 설명을 한 덩어리로 본다(cross_fields — 'NorthPeak Jacket' 처럼 브랜드와 이름에 나뉜 낱말도 찾는다).
                //    무게는 이름 3 · 브랜드 2 · 설명 1 — 설명에만 있는 낱말이 이름에 있는 것보다 앞서지 않게.
                // [JA] 本番で意味のない検索語にも商品が出た — multi_match の既定は語の間 OR で、一文字の断片一つが説明のどこかにあれば
                //      ヒットしていた。今は語がすべて合う必要があり(AND)、名前 · ブランド · 説明を一まとまりで見る(cross_fields)。
                .withQuery(q -> q.multiMatch(m -> m
                        .query(term)
                        .type(co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType.CrossFields)
                        .operator(co.elastic.clients.elasticsearch._types.query_dsl.Operator.And)
                        .fields(SEARCH_FIELDS)))
                .withPageable(PageRequest.of(0, limit))
                // 쓰는 것은 productId 하나 — 그것만 받고(문서 전체는 SKU · 사이즈 · 하위 분류 중첩까지 1,000건에 750KB), 전체 건수도 세지 않는다.
                // 🐛 2026-11-23 · 24 실습(상품 1,000만): 실습 색인의 createdAt 이 날짜만('2025-08-24')이라 문서 전체를 ProductDocument
                //    (LocalDateTime)로 바꾸다 'Unable to convert value' — **모든 ES 이름 검색이 실패해 PostgreSQL LIKE 로 폴백**했다(부하 없이
                //    0.5초, 이름 검색 비율 0.2 에서 browse 천장이 첫 계단에서 멈춤). 11-23 의 첫 고침 FetchSourceFilter(true, {productId}, null) 은
                //    효과가 없었다 — Spring Data ES 5.5 는 fetchSource 가 있으면 그것만 보내고 includes 를 버린다(RequestConverter.getSourceConfig).
                //    fetchSource 는 비우고, 받는 타입도 productId 하나뿐인 ProductIdHit(ProductDocument 는 productId 만으로 만들 수 없다).
                // [JA] 実習の索引は createdAt が日付だけで、文書全体の変換が失敗し ES 名前検索がすべて LIKE にフォールバックしていた。
                //      fetchSource を渡すと includes が捨てられる — fetchSource は空に、受け取る型も productId だけの ProductIdHit に。
                .withSourceFilter(new FetchSourceFilter(null, new String[] { "productId" }, null))
                .withTrackTotalHits(false)
                .build();

        // ProductDocument 로 받지 않는다 — productId 만 온 문서로는 만들 수 없다(rating · shipping 이 기본형 float, 생성자에 null).
        // [JA] ProductDocument では受けない — productId だけの文書からは作れない(float のプリミティブに null)。
        SearchHits<ProductIdHit> hits = elasticsearchOperations.search(
                query, ProductIdHit.class, IndexCoordinates.of(productAliasName));

        return hits.getSearchHits().stream()
                .map(hit -> hit.getContent().getProductId())
                .filter(Objects::nonNull)
                .map(Long::valueOf)
                .collect(Collectors.toList());
    }

    /** 이름 검색이 받는 유일한 필드 — 색인의 다른 필드(날짜 형식 · 중첩)를 읽지 않는다. [JA] 名前検索が受け取る唯一のフィールド — 索引の他のフィールド(日付形式 · ネスト)は読まない。 */
    static final class ProductIdHit {
        @org.springframework.data.annotation.Id
        private String productId;

        ProductIdHit() {
        }

        ProductIdHit(String productId) {
            this.productId = productId;
        }

        String getProductId() {
            return productId;
        }
    }
}
