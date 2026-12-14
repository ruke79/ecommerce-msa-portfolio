package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.repository.jpa.data.EventRepository;

/**
 * 카테고리 전체를 대상으로 한 기획전 하나가 {@link EventPricing} 에 얼마나 남나 — <b>규칙 하나다</b>.
 *
 * <p><b>🐛 경위(2026-12-14).</b> 예전에는 규칙 말고도 펼친 맵({@code productId → 율})을 들고 있었다. 클래스 주석은 "진행
 * 중인 기획전의 대상은 많아야 수천 건" 이라고 적었지만 그것은 <b>가정이지 강제된 불변식이 아니었다</b> — 코드 어디에도 상한이
 * 없었고, {@code expandCategories} 가 대상 카테고리의 상품을 <b>전부</b> 펼쳤으므로 관리자가 카테고리 하나를 기획전에 넣는
 * <b>한 번의 저장</b>으로 맵이 그 카테고리의 상품 수가 됐다. 운영 상품은 2,000,250건이고 카테고리 하나에 55,395건이 있는
 * 것도 있다.
 *
 * <p><b>재현해서 잰 값</b>(고치기 전 — 상황을 만들어 문제가 보이는 것을 먼저 확인하고, 그다음 구현해 같은
 * 재현에서 풀리는 것을 잰다). 대상 2,000,000건으로 {@code refresh()} 를 흉내낸 결과, catalog 파드와 같은
 * {@code -Xmx512m}(k8s/41 limits 1024Mi × {@code JVM_MAX_RAM_PERCENTAGE=50})에서:
 *
 * <ul>
 *   <li>평상시 한 벌({@code Map.copyOf} 결과) — <b>78MB</b></li>
 *   <li>갱신 한순간의 최고점 — <b>334MB(힙의 65%)</b>. 앞 벌 + 질의 행 목록 + {@code next} HashMap + {@code Map.copyOf} 의
 *       새 벌이 <b>동시에</b> 살았다. 맵이 담기느냐가 아니라 교체 순간에 네 벌이 함께 사는 것이 위험이었다.</li>
 *   <li>{@code before.equals(discounts)} — 바뀐 것이 하나도 없어도 <b>52ms</b>. 매분 · 파드마다.</li>
 *   <li>DB — 그 카테고리의 상품 전부가 매분 다시 왔다.</li>
 * </ul>
 *
 * 그것도 Hibernate · 커넥션 풀 · 요청 처리가 없는 빈 JVM 에서였다.
 *
 * <p><b>지금.</b> 펼치기를 없앴으므로 이 시험은 <b>되돌리면 실패하는 쪽</b>을 지킨다 — 카테고리 하나는 규칙 하나이고, 그
 * 카테고리에 상품이 몇 개든 {@link EventPricing} 은 상품을 <b>한 건도</b> 읽지 않는다. 그래서 이 시험에는 "규모" 가 없다:
 * 상품 행을 주지 않는 것 자체가 요점이다.
 *
 * <p>[JA] カテゴリ全体の企画展一つが EventPricing にどれだけ残るか — 規則一つ。以前は展開したマップを持っていて、
 * -Xmx512m で対象 200 万件なら平常時 78MB · 更新時のピーク 334MB(65%)、変化がなくても比較に 52ms かかっていた。
 */
@DisplayName("카테고리 전체 기획전 — 펼치지 않는다")
class EventPricingWideCategoryTest {

    /** 기획전이 건 카테고리 — 하나면 충분하다(관리자가 카테고리 하나를 고른 상황). */
    // [JA] 企画展が掛けたカテゴリ — 一つで足りる(管理者がカテゴリを一つ選んだ状況)。
    private static final long CATEGORY_ID = 16L;

    private static final int RATE = 30;

    private EventRepository eventRepository;
    private EventPricing pricing;

    @BeforeEach
    void setUp() {
        eventRepository = mock(EventRepository.class);
        // 상품 지정 대상은 없다 — 카테고리 하나만 걸었다.
        // [JA] 商品指定の対象はない — カテゴリ一つだけを掛けた。
        when(eventRepository.activeProductDiscounts()).thenReturn(List.of());
        when(eventRepository.activeCategoryDiscounts())
                .thenReturn(List.<Object[]>of(new Object[] { CATEGORY_ID, RATE }));
        pricing = new EventPricing(eventRepository);
    }

    /**
     * 🔴 되돌리면 먼저 실패한다 — 펼치기를 되살리면 규칙이 아니라 그 카테고리의 상품 수만큼 남는다.
     * [JA] 🔴 展開を戻せば最初に落ちる。
     */
    @Test
    @DisplayName("🔴 카테고리 하나는 규칙 하나 — 그 카테고리의 상품이 200만 건이어도 메모리는 그대로다")
    void oneCategoryStaysOneRule() {
        assertThat(pricing.refresh()).isTrue();

        assertThat(pricing.activeRuleCount()).as("상품 수와 무관하다").isEqualTo(1);
        assertThat(pricing.rules().categories()).containsOnly(java.util.Map.entry(CATEGORY_ID, RATE));
        assertThat(pricing.rules().products()).as("카테고리의 상품을 규칙에 펼쳐 넣지 않는다").isEmpty();

        // 율은 그때 고른다 — 맵을 찾는 대신 규칙 두 개를 본다.
        // [JA] 率はその都度選ぶ — マップを引く代わりに規則を二つ見る。
        assertThat(pricing.eventDiscountOf(7L, CATEGORY_ID)).isEqualTo(RATE);
        assertThat(pricing.eventDiscountOf(7L, 99L)).as("다른 카테고리는 0").isZero();
    }

    /**
     * 🔴 상품 리포지터리를 <b>아예 받지 않는다</b>. 생성자에 없으면 펼칠 방법이 없다 — 주석이 아니라 구조로 막는다.
     * 되돌리려면 이 시험이 먼저 걸린다.
     * [JA] 🔴 商品リポジトリを受け取らない。コンストラクタになければ展開しようがない。
     */
    @Test
    @DisplayName("🔴 EventPricing 은 상품 리포지터리를 받지 않는다 — 펼칠 방법 자체가 없다")
    void doesNotTakeTheProductRepository() {
        assertThat(EventPricing.class.getDeclaredConstructors())
                .as("생성자는 하나").hasSize(1);
        assertThat(EventPricing.class.getDeclaredConstructors()[0].getParameterTypes())
                .as("EventRepository 하나만 받는다")
                .containsExactly(EventRepository.class);
        assertThat(java.util.Arrays.stream(EventPricing.class.getDeclaredFields())
                .map(f -> f.getType().getSimpleName()))
                .as("필드에도 상품 리포지터리가 없다")
                .doesNotContain("ProductRepository");
    }

    /**
     * 🔴 화면 DTO 에도 카테고리 기획전이 얹힌다 — {@code apply} 가 {@code dto.getCategory().getId()} 로 율을 고른다.
     * 여기가 빠지면 목록 · 상세 화면만 정가가 되고, 결제 금액(convertToDto)과도 어긋난다.
     * [JA] 🔴 画面 DTO にもカテゴリ企画展が載る — apply が DTO のカテゴリ id で率を選ぶ。
     */
    @Test
    @DisplayName("🔴 DTO 의 카테고리로 율을 고른다 — 상품 지정이 없어도 카테고리 기획전이 얹힌다")
    void appliesTheCategoryRateToTheDto() {
        pricing.refresh();

        com.project.common.dto.ProductDto inTheEvent = dtoWithCategory(CATEGORY_ID, 10);
        com.project.common.dto.ProductDto outside = dtoWithCategory(99L, 10);

        pricing.apply(inTheEvent);
        pricing.apply(outside);

        assertThat(inTheEvent.getSkus().get(0).getDiscount()).as("카테고리 기획전이 얹힌다").isEqualTo(RATE);
        assertThat(outside.getSkus().get(0).getDiscount()).as("다른 카테고리는 상시 할인 그대로").isEqualTo(10);
    }

    /**
     * 🔴 DTO 에 카테고리가 없으면 카테고리 기획전이 <b>조용히</b> 빠진다 — 터지지 않는다. 그래서 매퍼가 늘 채우는지를
     * {@code EventPricingCategoryGuardTest} 가 따로 고정한다.
     * [JA] 🔴 DTO にカテゴリがなければ黙って抜ける — 落ちはしない。
     */
    @Test
    @DisplayName("🔴 DTO 에 카테고리가 없으면 조용히 빠진다 — 터지지는 않는다(매퍼가 늘 채우는지는 가드가 본다)")
    void aDtoWithoutACategoryLosesTheRateQuietly() {
        pricing.refresh();

        com.project.common.dto.ProductDto noCategory = dtoWithCategory(null, 10);

        pricing.apply(noCategory);

        assertThat(noCategory.getSkus().get(0).getDiscount()).isEqualTo(10);
    }

    /** 상품 7 의 DTO — 카테고리 id 와 상시 할인만 정한다({@code categoryId} 가 {@code null} 이면 카테고리를 담지 않는다). */
    // [JA] 商品 7 の DTO — カテゴリ id と常時割引だけを決める(categoryId が null ならカテゴリを入れない)。
    private static com.project.common.dto.ProductDto dtoWithCategory(Long categoryId, int baseDiscount) {
        return com.project.common.dto.ProductDto.builder()
                .id("7")
                .category(categoryId == null ? null
                        : com.project.common.dto.CategoryDto.builder().id(Long.toString(categoryId)).build())
                .skus(new java.util.ArrayList<>(List.of(
                        com.project.common.dto.ProductSkuDto.builder().discount(baseDiscount).build())))
                .build();
    }

    /**
     * 🔴 색인 이벤트는 <b>카테고리 id 만</b> 싣는다. 여기서 상품을 펼치면 앱 힙에 200만 건이 올라온다 — 없앤 비용이 그대로
     * 돌아온다. 대기열이 SQL 한 문장으로 넣는다({@code SearchIndexQueue.enqueueByCategories}).
     * [JA] 🔴 索引イベントはカテゴリ id だけ載せる。ここで展開すればヒープに戻ってくる。
     */
    @Test
    @DisplayName("🔴 색인 이벤트에 카테고리는 id 만 — 상품으로 펼쳐 싣지 않는다")
    void indexEventCarriesCategoryIdsOnly() {
        List<EventPricing.DiscountsChanged> published = new java.util.ArrayList<>();
        pricing.setEventPublisher(e -> {
            if (e instanceof EventPricing.DiscountsChanged d) {
                published.add(d);
            }
        });

        // [JA] 最初の読み込みは知らせない(以前の値がない)。
        pricing.refresh();  // 첫 읽기는 알리지 않는다(이전 값이 없다)
        assertThat(published).as("기동 때의 첫 읽기는 알리지 않는다").isEmpty();

        // 기획전이 끝난다 — 그 카테고리 상품의 화면 가격이 모두 바뀌므로 다시 색인해야 한다.
        // [JA] 企画展が終わる — そのカテゴリの商品の画面価格がすべて変わるので再索引が要る。
        when(eventRepository.activeCategoryDiscounts()).thenReturn(List.of());
        assertThat(pricing.refresh()).isTrue();

        assertThat(published).hasSize(1);
        assertThat(published.get(0).categoryIds()).containsExactly(CATEGORY_ID);
        assertThat(published.get(0).productIds()).as("상품으로 펼치지 않는다").isEmpty();
    }
}
