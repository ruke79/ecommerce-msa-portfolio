package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.repository.jpa.data.EventRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;

/**
 * 재현 — 카테고리 전체를 대상으로 한 기획전 하나가 {@link EventPricing} 의 맵을 얼마나 키우나.
 *
 * <p><b>왜 재는가.</b> 클래스 주석은 "진행 중인 기획전의 대상은 많아야 수천 건" 이라고 적었지만 그것은
 * <b>가정이지 강제된 불변식이 아니다</b> — 코드 어디에도 상한이 없다. {@code expandCategories} 는 대상
 * 카테고리의 상품을 <b>전부</b> 펼치므로, 관리자가 카테고리 하나를 기획전에 넣는 <b>한 번의 저장</b>으로
 * 맵이 그 카테고리의 상품 수가 된다. 운영 상품은 2,000,250건이고 카테고리 하나에 55,395건이 있는 것도 있다.
 *
 * <p>이 시험은 <b>고치기 전의 상태를 숫자로 남긴다</b>(상황을 만들어 문제가 보이는 것을
 * 먼저 확인하고, 그다음 구현해 같은 재현에서 풀리는 것을 잰다). 상한을 넣으면 ①의 기대값이 그 상한으로
 * 바뀌고, ②는 그대로 남아 "바뀐 것이 없어도 매분 다시 만든다" 를 계속 지킨다.
 *
 * <p><b>규모</b>는 환경 변수 {@code WIDE_CATEGORY_PRODUCTS=N} 으로 바꾼다(기본 200,000 — CI 의 시험
 * JVM 에서도 돈다). 운영 규모로 보려면:
 * {@code WIDE_CATEGORY_PRODUCTS=2000000 ./gradlew :catalog-service:test --tests '*WideCategoryRepro*' --rerun-tasks}
 *
 * <p><b>잰 값(2026-12-14).</b> 이 시험에서 — 200,000건 refresh 1회 69ms · 2,000,000건 229 ~ 533ms(회차마다
 * 흔들린다). 시험 JVM 은 힙이 넉넉해 터지지 않으므로 <b>힙은 따로 쟀다</b> — catalog 파드와 같은
 * {@code -Xmx512m}(k8s/41 limits 1024Mi × {@code JVM_MAX_RAM_PERCENTAGE=50})에서 {@code refresh()} 의
 * 순서를 그대로 흉내낸 결과, 대상 2,000,000건일 때:
 * <ul>
 *   <li>평상시 한 벌({@code Map.copyOf} 결과) — <b>78MB</b></li>
 *   <li>refresh 한순간의 최고점 — <b>334MB(힙의 65%)</b>. 앞 벌 + 질의 행 목록 + {@code next} HashMap
 *       + {@code Map.copyOf} 의 새 벌이 <b>동시에</b> 산다(177줄). 즉 맵이 담기느냐가 아니라
 *       <b>교체 순간에 네 벌이 함께 사는 것</b>이 위험이다.</li>
 *   <li>{@code before.equals(discounts)}(179줄) — 바뀐 것이 하나도 없어도 <b>52ms</b>. 매분 · 파드마다.</li>
 * </ul>
 * 그것도 Hibernate · 커넥션 풀 · 요청 처리가 없는 빈 JVM 에서다.
 *
 * <p><b>이 시험이 보이지 못하는 것.</b> 실제 catalog 파드가 평소에 쓰는 힙은 여기서 알 수 없다 —
 * 운영에서 터지는지는 파드의 {@code jvm_memory_used_bytes} 로 봐야 한다.
 *
 * <p>[JA] 再現 — カテゴリ全体を対象にした企画展一つが {@link EventPricing} のマップをどれだけ大きくするか。
 * クラス注釈の「多くても数千件」は仮定であって強制された不変条件ではない — コードに上限がない。
 */
@DisplayName("재현 — 카테고리 전체 기획전 하나가 맵을 얼마나 키우나")
class EventPricingWideCategoryReproTest {

    /**
     * 대상 카테고리에 들어 있는 상품 수. 기본은 CI 에서도 도는 크기.
     *
     * <p>⚠️ Gradle 의 {@code -D} 는 데몬 JVM 에만 붙고 <b>포크된 시험 JVM 에는 전달되지 않는다</b> —
     * 그래서 환경 변수를 먼저 본다({@code WIDE_CATEGORY_PRODUCTS}). 환경 변수는 포크된 JVM 이 물려받는다.
     * [JA] Gradle の -D はフォークされたテスト JVM に渡らない — だから環境変数を先に見る。
     */
    private static final int PRODUCTS = scale();

    private static int scale() {
        String fromEnv = System.getenv("WIDE_CATEGORY_PRODUCTS");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Integer.parseInt(fromEnv.trim());
        }
        return Integer.getInteger("wide.category.products", 200_000);
    }

    /** 기획전이 건 카테고리 — 하나면 충분하다(관리자가 카테고리 하나를 고른 상황). */
    // [JA] 企画展が掛けたカテゴリ — 一つで足りる(管理者がカテゴリを一つ選んだ状況)。
    private static final long CATEGORY_ID = 16L;

    private static final int RATE = 30;

    private EventRepository eventRepository;
    private ProductRepository productRepository;
    private EventPricing pricing;

    @BeforeEach
    void setUp() {
        eventRepository = mock(EventRepository.class);
        productRepository = mock(ProductRepository.class);
        // 상품 지정 대상은 없다 — 카테고리 하나만 걸었다.
        // [JA] 商品指定の対象はない — カテゴリ一つだけを掛けた。
        when(eventRepository.activeProductDiscounts()).thenReturn(List.of());
        when(eventRepository.activeCategoryDiscounts())
                .thenReturn(List.<Object[]>of(new Object[] { CATEGORY_ID, RATE }));
        // DB 는 그 카테고리의 상품을 전부 돌려준다 — 이것이 매 갱신마다 오가는 행이다.
        // [JA] DB はそのカテゴリの商品を全部返す — これが更新ごとに流れる行だ。
        when(productRepository.findProductIdsByCategoryIds(any())).thenReturn(categoryRows());
        pricing = new EventPricing(eventRepository, productRepository);
    }

    /** {@code [categoryId, productId]} 행 — 실제 질의가 돌려주는 모양. */
    // [JA] {@code [categoryId, productId]} の行 — 実際のクエリが返す形。
    private static List<Object[]> categoryRows() {
        List<Object[]> rows = new ArrayList<>(PRODUCTS);
        for (int i = 0; i < PRODUCTS; i++) {
            rows.add(new Object[] { CATEGORY_ID, (long) i });
        }
        return rows;
    }

    @Test
    @DisplayName("① 상한이 없다 — 맵 크기가 그 카테고리의 상품 수 그대로가 된다")
    void mapGrowsToTheWholeCategory() {
        long startedAt = System.nanoTime();
        boolean changed = pricing.refresh();
        long tookMs = (System.nanoTime() - startedAt) / 1_000_000;

        assertThat(changed).isTrue();
        // 🔴 지금은 상한이 없다 — 상한을 넣으면 이 기대값이 그 상한으로 바뀐다(그때 이 시험이 먼저 실패한다).
        // [JA] 🔴 今は上限がない — 上限を入れればこの期待値がその上限に変わる(その時このテストが先に落ちる)。
        assertThat(pricing.activeProductCount()).isEqualTo(PRODUCTS);

        // 추정이지 잰 값이 아니다 — HashMap Node 32B + Long 키 16B + 테이블 배열 ≈ 64B/건
        // (할인율 0 ~ 100 은 Integer 캐시라 건마다 할당되지 않는다). 실제 힙은 이 시험으로 재지 않는다.
        // [JA] 推定であって測った値ではない。実際のヒープはこのテストでは測らない。
        long estimatedBytes = (long) PRODUCTS * 64;
        System.out.printf("[재현] 대상 상품 %,d건 · refresh 1회 %,d ms · 맵 한 벌 추정 %,d MB%n",
                PRODUCTS, tookMs, estimatedBytes / (1024 * 1024));
    }

    @Test
    @DisplayName("② 바뀐 것이 없어도 매 갱신마다 통째로 다시 만든다 — 1분마다 · 파드마다")
    void rebuildsEveryRefreshEvenWhenNothingChanged() {
        pricing.refresh();
        int first = pricing.activeProductCount();

        boolean changed = pricing.refresh();

        // 내용은 같다 — 그래도 DB 를 다시 읽고 맵을 다시 만들었다.
        // [JA] 内容は同じ — それでも DB を読み直してマップを作り直した。
        assertThat(changed).isFalse();
        assertThat(pricing.activeProductCount()).isEqualTo(first);
        // 갱신마다 그 카테고리의 상품 전부가 DB 에서 다시 온다. EventScheduler 는 @Scheduled(fixedDelay) 라
        // 리더 선출이 없다 — 파드 수만큼 곱해진다. 메모리보다 이쪽이 먼저 보일 수 있다.
        // [JA] 更新ごとにそのカテゴリの商品が全部 DB から来る。スケジューラはリーダー選出がなく、Pod 数だけ掛かる。
        verify(productRepository, times(2)).findProductIdsByCategoryIds(any());
    }

    @Test
    @DisplayName("③ 펼치기 전 규칙(Rules)은 카테고리 한 줄뿐 — 여기에 답이 있다")
    void rulesStayTinyWhileTheExpandedMapExplodes() {
        pricing.refresh();

        // 검색의 가격 필터는 이미 이 작은 규칙으로 SQL 에서 같은 할인을 계산한다(SearchService.skuFilter).
        // 펼친 맵만 상품 수만큼 커진다 — 즉 "펼치지 않는 길" 이 이미 코드 안에 있다.
        // [JA] 検索の価格フィルターは既にこの小さな規則で SQL 側で同じ割引を計算している。
        assertThat(pricing.rules().categories()).containsExactlyEntriesOf(java.util.Map.of(CATEGORY_ID, RATE));
        assertThat(pricing.rules().products()).isEmpty();
        assertThat(pricing.activeProductCount()).isEqualTo(PRODUCTS);
    }
}
