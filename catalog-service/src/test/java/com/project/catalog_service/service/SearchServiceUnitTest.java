package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.catalog_service.repository.jpa.data.ProductDetailsRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.repository.jpa.data.ProductSkuRepository;
import com.project.catalog_service.repository.jpa.data.SubcategoryRepository;
import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.querydsl.jpa.impl.JPAQuery;
import com.querydsl.jpa.impl.JPAQueryFactory;

/**
 * 검색 파라미터 방어 로직 회귀 테스트 (docs/06 CAT-3, CAT-4).
 *
 * 기존 버그:
 *  - page=0(기본값)일 때 PageRequest.of(-1, ...) → IllegalArgumentException(500)
 *  - pageSize 무제한 → deep pagination/대량 조회 DoS
 *  - category에 이름(문자열)이 오면 Long.parseLong → NumberFormatException(500)
 * <p>[JA] 検索パラメータ防御ロジックの回帰テスト(docs/06 CAT-3, CAT-4)。
 * 既存バグ:
 * - page=0(デフォルト)のとき PageRequest.of(-1, ...) → IllegalArgumentException(500)
 * - pageSize 無制限 → deep pagination/大量照会による DoS
 * - category に名前(文字列)が来ると Long.parseLong → NumberFormatException(500)
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SearchServiceUnitTest {

    @Mock CategoryRepository categoryRepository;
    @Mock SubcategoryRepository subCategoryRepository;
    @Mock ProductRepository productRepository;
    @Mock ProductSkuRepository productSkuRepository;
    @Mock ProductDetailsRepository productDetailsRepository;
    @Mock JPAQueryFactory queryFactory;
    EventPricing eventPricing;

    SearchService service;

    @SuppressWarnings("rawtypes")
    JPAQuery countQuery;
    @SuppressWarnings("rawtypes")
    JPAQuery listQuery;

    /** SearchParamsRequest 는 protected 기본 생성자만 있어 테스트용 하위 클래스로 생성한다. */
    // [JA] SearchParamsRequest には protected のデフォルトコンストラクタしかないため、テスト用サブクラスで生成する。
    static class TestParams extends SearchParamsRequest {
        TestParams() { super(); }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @BeforeEach
    void setUp() {
        eventPricing = mock(EventPricing.class);
        // 기획전이 없으면 상시 할인 그대로 — 실제 EventPricing.effectiveDiscount 와 같은 규칙.
        // [JA] 企画展がなければ常時割引そのまま — 実際の EventPricing.effectiveDiscount と同じ規則。
        when(eventPricing.effectiveDiscount(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(i -> i.getArgument(1));
        // 필터 메뉴는 이 계산 밖이다(SearchFilterFacets.attach — 컨트롤러가 붙인다).
        // [JA] フィルタメニューはこの計算の外である(SearchFilterFacets.attach — コントローラが付ける)。
        service = new SearchService(categoryRepository, subCategoryRepository,
                productRepository, productSkuRepository, queryFactory, eventPricing, SearchBulkheadTest.direct());

        // querydsl 체이닝(빌더 패턴)은 RETURNS_SELF 로 체인을 그대로 흘려보낸다.
        // [JA] querydsl のチェーン(ビルダーパターン)は RETURNS_SELF でチェーンをそのまま流す。
        countQuery = mock(JPAQuery.class, withSettings().defaultAnswer(Answers.RETURNS_SELF));
        when(countQuery.fetchOne()).thenReturn(0L);
        // 먼저 읽기(이름 · 브랜드 · 상세 필터 — select(productId) … limit)는 기본으로 '많다' — 평소 목록 질의(listQuery)로 간다.
        // 먼저 읽은 목록으로 자르는 길은 컨테이너 시험(SearchFilterProbeTest · SearchNameI18nTest)이 본다.
        // 브랜드 출발(BRAND_DRIVER_LIMIT 5,000)도 넘는 수 — 흔한 브랜드 · 맞는 것이 많은 검색으로 본다.
        // [JA] 先読み(名前 · ブランド · 詳細フィルタ — select(productId) … limit)は既定で「多い」 — 通常の一覧クエリ(listQuery)へ行く。
        //      先読みした一覧で切る経路はコンテナ試験(SearchFilterProbeTest · SearchNameI18nTest)が見る。
        //      ブランド出発(BRAND_DRIVER_LIMIT 5,000)も超える数 — ありふれたブランド · ヒットが多い検索と見る。
        when(countQuery.fetch()).thenReturn(java.util.stream.LongStream.rangeClosed(1, 5001).boxed().map(Object.class::cast).toList());
        listQuery = mock(JPAQuery.class, withSettings().defaultAnswer(Answers.RETURNS_SELF));
        when(listQuery.fetch()).thenReturn(Collections.emptyList());

        when(queryFactory.select(any(com.querydsl.core.types.Expression.class))).thenReturn(countQuery);
        when(queryFactory.selectFrom(any())).thenReturn(listQuery);

        when(eventPricing.rules()).thenReturn(new EventPricing.Rules(java.util.Map.of(), java.util.Map.of()));
        when(categoryRepository.findAll()).thenReturn(Collections.emptyList());
        when(subCategoryRepository.findAll()).thenReturn(Collections.emptyList());
    }

    // ── 짧은 이름 검색어(2026-11-28 운영 HAR: 일본어 두 글자가 5초 뒤 503) ─────────────────────────────
    // [JA] 短い名前検索語(2026-11-28 本番の HAR: 日本語二文字が 5 秒後に 503)

    @Test
    @DisplayName("🔴 짧은 이름 검색어 판정 — 정규화 뒤 글자 · 숫자가 세 개 이어진 곳이 없으면 짧다(trigram 인덱스를 못 쓴다)")
    void shortNameTermRule() {
        assertThat(SearchService.shortNameTerm("財布")).isTrue();
        assertThat(SearchService.shortNameTerm("靴")).isTrue();
        assertThat(SearchService.shortNameTerm("ab")).isTrue();
        assertThat(SearchService.shortNameTerm("a b c")).as("한 글자씩 떨어져 있으면 묶음이 없다").isTrue();
        assertThat(SearchService.shortNameTerm("ｼｬ")).as("반각 카나 둘 — NFKC 뒤에도 두 글자").isTrue();
        assertThat(SearchService.shortNameTerm("シャツ")).isFalse();
        assertThat(SearchService.shortNameTerm("wool")).isFalse();
        assertThat(SearchService.shortNameTerm("ＴＳＨ")).as("전각 영문 셋 — NFKC 뒤 tsh").isFalse();
        assertThat(SearchService.shortNameTerm("財布 wool")).as("한 곳이라도 세 글자면 인덱스가 거른다").isFalse();
        assertThat(SearchService.shortNameTerm("  ")).isFalse();
        assertThat(SearchService.shortNameTerm(null)).isFalse();
    }

    /** 짧은 검색어 몫과 보통 몫을 따로 세는 격벽 — 어느 시간 상한으로 돌았는지 본다. [JA] 短い検索語の分と普通の分を別に数える隔壁 — どの時間上限で回ったかを見る。 */
    private SearchBulkheadTest.CountingTransactions normalTx;
    private SearchBulkheadTest.CountingTransactions shortTx;

    private void serviceWithTwoBudgets() {
        normalTx = new SearchBulkheadTest.CountingTransactions();
        shortTx = new SearchBulkheadTest.CountingTransactions();
        SearchBulkhead bulkhead = new SearchBulkhead(normalTx, shortTx, 1_000, 1_000, java.time.Duration.ZERO,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        service = new SearchService(categoryRepository, subCategoryRepository,
                productRepository, productSkuRepository, queryFactory, eventPricing, bulkhead);
    }

    private TestParams nameSearch(String term) {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setSearch(term);
        return params;
    }

    @Test
    @DisplayName("🔴 짧은 이름 검색어는 짧은 시간 상한으로, 세 글자 이상 · 이름 검색 아님은 보통 상한으로")
    void shortNameTermUsesShortBudget() {
        serviceWithTwoBudgets();
        service.searchProducts(nameSearch("財布"), SearchEngine.POSTGRES);
        assertThat(List.of(shortTx.opened.get(), normalTx.opened.get())).as("財布").containsExactly(1, 0);

        service.searchProducts(nameSearch("シャツ"), SearchEngine.POSTGRES);
        TestParams category = new TestParams();
        category.setPage(1);
        category.setPageSize(10);
        category.setCategory("3");
        service.searchProducts(category, SearchEngine.POSTGRES);
        assertThat(List.of(shortTx.opened.get(), normalTx.opened.get())).as("シャツ · 카테고리").containsExactly(1, 2);
    }

    @Test
    @DisplayName("🔴 짧은 검색어가 상한을 넘으면 ShortTermTimeout(컨트롤러가 200 · 빈 결과) — 긴 검색어의 시간 초과는 그대로(503)")
    void shortNameTermTimeoutIsNotA503() {
        serviceWithTwoBudgets();
        when(listQuery.fetch()).thenThrow(new org.springframework.dao.QueryTimeoutException("57014"));
        // 이름 검색은 먼저 순서 없이 읽는다(probeNameMatches) — 그 질의가 시간 상한에 걸린다
        // [JA] 名前検索はまず順序なしで読む(probeNameMatches) — そのクエリが時間上限にかかる
        when(countQuery.fetch()).thenThrow(new org.springframework.dao.QueryTimeoutException("57014"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.searchProducts(nameSearch("財布"), SearchEngine.POSTGRES))
                .isInstanceOf(SearchService.ShortTermTimeout.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.searchProducts(nameSearch("シャツ"), SearchEngine.POSTGRES))
                .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);
    }

    @Test
    @DisplayName("시간 초과의 답 — 상품 없음 · searchTimedOut · 첫 쪽이면 카테고리 메뉴는 그대로")
    void shortTermTimedOutResult() {
        TestParams params = nameSearch("財布");
        params.setIncludeFilters(true);
        com.project.catalog_service.model.Category shoes = mock(com.project.catalog_service.model.Category.class);
        when(shoes.getCategoryId()).thenReturn(3L);
        when(categoryRepository.findAll()).thenReturn(List.of(shoes));
        SearchResultDto r = service.shortTermTimedOut(params);
        assertThat(r.isSearchTimedOut()).isTrue();
        assertThat(r.getProduct().getContent()).isEmpty();
        assertThat(r.getTotalProducts()).isZero();
        assertThat(r.getCategories()).hasSize(1);
        assertThat(r.getColors()).isEmpty();
    }

    @Test
    @DisplayName("🔴 시간 초과의 까닭과 계수기 — 짧은 검색어는 short_term · 검색 상한은 too_slow(503 이 200 이 되어 SLO 의 5xx 에서 빠진 몫)")
    void timedOutReasonAndCounter() {
        TestParams params = nameSearch("財布");
        java.util.function.ToDoubleFunction<String> count = reason -> io.micrometer.core.instrument.Metrics.globalRegistry
                .find(SearchService.TIMED_OUT_METRIC).tag("reason", reason).counters().stream().mapToDouble(c -> c.count()).sum();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try {
            double slow = count.applyAsDouble("too_slow");
            double shortTerm = count.applyAsDouble("short_term");
            assertThat(service.timedOut(params).getTimeoutReason()).isEqualTo("too_slow");
            assertThat(service.shortTermTimedOut(params).getTimeoutReason()).isEqualTo("short_term");
            assertThat(count.applyAsDouble("too_slow")).isEqualTo(slow + 1);
            assertThat(count.applyAsDouble("short_term")).isEqualTo(shortTerm + 1);
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
        }
    }

    @Test
    @DisplayName("page=0/pageSize=0 기본 요청이 500 없이 안전한 기본값(offset 0, 한 쪽 20 + 다음 쪽 확인 1)으로 클램프된다")
    void defaultPageParams_areClamped() {
        TestParams params = new TestParams(); // page=0, pageSize=0

        assertThatCode(() -> service.searchProducts(params, SearchEngine.POSTGRES)).doesNotThrowAnyException();

        verify(listQuery).offset(0L);
        verify(listQuery).limit(21L);
    }

    @Test
    @DisplayName("pageSize 폭주(99999)는 상한 100으로 클램프된다 (deep pagination DoS 방지)")
    void oversizedPageSize_isCapped() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(99999);

        service.searchProducts(params, SearchEngine.POSTGRES);

        verify(listQuery).limit(101L);
    }

    @Test
    @DisplayName("category에 이름(문자열)이 와도 NumberFormatException 없이 이름 검색 경로를 탄다")
    void categoryByName_doesNotThrow() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setCategory("shoes");

        assertThatCode(() -> service.searchProducts(params, SearchEngine.POSTGRES)).doesNotThrowAnyException();
        // 🔴 메뉴 질의는 캐시된 이 계산 안에서 돌지 않는다 — 1,000만 상품에서 1분 넘는 질의가 검색 응답 · 커넥션을 붙잡았다(2026-10-20)
        // [JA] 🔴 メニュークエリはキャッシュされたこの計算の中では走らない — 1,000 万商品で 1 分を超えるクエリが検索応答・コネクションを掴んでいた(2026-10-20)
        verify(productRepository, org.mockito.Mockito.never()).findAllDistinctBrands();
        verify(productSkuRepository, org.mockito.Mockito.never()).findAllSizes();
    }

    // ── ES 경로(docs/112) ─────────────────────────────────────────────────────────────────────────────
    // [JA] ── ES 経路(docs/112) ──

    private com.project.catalog_service.search.EsCatalogSearch esReturning(List<Long> ids, boolean more) {
        com.project.catalog_service.search.EsCatalogSearch es = mock(com.project.catalog_service.search.EsCatalogSearch.class);
        when(es.page(any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new com.project.catalog_service.search.EsCatalogSearch.PageIds(ids, more));
        return es;
    }

    private static com.project.catalog_service.model.Product product(long id) {
        com.project.catalog_service.model.Product p = mock(com.project.catalog_service.model.Product.class);
        when(p.getProductId()).thenReturn(id);
        return p;
    }

    @Test
    @DisplayName("🔴 ES 경로 — ES 가 준 순서 그대로 카드(기본 키로 읽은 순서와 무관), 쪽 + 1 로 '더 있음', 첫 쪽이면 메뉴 틀")
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void esPathKeepsEsOrder() {
        service.esCatalogSearch = esReturning(List.of(3L, 1L, 2L), true);
        List<com.project.catalog_service.model.Product> byPk = List.of(product(1L), product(2L), product(3L));
        when(listQuery.fetch()).thenReturn((List) byPk);
        when(eventPricing.apply(org.mockito.ArgumentMatchers.anyList())).thenAnswer(i -> i.getArgument(0));
        TestParams params = nameSearch("sofa");
        params.setIncludeFilters(true);

        SearchResultDto r = service.searchViaEs(params);

        assertThat(r).isNotNull();
        assertThat(r.getProduct().getContent()).extracting(com.project.common.dto.ProductDto::getId)
                .as("ES 순서 그대로 — 기본 키 읽기의 순서(1 · 2 · 3)가 아니다").containsExactly("3", "1", "2");
        assertThat(r.getTotalProducts()).as("한 쪽 + 1 — 더 있다").isEqualTo(4);
        assertThat(r.getCategories()).isNotNull();
        org.mockito.Mockito.verify(service.esCatalogSearch).page(any(), org.mockito.ArgumentMatchers.eq(0),
                org.mockito.ArgumentMatchers.eq(10));
    }

    @Test
    @DisplayName("🔴 ES 는 격벽 자리 · 트랜잭션(= DB 커넥션) 밖에서 부른다 — 쥔 채 ES 를 기다리면 다른 검색 · home 까지 막힌다")
    void esIsCalledOutsideBulkheadAndTransaction() {
        // 🐛 2026-11-24 실습(상품 1,000만): ES 를 자리와 커넥션을 쥔 채 불러 첫 계단부터 격벽 거절 561 · 게이트웨이 fallback 619.
        // [JA] ES は隔壁の席 · トランザクションの外で呼ぶ。
        java.util.concurrent.atomic.AtomicBoolean inTransaction = new java.util.concurrent.atomic.AtomicBoolean();
        org.springframework.transaction.support.TransactionOperations tx =
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
                        inTransaction.set(true);
                        try {
                            return action.doInTransaction(null);
                        } finally {
                            inTransaction.set(false);
                        }
                    }
                };
        SearchBulkhead bulkhead = new SearchBulkhead(tx, 1, 1, java.time.Duration.ZERO,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        service = new SearchService(categoryRepository, subCategoryRepository,
                productRepository, productSkuRepository, queryFactory, eventPricing, bulkhead);

        java.util.List<Boolean> txDuringEs = new java.util.ArrayList<>();
        java.util.List<String> otherSearchDuringEs = new java.util.ArrayList<>();
        com.project.catalog_service.search.EsCatalogSearch es = mock(com.project.catalog_service.search.EsCatalogSearch.class);
        when(es.page(any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(i -> {
            txDuringEs.add(inTransaction.get());
            try {
                otherSearchDuringEs.add(bulkhead.run(false, () -> "자리 있음"));
            } catch (SearchBulkhead.Busy busy) {
                otherSearchDuringEs.add("Busy");
            }
            return new com.project.catalog_service.search.EsCatalogSearch.PageIds(List.of(), false);
        });
        service.esCatalogSearch = es;

        assertThat(service.searchViaEs(nameSearch("sofa"))).isNotNull();
        assertThat(txDuringEs).as("ES 를 부르는 동안 트랜잭션(커넥션)이 열려 있으면 안 된다").containsExactly(false);
        assertThat(otherSearchDuringEs).as("ES 를 부르는 동안 격벽 자리를 쥐고 있으면 안 된다").containsExactly("자리 있음");
    }

    @Test
    @DisplayName("🔴 ES 가 맡지 못하면 null(부르는 쪽이 PostgreSQL) — 실패 · 서킷 열림 · 깊은 쪽, 폴백 계수기의 까닭")
    void esFailureReturnsNullForFallback() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(meters);
        try {
            com.project.catalog_service.search.EsCatalogSearch es = mock(com.project.catalog_service.search.EsCatalogSearch.class);
            when(es.page(any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt()))
                    .thenThrow(new IllegalStateException("es down"))
                    .thenThrow(io.github.resilience4j.circuitbreaker.CallNotPermittedException.createCallNotPermittedException(
                            io.github.resilience4j.circuitbreaker.CircuitBreaker.ofDefaults("t")));
            service.esCatalogSearch = es;

            assertThat(service.searchViaEs(nameSearch("shoes"))).isNull();
            assertThat(service.searchViaEs(nameSearch("shoes"))).isNull();
            assertThat(meters.counter(SearchService.ES_FALLBACK_METRIC, "reason", "error").count()).isEqualTo(1.0);
            assertThat(meters.counter(SearchService.ES_FALLBACK_METRIC, "reason", "circuit_open").count()).isEqualTo(1.0);
            org.mockito.Mockito.verifyNoInteractions(listQuery);
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(meters);
        }
    }

    @Test
    @DisplayName("ES 가 없는 배포(빈 없음)의 searchViaEs 는 null — 늘 PostgreSQL")
    void noEsBeanMeansPostgres() {
        assertThat(service.searchViaEs(nameSearch("shoes"))).isNull();
    }

    /**
     * 🔴 ES 가 이 배포에 있어도 PostgreSQL 경로({@code searchProducts})는 ES 를 부르지 않는다 — 폴백이 다시 ES 로 가면 안 된다.
     * [JA] 🔴 ES がこのデプロイにあっても PostgreSQL 経路({@code searchProducts})は ES を呼ばない — フォールバックが再び ES へ行ってはならない。
     */
    @Test
    @DisplayName("🔴 PostgreSQL 경로는 ES 빈이 있어도 ES 를 부르지 않고 LIKE 로 찾는다")
    void postgresPathNeverCallsEs() {
        com.project.catalog_service.search.EsCatalogSearch es = mock(com.project.catalog_service.search.EsCatalogSearch.class);
        service.esCatalogSearch = es;

        service.searchProducts(nameSearch("shoes"), SearchEngine.POSTGRES);

        org.mockito.Mockito.verifyNoInteractions(es);
        org.mockito.ArgumentCaptor<com.querydsl.core.types.Predicate> captor =
                org.mockito.ArgumentCaptor.forClass(com.querydsl.core.types.Predicate.class);
        verify(countQuery).where(captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().toString()).containsIgnoringCase("like");
    }

    /**
     * 🔴 회귀 대상: <b>맞는 게 하나도 없으면 카탈로그 전체가 나왔다.</b>
     *
     * <p>예전 조건은 {@code if (ids != null && !ids.isEmpty())} 였다. 가격·색상·사이즈
     * 필터가 아무것도 못 찾으면 그 조건을 <b>통째로 버린다</b> — "맞는 게 없다" 가
     * "제한이 없다" 로 뒤집힌다.
     *
     * <p>화면에서는 이렇게 보인다: 가격대를 좁힐수록 상품이 줄다가, 맞는 게 없는 구간을
     * 고르는 순간 <b>전체 상품</b>이 돌아온다. "가격 필터가 동작하지 않는다" 는 보고의
     * 절반이 이것이다(나머지 절반은 프론트가 빈 상한을 0 으로 보내던 것).
     *
     * <p>여기서 보는 것은 <b>질의가 실행됐다</b>는 사실이 아니라 <b>필터를 건 요청이
     * 빈 결과를 냈을 때 무엇이 나오는가</b> 다. 목 JPAQuery 로는 최종 SQL 을 볼 수 없으므로
     * BooleanBuilder 를 직접 만들어 확인한다.
     * <p>[JA] 🔴 回帰対象: <b>合うものが一つもないとカタログ全体が出ていた。</b>
     * <p>以前の条件は {@code if (ids != null && !ids.isEmpty())} だった。価格・色・サイズフィルタが何も見つけられないとその条件を<b>丸ごと捨てる</b> — 「合うものがない」が「制限がない」に反転する。
     * <p>画面ではこう見える: 価格帯を絞るほど商品が減っていき、合うものがない区間を選んだ瞬間に<b>全商品</b>が返ってくる。「価格フィルタが動かない」という報告の半分がこれである(残り半分はフロントが空の上限を 0 で送っていたもの)。
     * <p>ここで見るのは<b>クエリが実行された</b>事実ではなく、<b>フィルタをかけたリクエストが空の結果を出したときに何が出るか</b>である。モックの JPAQuery では最終 SQL を見られないので BooleanBuilder を直接作って確認する。
     */
    @Test
    @DisplayName("🔴 가격 필터가 아무것도 못 찾으면 '전체'가 아니라 '없음'이다")
    void emptySkuFilterMeansNoProducts_notEverything() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setLowPrice(new java.math.BigDecimal("500"));

        service.searchProducts(params, SearchEngine.POSTGRES);

        // 조건이 사라지지 않았다 — SKU 조건(EXISTS)이 목록 · 개수의 WHERE 에 들어가 있다. 맞는 SKU 가 없으면 그 상품이 빠질 뿐이다
        // (2026-10-19 까지는 후보 id 목록이었고, 빈 목록이면 productId = -1 을 넣었다 — 실제 DB 의 판정은 SearchSkuFilterScaleTest).
        // [JA] 条件が消えていない — SKU 条件(EXISTS)が一覧・件数の WHERE に入っている。合う SKU がなければその商品が抜けるだけである
        //      (2026-10-19 までは候補 id リストで、空リストなら productId = -1 を入れていた — 実 DB での判定は SearchSkuFilterScaleTest)。
        org.mockito.ArgumentCaptor<com.querydsl.core.types.Predicate> captor =
                org.mockito.ArgumentCaptor.forClass(com.querydsl.core.types.Predicate.class);
        verify(listQuery).where(captor.capture());

        org.assertj.core.api.Assertions.assertThat(jpql(captor.getValue()))
                .contains("exists").contains("filterSize.price >= 500").doesNotContain("product.productId in");
    }

    /**
     * 가격·색상·사이즈를 하나도 걸지 않았으면 그 질의를 <b>돌리지 않는다.</b>
     *
     * <p>조건 없는 그 질의는 상품 전량의 id 를 읽어 오는데, 결과가 "모든 상품" 이라
     * 필터로서 의미가 없다. 그런데도 매 요청 풀스캔 + 거대한 IN 절이 붙었다.
     * <p>[JA] 価格・色・サイズを一つもかけていなければそのクエリを<b>実行しない。</b>
     * <p>条件なしのそのクエリは全商品の id を読んでくるが、結果が「全商品」なのでフィルタとして意味がない。それなのに毎リクエストフルスキャン + 巨大な IN 句が付いていた。
     */
    // ---------------------------------------------------------------- 가격 필터는 화면의 가격으로 (docs/40 §22)
    // [JA] ---- 価格フィルタは画面の価格で (docs/40 §22)

    /** EXISTS 서브쿼리까지 펼친 JPQL — 상수는 값으로 바꿔 넣는다(Predicate.toString 은 서브쿼리를 그리지 않는다). */
    // [JA] EXISTS サブクエリまで展開した JPQL — 定数は値に置き換える(Predicate.toString はサブクエリを描かない)。
    private static String jpql(com.querydsl.core.types.Predicate p) {
        com.querydsl.jpa.JPQLSerializer out = new com.querydsl.jpa.JPQLSerializer(com.querydsl.jpa.JPQLTemplates.DEFAULT);
        out.handle(p);
        String text = out.toString();
        java.util.List<Object> constants = out.getConstants();
        for (int i = constants.size(); i >= 1; i--) {
            text = text.replace("?" + i, String.valueOf(constants.get(i - 1)));
        }
        return text;
    }

    private TestParams priceBetween(String low, String high) {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setLowPrice(low == null ? null : new java.math.BigDecimal(low));
        params.setHighPrice(high == null ? null : new java.math.BigDecimal(high));
        return params;
    }

    /**
     * 할인가 계산은 이제 SQL 안이다 — 값의 판정(상시 30% · 기획전 · 겹침)은 실제 PostgreSQL 의 SearchSkuFilterScaleTest 가 본다.
     * 여기서는 기획전 규칙이 <b>높은 율부터</b> CASE 로 실리는지(겹치면 높은 쪽 — EventPricing.refresh 의 규칙)만 본다.
     * <p>[JA] 割引価格の計算は今は SQL の中である — 値の判定(常時 30%・企画展・重複)は実 PostgreSQL の SearchSkuFilterScaleTest が見る。
     * ここでは企画展規則が<b>高い率から</b> CASE で載るか(重なれば高い方 — EventPricing.refresh の規則)だけを見る。
     */
    @Test
    @DisplayName("🔴 기획전 규칙은 펼치지 않고 높은 율부터 CASE 로 — 상품 지정 · 카테고리 지정, 앱이 후보를 읽지 않는다")
    void eventRulesGoIntoSqlHighestFirst() {
        when(eventPricing.rules()).thenReturn(new EventPricing.Rules(java.util.Map.of(3L, 50, 4L, 10), java.util.Map.of(7L, 20)));

        String sql = jpql(service.skuFilter(priceBetween(null, "60")));

        org.assertj.core.api.Assertions.assertThat(sql).contains("case when").contains("product.productId = 3")
                .contains("product.category.categoryId = 7").contains("product.productId = 4")
                .as("할인가 = 정가 × (100 − 큰 율) / 100").contains("round(filterSize.price * (100 - least(greatest(coalesce(filterSku.discount, 0), case when");
        org.assertj.core.api.Assertions.assertThat(sql.indexOf("then 50")).as("높은 율부터").isLessThan(sql.indexOf("then 20"));
        org.assertj.core.api.Assertions.assertThat(sql.indexOf("then 20")).isLessThan(sql.indexOf("then 10"));
        org.mockito.Mockito.verifyNoInteractions(productSkuRepository);
    }

    @Test
    @DisplayName("기획전이 없으면 율은 상수 0 — CASE 를 싣지 않는다")
    void noEventRulesMeansConstantZero() {
        String sql = jpql(service.skuFilter(priceBetween("10", "60")));
        org.assertj.core.api.Assertions.assertThat(sql).doesNotContain("case when").contains("filterSize.price >= 10");
    }

    /**
     * 가격 범위 칸(V34 — 기획전 없는 화면 가격의 최저 · 최고)으로 먼저 좁히기. 기획전은 값을 내리기만 하므로 하한(최고 ≥ 하한)은 늘 그대로,
     * 상한(최저 ≤ 상한)은 기획전이 걸린 상품을 빼야 한다 — 안 빼면 기획전으로 싸진 상품이 상한 검색에서 사라진다. 값의 판정은
     * SearchSkuFilterScaleTest(실제 PostgreSQL)가 본다.
     * [JA] 価格範囲の列(V34)で先に絞る。企画展は値を下げるだけなので下限はそのまま、上限は企画展の商品を外す — 外さないと企画展で安くなった商品が上限検索から消える。
     */
    @Test
    @DisplayName("🔴 가격 범위 칸(V34) — 끄면 없음, 켜면 최고 ≥ 하한 · 최저 ≤ 상한, 기획전 상품 · 카테고리는 상한 좁히기에서 뺀다")
    void priceRangeNarrowsButKeepsEventProducts() {
        com.project.catalog_service.model.QProduct product = com.project.catalog_service.model.QProduct.product;
        org.assertj.core.api.Assertions.assertThat(service.priceRangeFilter(product, priceBetween("10", "60"), 7L)).as("꺼져 있으면 없음").isNull();
        service.priceRange = true;
        org.assertj.core.api.Assertions.assertThat(service.priceRangeFilter(product, priceBetween(null, null), 7L)).as("가격이 없으면 없음").isNull();
        org.assertj.core.api.Assertions.assertThat(jpql(service.priceRangeFilter(product, priceBetween("10", "60"), 7L)))
                .isEqualTo("product.maxPrice >= 10 and product.minPrice <= 60");

        when(eventPricing.rules()).thenReturn(new EventPricing.Rules(java.util.Map.of(3L, 50), java.util.Map.of(7L, 20)));
        org.assertj.core.api.Assertions.assertThat(jpql(service.priceRangeFilter(product, priceBetween("10", "60"), 7L)))
                .as("고른 카테고리 전체가 기획전 — 상한 좁히기 없음").isEqualTo("product.maxPrice >= 10");
        org.assertj.core.api.Assertions.assertThat(jpql(service.priceRangeFilter(product, priceBetween(null, "60"), 8L)))
                .as("기획전 상품은 최저 조건에서 뺀다").isEqualTo("product.minPrice <= 60 or product.productId = 3");
        org.assertj.core.api.Assertions.assertThat(jpql(service.priceRangeFilter(product, priceBetween(null, "60"), null)))
                .as("카테고리를 안 골랐으면 기획전 카테고리도").contains("product.minPrice <= 60 or product.productId = 3")
                .contains("product.category.categoryId = 7");
    }

    @Test
    @DisplayName("가격을 고르지 않으면(사이즈·색상만) 가격식이 없다 — 색상만이면 사이즈 줄도 조인하지 않는다")
    void sizeOrColorOnlyHasNoPriceExpression() {
        TestParams size = priceBetween(null, null);
        size.setSize("M");
        org.assertj.core.api.Assertions.assertThat(jpql(service.skuFilter(size))).contains("filterSize.size").doesNotContain("round(");

        TestParams color = priceBetween(null, null);
        color.setColor("Red");
        org.assertj.core.api.Assertions.assertThat(jpql(service.skuFilter(color))).contains("filterColor.color").doesNotContain("filterSize");
    }

    /**
     * 🐛 2026-10-25 운영: 가격 "4 ~ 0"(하한 > 상한)은 맞는 SKU 가 없어 목록 질의가 카테고리의 상품을 끝까지 훑었다 — 5초 상한 503.
     * 그런 범위는 DB 에 묻지 않고 0건이다. 같은 값(4 ~ 4) · 0 ~ 0 · 상한만은 예전처럼 묻는다.
     * <p>[JA] 🐛 2026-10-25 本番: 価格「4 ~ 0」(下限 > 上限)は合う SKU がなく、一覧クエリがカテゴリの商品を最後まで走査した — 5 秒上限で 503。
     * そのような範囲は DB に問い合わせず 0 件である。同じ値(4 ~ 4)・0 ~ 0・上限のみは従来どおり問い合わせる。
     */
    @Test
    @DisplayName("하한 > 상한 · 음수 상한의 가격 범위는 DB 에 묻지 않고 0건")
    void emptyPriceRangeSkipsTheDatabase() {
        for (String[] range : new String[][] {{"4", "0"}, {"100", "99.99"}, {null, "-1"}}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setCategory("16");
            params.setLowPrice(range[0] == null ? null : new java.math.BigDecimal(range[0]));
            params.setHighPrice(new java.math.BigDecimal(range[1]));

            SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);

            org.assertj.core.api.Assertions.assertThat(result.getTotalProducts()).as(String.join("_", String.valueOf(range[0]), range[1])).isZero();
            org.assertj.core.api.Assertions.assertThat(result.getProduct().getContent()).isEmpty();
        }
        verify(listQuery, org.mockito.Mockito.never()).fetch();
        verify(countQuery, org.mockito.Mockito.never()).fetchOne();
    }

    /**
     * 🐛 2026-12-02 운영: 메뉴가 카테고리 전체의 사이즈를 보여 신발 하위 카테고리에서 M 을 누를 수 있었고, 그 0건 조합이 최신 상품부터
     * 끝까지 훑어 5초 503(그동안 필터 검색 자리 1개를 쥐어 다른 필터 검색도 곧바로 503). 하위 카테고리의 값 목록을 알면 DB 에 묻지 않는다.
     * [JA] 🐛 2026-12-02 本番: メニューがカテゴリ全体のサイズを見せていたため靴のサブカテゴリで M を押せ、その 0 件の組み合わせが新しい商品から
     *      最後まで走査して 5 秒 503(その間フィルタ検索の枠 1 つを握り、他のフィルタ検索もすぐ 503)。サブカテゴリの値一覧が分かれば DB に問わない。
     */
    @Test
    @DisplayName("🔴 고른 사이즈 · 색상이 그 하위 카테고리에 하나도 없으면(목록을 알 때) DB 에 묻지 않고 0건 — 앞부분이 맞는 값이 있으면 묻는다")
    void skuValuesOutsideSubcategorySkipTheDatabase() {
        KnownSubcategoryValues facets = mock(KnownSubcategoryValues.class);
        when(facets.knownSubcategorySizes(4L)).thenReturn(List.of("250", "260", "270"));
        when(facets.knownSubcategoryColors(4L)).thenReturn(List.of("Black", "White"));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "facets", facets);

        for (String[] f : new String[][] {{"^M", null}, {"^M|^L", null}, {null, "^Red"}}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setSubCategory("4");
            params.setSize(f[0]);
            params.setColor(f[1]);
            SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);
            org.assertj.core.api.Assertions.assertThat(result.getProduct().getContent()).as(java.util.Arrays.toString(f)).isEmpty();
        }
        verify(listQuery, org.mockito.Mockito.never()).fetch();

        TestParams hit = new TestParams();
        hit.setPage(1);
        hit.setPageSize(10);
        hit.setSubCategory("4");
        hit.setSize("^M|^25");
        service.searchProducts(hit, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.times(1)).fetch();

        // 대소문자 없이 — 메뉴 'Black' 에 '^black' 은 있는 값이다(검색도 무시한다). 🐛 2026-12-05 '^xs' 가 'XS' 메뉴에서 0건이었다
        // [JA] 大文字小文字なしで — メニュー 'Black' に '^black' はある値だ(検索も無視する)。🐛 2026-12-05 '^xs' が 'XS' メニューで 0 件だった
        TestParams lower = new TestParams();
        lower.setPage(1);
        lower.setPageSize(10);
        lower.setSubCategory("4");
        lower.setColor("^black");
        service.searchProducts(lower, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.times(2)).fetch();
    }

    /**
     * 🐛 2026-12-05 운영(기동 데우기 실패 한 줄): 카테고리 2 · 3 + 사이즈 M 이 5초 503 — 그 카테고리에 M 상품이 0개인데 플래너가
     * 카테고리의 상품 16만 · 26만을 모두 읽어 키를 비교했다(14초). 하위 카테고리에만 있던 0건 판정을 카테고리에도.
     * [JA] 🐛 2026-12-05 本番(起動時ウォームアップ失敗 1 行): カテゴリ 2 · 3 + サイズ M が 5 秒 503 — そのカテゴリに M の商品が 0 個なのにプランナーが
     *      カテゴリの商品 16 万 · 26 万をすべて読んでキーを比較した(14 秒)。サブカテゴリにだけあった 0 件判定をカテゴリにも。
     */
    @Test
    @DisplayName("🔴 고른 사이즈 · 색상 · 브랜드가 그 카테고리의 메뉴 값에 하나도 없으면(목록을 알 때) DB 에 묻지 않고 0건 — 하위 카테고리를 고르지 않아도")
    void filterValuesOutsideCategorySkipTheDatabase() {
        KnownSubcategoryValues facets = mock(KnownSubcategoryValues.class);
        when(facets.knownCategorySizes(2L)).thenReturn(List.of("XS", "S", "L"));
        when(facets.knownCategoryColors(2L)).thenReturn(List.of("Black"));
        when(facets.knownCategoryBrands(2L)).thenReturn(List.of("Kalu"));
        when(facets.knownCategorySizes(3L)).thenReturn(null);   // 아직 계산 전(목 기본값은 빈 목록 — '값이 없다' 와 다르다)
        // [JA] まだ計算前(モックの既定値は空の一覧 — 「値がない」とは違う)
        org.springframework.test.util.ReflectionTestUtils.setField(service, "facets", facets);

        for (String[] f : new String[][] {{"^M", null, null}, {null, "^Red", null}, {null, null, "^Arnex"}}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setCategory("2");
            params.setSize(f[0]);
            params.setColor(f[1]);
            params.setBrand(f[2]);
            SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);
            org.assertj.core.api.Assertions.assertThat(result.getProduct().getContent()).as(java.util.Arrays.toString(f)).isEmpty();
        }
        verify(listQuery, org.mockito.Mockito.never()).fetch();

        // 있는 값이면 묻는다 · 그 카테고리의 목록을 아직 모르면(계산 전 — null) 예전처럼 묻는다
        // [JA] ある値なら問う · そのカテゴリの一覧をまだ知らなければ(計算前 — null)以前どおり問う
        TestParams hit = new TestParams();
        hit.setPage(1);
        hit.setPageSize(10);
        hit.setCategory("2");
        hit.setSize("^L");
        service.searchProducts(hit, SearchEngine.POSTGRES);
        TestParams unknownList = new TestParams();
        unknownList.setPage(1);
        unknownList.setPageSize(10);
        unknownList.setCategory("3");
        unknownList.setSize("^M");
        service.searchProducts(unknownList, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.times(2)).fetch();
    }

    /**
     * 🐛 2026-12-05 운영(1fd863a92 배포 뒤): 카테고리 2 + 사이즈 M 이 그대로 5초 503 — 메뉴의 'Medium' 이 '^M' 의 앞부분으로 맞아 0건 판정을
     * 지났다. 필터 키를 켜면 검색은 's:m' 과 정확히 같은 키만 찾으므로 판정도 정확히 같음(대소문자 없이). 키를 끄면 앞부분 그대로.
     * [JA] 🐛 2026-12-05 本番(1fd863a92 デプロイ後): カテゴリ 2 + サイズ M がそのまま 5 秒 503 — メニューの 'Medium' が '^M' の前方として一致し 0 件判定を
     *      すり抜けた。フィルタキーを有効にすると検索は 's:m' と完全に同じキーだけを探すので判定も完全一致(大文字小文字なし)。キーを無効にすると前方のまま。
     */
    @Test
    @DisplayName("필터 키를 켜면 0건 판정은 정확히 같은 값 — 메뉴 'Medium' 이 '^M' 을 통과시키지 않는다")
    void filterKeysJudgeExactValues() {
        KnownSubcategoryValues facets = mock(KnownSubcategoryValues.class);
        when(facets.knownCategorySizes(2L)).thenReturn(List.of("XS", "Medium", "L"));
        when(facets.knownCategoryColors(2L)).thenReturn(List.of("#2e5a4e"));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "facets", facets);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "filterKeys", true);
        try {
            for (String[] f : new String[][] {{"^M", null}, {null, "^#2e5a"}}) {
                TestParams params = new TestParams();
                params.setPage(1);
                params.setPageSize(10);
                params.setCategory("2");
                params.setSize(f[0]);
                params.setColor(f[1]);
                SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);
                org.assertj.core.api.Assertions.assertThat(result.getProduct().getContent()).as(java.util.Arrays.toString(f)).isEmpty();
            }
            verify(listQuery, org.mockito.Mockito.never()).fetch();

            // 메뉴에 있는 값(대소문자 없이)은 묻는다
            // [JA] メニューにある値(大文字小文字なし)は問う
            for (String[] f : new String[][] {{"^medium", null}, {"^M|^xs", null}, {null, "^#2E5A4E"}}) {
                TestParams hit = new TestParams();
                hit.setPage(1);
                hit.setPageSize(10);
                hit.setCategory("2");
                hit.setSize(f[0]);
                hit.setColor(f[1]);
                service.searchProducts(hit, SearchEngine.POSTGRES);
            }
            verify(listQuery, org.mockito.Mockito.times(3)).fetch();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "filterKeys", false);
        }
    }

    /**
     * 🐛 2026-12-05 운영(SQL 인젝션 점검 배포 뒤 확인): {@code category=%} 가 503 '검색이 오래 걸려 중단' — 이름 비교에 맞는 상품이 0이라
     * 목록 질의가 상품 200만을 끝까지 훑었다(5초 상한). 아무 글자나 보내면 5초짜리 검색 하나 · 검색 격벽 한 자리.
     * [JA] 🐛 2026-12-05 本番(SQL インジェクション点検デプロイ後の確認): {@code category=%} が 503「検索が長くかかり中断」 — 名前比較に合う商品が 0 なので
     *      一覧クエリが商品 200 万を最後まで走査した(5 秒上限)。任意の文字を送ると 5 秒の検索一つ · 検索バルクヘッド一枠。
     */
    @Test
    @DisplayName("🔴 모르는 카테고리 이름(%, _hoes, ' or '1'='1 …)은 DB 에 묻지 않고 0건 — 아는 이름은 번호로, 이름 표를 못 읽었으면 예전처럼 묻는다")
    void unknownCategoryNameSkipsTheDatabase() {
        KnownSubcategoryValues facets = mock(KnownSubcategoryValues.class);
        when(facets.knownCategoryId(org.mockito.ArgumentMatchers.anyString())).thenReturn(null);
        when(facets.knownCategoryId("Shoes")).thenReturn(9L);
        when(facets.knownCategoryNamesLoaded()).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "facets", facets);

        for (String name : List.of("%", "_hoes", "' or '1'='1", "sh%")) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setCategory(name);
            SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);
            org.assertj.core.api.Assertions.assertThat(result.getProduct().getContent()).as(name).isEmpty();
        }
        verify(listQuery, org.mockito.Mockito.never()).fetch();

        TestParams known = new TestParams();
        known.setPage(1);
        known.setPageSize(10);
        known.setCategory("Shoes");
        service.searchProducts(known, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.times(1)).fetch();
        org.mockito.ArgumentCaptor<com.querydsl.core.types.Predicate> where = org.mockito.ArgumentCaptor.forClass(com.querydsl.core.types.Predicate.class);
        verify(listQuery, org.mockito.Mockito.atLeastOnce()).where(where.capture());
        org.assertj.core.api.Assertions.assertThat(where.getAllValues().toString()).contains("product.category.categoryId = 9")
                .doesNotContain("categoryName");

        // 이름 표를 한 번도 읽지 못했다 — '모름' 이 아니라 '판정 못 함': 예전처럼 이름 비교로 묻는다
        // [JA] 名前表を一度も読めていない — 「知らない」ではなく「判定できない」: 以前どおり名前比較で問う
        when(facets.knownCategoryNamesLoaded()).thenReturn(false);
        TestParams undecided = new TestParams();
        undecided.setPage(1);
        undecided.setPageSize(10);
        undecided.setCategory("Bags");
        service.searchProducts(undecided, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.times(2)).fetch();
    }

    @Test
    @DisplayName("🔴 고른 브랜드 · 상세 값이 그 하위 카테고리에 하나도 없으면 DB 에 묻지 않고 0건 — 비교는 검색과 같은 대소문자 없는 부분 일치(실습 점검: 남성 의류 + 없는 브랜드 5초 503)")
    void brandAndDetailValuesOutsideSubcategorySkipTheDatabase() {
        KnownSubcategoryValues facets = mock(KnownSubcategoryValues.class);
        when(facets.knownSubcategoryBrands(1L)).thenReturn(List.of("Arnex Labs", "Kalu"));
        when(facets.knownSubcategoryDetailValues(1L)).thenReturn(List.of("Cotton", "Men"));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "facets", facets);

        for (String[] f : new String[][] {{"^Arcor & Sons", null}, {null, "^Leather"}}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setSubCategory("1");
            params.setBrand(f[0]);
            params.setMaterial(f[1]);
            service.searchProducts(params, SearchEngine.POSTGRES);
        }
        verify(listQuery, org.mockito.Mockito.never()).fetch();

        // 브랜드는 앞부분 일치 — 'labs' 는 'Arnex Labs' 의 가운데라 맞지 않는다(검색도 lower(brand) LIKE 'labs%')
        // [JA] ブランドは前方一致 — 'labs' は 'Arnex Labs' の中間なので合わない(検索も lower(brand) LIKE 'labs%')
        TestParams middle = new TestParams();
        middle.setPage(1);
        middle.setPageSize(10);
        middle.setSubCategory("1");
        middle.setBrand("^labs");
        service.searchProducts(middle, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.never()).fetch();
        org.assertj.core.api.Assertions.assertThat(SearchService.brandStartsWithAny(com.project.catalog_service.model.QProduct.product.brand,
                List.of("Arcor & Sons")).toString()).contains("lower(product.brand) like arcor & sons%");

        // 대소문자 없이 맞으면 묻는다 — 'arnex' 는 'Arnex Labs' 의 앞, 'cot' 는 'Cotton' 에 든다(0건 판정은 부분 일치로 넓게 — 검색은 같음 비교)
        // [JA] 大文字小文字なしで合えば問う — 'arnex' は 'Arnex Labs' の前、'cot' は 'Cotton' に含まれる(0 件判定は部分一致で広く — 検索は等価比較)
        for (String[] f : new String[][] {{"^arnex", null}, {null, "^cot"}}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setSubCategory("1");
            params.setBrand(f[0]);
            params.setMaterial(f[1]);
            service.searchProducts(params, SearchEngine.POSTGRES);
        }
        verify(listQuery, org.mockito.Mockito.times(2)).fetch();
    }

    @Test
    @DisplayName("하위 카테고리의 값 목록을 아직 모르면(계산 중) 예전처럼 DB 에 묻는다 — 요청은 그 계산을 기다리지 않는다")
    void unknownSubcategoryValuesStillQuery() {
        KnownSubcategoryValues facets = mock(KnownSubcategoryValues.class);
        when(facets.knownSubcategorySizes(4L)).thenReturn(null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "facets", facets);
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setSubCategory("4");
        params.setSize("^M");
        service.searchProducts(params, SearchEngine.POSTGRES);
        verify(listQuery, org.mockito.Mockito.times(1)).fetch();
        org.assertj.core.api.Assertions.assertThat(SearchService.noneStartsWithIgnoreCase(List.of("Medium"), List.of("M"))).as("앞부분 일치 — LIKE 'M%' 와 같다").isFalse();
        // 대소문자 없이 — 검색도 무시한다(2026-12-05: 메뉴 'XS' 에 '^xs' 가 0건이었다)
        // [JA] 大文字小文字なしで — 検索も無視する(2026-12-05: メニュー 'XS' に '^xs' が 0 件だった)
        org.assertj.core.api.Assertions.assertThat(SearchService.noneStartsWithIgnoreCase(List.of("XS", "Black"), List.of("xs"))).isFalse();

    }

    /**
     * 🐛 2026-10-25 운영: 하위 카테고리(lab equipment — 상품 6,073개)만 고른 검색이 늘 503 — 목록 10개는 16ms 인데 개수 세기가
     * 200만 상품을 상품 번호 순으로 훑었다. 이제 어떤 검색도 개수 질의를 돌리지 않고 한 쪽 + 1 로 "더 있는가" 만 본다.
     * <p>[JA] 🐛 2026-10-25 本番: サブカテゴリ(lab equipment — 商品 6,073 個)だけを選んだ検索が常に 503 — 一覧 10 件は 16ms なのに件数カウントが 200 万商品を商品番号順に走査した。今はどの検索も件数クエリを実行せず、1 ページ + 1 で「まだあるか」だけを見る。
     */
    @Test
    @DisplayName("어떤 검색도 개수 질의를 돌리지 않는다 — 한 쪽 + 1 로 더 있는지만 본다")
    void noSearchRunsACountQuery() {
        java.util.List<com.project.catalog_service.model.Product> eleven = new java.util.ArrayList<>();
        for (int i = 0; i < 11; i++) {
            eleven.add(org.mockito.Mockito.mock(com.project.catalog_service.model.Product.class, Answers.RETURNS_DEEP_STUBS));
        }
        when(listQuery.fetch()).thenReturn(eleven);
        when(eventPricing.apply(org.mockito.ArgumentMatchers.<java.util.List<com.project.common.dto.ProductDto>>any())).thenAnswer(i -> i.getArgument(0));
        for (java.util.function.Consumer<TestParams> filter : java.util.List.<java.util.function.Consumer<TestParams>>of(
                p -> { }, p -> p.setCategory("16"), p -> p.setSubCategory("102"), p -> p.setBrand("Acme"), p -> p.setRating(4f))) {
            TestParams params = new TestParams();
            params.setPage(2);
            params.setPageSize(10);
            filter.accept(params);

            SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);

            org.assertj.core.api.Assertions.assertThat(result.getProduct().getContent()).hasSize(10);
            org.assertj.core.api.Assertions.assertThat(result.getTotalProducts()).isEqualTo(21);   // 앞 쪽 10 + 이 쪽 10 + 더 있음 1 ／ [JA] 前ページ 10 + このページ 10 + まだある 1
        }
        verify(countQuery, org.mockito.Mockito.never()).fetchOne();
    }

    /**
     * 🐛 2026-10-26 운영: 카테고리(consumer electronics)를 고른 채 다른 카테고리의 하위(food › dairy products)를 누르면 AND 로 0건이
     * 확실한데 목록 질의가 카테고리를 끝까지 훑어 5초 상한 503. 다른 상위의 하위 · 없는 하위는 DB 에 묻지 않고 0건.
     * <p>[JA] 🐛 2026-10-26 本番: カテゴリ(consumer electronics)を選んだまま別カテゴリのサブカテゴリ(food › dairy products)を押すと AND で 0 件が確実なのに、一覧クエリがカテゴリを最後まで走査して 5 秒上限で 503。別の親のサブカテゴリ・存在しないサブカテゴリは DB に問い合わせず 0 件。
     */
    @Test
    @DisplayName("다른 카테고리의 하위 카테고리 · 없는 하위 카테고리는 DB 에 묻지 않고 0건")
    void subcategoryOfAnotherCategorySkipsTheDatabase() {
        when(subCategoryRepository.findParentCategoryId(55L)).thenReturn(java.util.Optional.of(4L));   // food › dairy
        when(subCategoryRepository.findParentCategoryId(999L)).thenReturn(java.util.Optional.empty());
        for (String sub : new String[] {"55", "999"}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setCategory("2");                         // consumer electronics
            params.setSubCategory(sub);

            SearchResultDto result = service.searchProducts(params, SearchEngine.POSTGRES);

            org.assertj.core.api.Assertions.assertThat(result.getTotalProducts()).as(sub).isZero();
        }
        verify(listQuery, org.mockito.Mockito.never()).fetch();
    }

    @Test
    @DisplayName("같은 카테고리의 하위 · 하위만 고른 검색은 예전처럼 DB 에 묻는다")
    void subcategoryOfTheSameCategoryStillQueries() {
        when(subCategoryRepository.findParentCategoryId(102L)).thenReturn(java.util.Optional.of(20L));
        TestParams same = new TestParams();
        same.setPage(1);
        same.setPageSize(10);
        same.setCategory("20");
        same.setSubCategory("102");
        service.searchProducts(same, SearchEngine.POSTGRES);

        TestParams subOnly = new TestParams();
        subOnly.setPage(1);
        subOnly.setPageSize(10);
        subOnly.setSubCategory("102");
        service.searchProducts(subOnly, SearchEngine.POSTGRES);

        verify(listQuery, org.mockito.Mockito.times(2)).fetch();
        verify(subCategoryRepository, org.mockito.Mockito.times(1)).findParentCategoryId(102L);   // 하위만이면 묻지 않는다 ／ [JA] サブカテゴリだけなら問い合わせない
    }

    @Test
    @DisplayName("하한 = 상한 · 0 ~ 0 · 한쪽만 있는 가격 범위는 예전처럼 DB 에 묻는다")
    void possiblePriceRangesStillQuery() {
        for (String[] range : new String[][] {{"4", "4"}, {"0", "0"}, {"4", null}, {null, "4"}}) {
            TestParams params = new TestParams();
            params.setPage(1);
            params.setPageSize(10);
            params.setLowPrice(range[0] == null ? null : new java.math.BigDecimal(range[0]));
            params.setHighPrice(range[1] == null ? null : new java.math.BigDecimal(range[1]));
            org.assertj.core.api.Assertions.assertThat(SearchService.emptyPriceRange(params)).isFalse();
            service.searchProducts(params, SearchEngine.POSTGRES);
        }
        verify(listQuery, org.mockito.Mockito.times(4)).fetch();
    }

    @Test
    @DisplayName("가격·색상·사이즈를 고르지 않으면 SKU 질의를 돌리지 않는다")
    void noSkuFilter_skipsTheScan() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);

        org.assertj.core.api.Assertions.assertThat(service.skuFilter(params)).isNull();
        service.searchProducts(params, SearchEngine.POSTGRES);

        org.mockito.ArgumentCaptor<com.querydsl.core.types.Predicate> captor =
                org.mockito.ArgumentCaptor.forClass(com.querydsl.core.types.Predicate.class);
        verify(listQuery).where(captor.capture());
        org.assertj.core.api.Assertions.assertThat(String.valueOf(captor.getValue())).doesNotContain("exists");
    }

    /**
     * 🐛 {@code shipping} 은 <b>받기만 하고 한 번도 쓰이지 않았다.</b> 화면의 "무료배송"
     * 체크박스는 URL 을 바꾸고 요청에도 실려 갔지만 검색 조건에는 들어간 적이 없다.
     * <p>[JA] 🐛 {@code shipping} は<b>受け取るだけで一度も使われなかった。</b>画面の「送料無料」チェックボックスは URL を変えリクエストにも載っていたが、検索条件に入ったことはない。
     */
    @Test
    @DisplayName("🔴 무료배송 조건이 실제로 질의에 들어간다")
    void shippingFilterIsApplied() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setShipping(java.math.BigDecimal.ZERO);

        service.searchProducts(params, SearchEngine.POSTGRES);

        org.mockito.ArgumentCaptor<com.querydsl.core.types.Predicate> captor =
                org.mockito.ArgumentCaptor.forClass(com.querydsl.core.types.Predicate.class);
        verify(listQuery).where(captor.capture());

        org.assertj.core.api.Assertions.assertThat(captor.getValue().toString())
                .contains("shipping <= 0");
    }

    @Test
    @DisplayName("category가 숫자면 id 경로(findDistinctBrandsByCategoryId)를 탄다")
    void categoryById_usesIdPath() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setCategory("123");
        params.setIncludeFilters(true);
        when(productRepository.findDistinctBrandsByCategoryId(123L)).thenReturn(Collections.emptyList());
        when(productSkuRepository.findColorsByCategoryId(123L)).thenReturn(Collections.emptyList());
        when(productSkuRepository.findSizesByCategoryId(123L)).thenReturn(Collections.emptyList());
        when(productDetailsRepository.findDistinctNameValuesByCategoryId(123L)).thenReturn(Collections.emptyList());

        // 메뉴는 결과 밖에서 붙는다(SearchController 와 같은 순서) — 바로 실행하는 실행기로
        // [JA] メニューは結果の外で付く(SearchController と同じ順序) — 即時実行のエグゼキュータで
        SearchFilterFacets facets = new SearchFilterFacets(
                new FacetQueries(productRepository, productSkuRepository, productDetailsRepository, categoryRepository),
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(), Runnable::run,
                java.time.Duration.ofMinutes(10), java.time.Duration.ofSeconds(1), java.time.Clock.systemUTC());
        facets.attach(service.searchProducts(params, SearchEngine.POSTGRES), params);

        verify(productRepository).findDistinctBrandsByCategoryId(123L);
        // 색상 · 사이즈 · 상세도 카테고리 조인 질의 — 상품 id 목록을 앱으로 가져와 IN 으로 보내지 않는다
        // [JA] 色・サイズ・詳細もカテゴリ結合クエリ — 商品 id リストをアプリに持ってきて IN で送らない
        verify(productSkuRepository).findColorsByCategoryId(123L);
        verify(productSkuRepository).findSizesByCategoryId(123L);
        verify(productDetailsRepository).findDistinctNameValuesByCategoryId(123L);
    }

    // ---------------------------------------------------------------- 다중 선택 값은 글자 그대로 (정규식 · LIKE 주입 없음)
    // [JA] ---- 複数選択の値は文字どおり(正規表現・LIKE インジェクションなし)

    @Test
    @DisplayName("🔴 화면의 ^a|^b 는 값 목록으로 — 빈 값 · 너무 긴 값은 버리고, 개수는 상한까지")
    void filterValuesAreLiteralList() {
        org.assertj.core.api.Assertions.assertThat(SearchService.filterValues("^Red|^Navy Blue|^Red| |^")).containsExactly("Red", "Navy Blue");
        org.assertj.core.api.Assertions.assertThat(SearchService.filterValues("M")).containsExactly("M");
        org.assertj.core.api.Assertions.assertThat(SearchService.filterValues(null)).isEmpty();
        org.assertj.core.api.Assertions.assertThat(SearchService.filterValues("x".repeat(101))).isEmpty();
        org.assertj.core.api.Assertions.assertThat(SearchService.filterValues("^a|".repeat(50))).hasSize(1);
        String many = java.util.stream.IntStream.range(0, 50).mapToObj(i -> "^v" + i).collect(java.util.stream.Collectors.joining("|"));
        org.assertj.core.api.Assertions.assertThat(SearchService.filterValues(many)).hasSize(SearchService.MAX_FILTER_VALUES);
    }

    @Test
    @DisplayName("🔴 사이즈 · 색상은 값마다 앞부분 일치 LIKE — % · _ · 이스케이프 문자는 글자(익명 요청이 패턴을 고르지 못한다)")
    void prefixLikesEscapeWildcards() {
        org.assertj.core.api.Assertions.assertThat(SearchService.prefixLikes(SearchService.filterValues("^XL|^M"))).containsExactly("XL%", "M%");
        org.assertj.core.api.Assertions.assertThat(SearchService.prefixLikes(SearchService.filterValues("^100%_a!")))
                .containsExactly("100!%!_a!!%");
        org.assertj.core.api.Assertions.assertThat(SearchService.prefixLikes(java.util.List.of())).isEmpty();
    }

    @Test
    @DisplayName("🔴 사이즈 · 색상만 걸어도 가둔 패턴이 SQL 로 간다 — 들어온 문자열 그대로가 아니다")
    void skuFilterSendsEscapedPattern() {
        TestParams params = priceBetween(null, null);
        params.setColor("^.*|^(");

        String sql = jpql(service.skuFilter(params));

        org.assertj.core.api.Assertions.assertThat(sql).contains(".*%").contains("(%").doesNotContain("~");
    }

    @Test
    @DisplayName("🔴 브랜드는 값마다 대소문자 없는 앞부분(V28 · V30 인덱스), 스타일은 그 항목(Style)의 값과 같음(EXISTS) — 예전에는 LIKE '%^Nike|^Adidas%' 라 늘 0건")
    void brandAndDetailsMatchEachValue() {
        TestParams params = new TestParams();
        params.setPage(1);
        params.setPageSize(10);
        params.setBrand("^Nike|^Adi_das");
        params.setStyle("^Casual");

        service.searchProducts(params, SearchEngine.POSTGRES);

        org.mockito.ArgumentCaptor<com.querydsl.core.types.Predicate> captor =
                org.mockito.ArgumentCaptor.forClass(com.querydsl.core.types.Predicate.class);
        verify(listQuery).where(captor.capture());
        String where = captor.getValue().toString();
        org.assertj.core.api.Assertions.assertThat(where)
                .contains("lower(product.brand) like nike%").contains("like adi!_das%").doesNotContain("%nike%")
                .contains("exists").doesNotContain("%casual%")
                .doesNotContain("^").doesNotContain("%nike|");
        // 상세 EXISTS 의 안 — 그 항목(Style)의 값이 고른 값과 같다(대소문자 없이), 포함 비교가 아니다(성별 Men 이 Women 에 맞던 것)
        // [JA] 詳細 EXISTS の中 — その項目(Style)の値が選んだ値と等しい(大文字小文字なし)、包含比較ではない(性別 Men が Women に合っていたもの)
        com.querydsl.core.types.Operation<?> exists = (com.querydsl.core.types.Operation<?>) ((com.querydsl.core.BooleanBuilder)
                SearchService.detailsFilter(com.project.catalog_service.model.QProduct.product, params)).getValue();
        String inner = ((com.querydsl.core.types.SubQueryExpression<?>) exists.getArg(0)).getMetadata().getWhere().toString();
        org.assertj.core.api.Assertions.assertThat(inner).contains("filterDetail.name = Style")
                .contains("lower(filterDetail.value) = casual").doesNotContain("like");
    }

    @Test
    @DisplayName("🔴 페이지는 정해진 순서로 자른다 — ORDER BY 없는 OFFSET 은 페이지가 겹치거나 빠진다")
    void pagesAreOrdered() {
        TestParams params = new TestParams();
        params.setPage(2);
        params.setPageSize(10);

        service.searchProducts(params, SearchEngine.POSTGRES);

        verify(listQuery).orderBy(com.project.catalog_service.model.QProduct.product.productId.desc());
    }
}
