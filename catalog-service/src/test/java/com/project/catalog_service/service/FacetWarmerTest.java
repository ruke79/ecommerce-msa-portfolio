package com.project.catalog_service.service;

import com.project.common.dto.ProductDetailsDto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 필터 메뉴 미리 채우기 — 모든 카테고리의 메뉴 넷을 손님보다 먼저, 새것은 건너뛰고, 한 카테고리의 실패가 나머지를 막지 않는다.
 *
 * <p>🐛 2026-11-21 운영 읽기 천장(docs/95 §5-1): 메뉴 계산(카테고리마다 약 100초)을 첫 방문이 맡아 그동안 첫 쪽 검색이 1.5초를 기다렸다.
 * [JA] フィルターメニューの事前計算 — 全カテゴリを客より先に、新しいものは飛ばし、一つの失敗が残りを止めない。
 */
@DisplayName("필터 메뉴 미리 채우기")
class FacetWarmerTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final ConcurrentMapCacheManager caches = new ConcurrentMapCacheManager();
    private final FacetQueries q = mock(FacetQueries.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);

    private SearchFilterFacets facets() {
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
        return new SearchFilterFacets(q, caches, Runnable::run, Duration.ofHours(6), Duration.ofMillis(500), clock);
    }

    private static SearchResultDto empty() {
        return SearchResultDto.builder().colors(List.of()).sizes(List.of()).details(List.of()).brandsDB(List.of()).build();
    }

    @Test
    @DisplayName("🔴 모든 카테고리의 메뉴 넷을 채운다 — 그 뒤 첫 방문은 기다리지 않고 메뉴가 있다 · 다시 돌면 새것이라 질의 0")
    void warmsEveryCategoryThenSkipsFreshOnes() {
        when(categories.findAllCategoryIds()).thenReturn(List.of(1L, 2L));
        when(q.brands(1L)).thenReturn(List.of("a"));
        when(q.colors(2L)).thenReturn(List.of("Red"));
        SearchFilterFacets f = facets();
        FacetWarmer warmer = new FacetWarmer(f, categories, 5);

        warmer.warmAll();
        for (long id : new long[] {1L, 2L}) {
            verify(q).brands(id);
            verify(q).colors(id);
            verify(q).sizes(id);
            verify(q).details(id);
        }
        SearchParamsRequest p = new SearchParamsRequest() { };
        p.setCategory("2");
        p.setIncludeFilters(true);
        assertThat(f.attach(empty(), p).getColors()).as("채워 둔 메뉴").containsExactly("Red");

        warmer.warmAll();
        verify(q, times(1)).brands(1L);
        verify(q, times(1)).sizes(2L);

        now.addAndGet(Duration.ofHours(7).toMillis());
        warmer.warmAll();
        verify(q, times(2)).brands(1L);
    }

    @Test
    @DisplayName("한 카테고리의 질의가 실패해도 나머지 카테고리는 채운다")
    void oneFailureDoesNotStopTheRest() {
        when(categories.findAllCategoryIds()).thenReturn(List.of(1L, 2L));
        when(q.sizes(1L)).thenThrow(new IllegalStateException("db"));
        new FacetWarmer(facets(), categories, 5).warmAll();
        verify(q).details(2L);
        verify(q).sizes(2L);
    }

    @Test
    @DisplayName("🔴 하위 카테고리의 사이즈 · 색상도 채운다 — 그 하위를 고른 메뉴는 그 하위의 값, 검색의 0건 판정은 계산된 값만(전에는 null)")
    void warmsSubcategoriesAndMenusUseThem() {
        com.project.catalog_service.repository.jpa.data.SubcategoryRepository subs =
                org.mockito.Mockito.mock(com.project.catalog_service.repository.jpa.data.SubcategoryRepository.class);
        when(categories.findAllCategoryIds()).thenReturn(List.of(1L));
        when(subs.findAllSubcategoryIds()).thenReturn(List.of(4L));
        when(q.sizes(1L)).thenReturn(List.of("M", "250"));
        when(q.sizesBySubcategory(4L)).thenReturn(List.of("250", "260"));
        when(q.colorsBySubcategory(4L)).thenReturn(List.of("Black"));
        when(q.brandsBySubcategory(4L)).thenReturn(List.of("Kalu"));
        when(q.detailsBySubcategory(4L)).thenReturn(List.of(ProductDetailsDto.builder().name("material").value("Cotton").build()));
        when(q.brands(1L)).thenReturn(List.of("Kalu", "Arcor & Sons"));
        SearchFilterFacets f = facets();
        org.mockito.Mockito.when(q.sizesBySubcategory(9L)).thenReturn(List.of("S"));
        assertThat(f.knownSubcategorySizes(9L)).as("처음 묻는 하위 — 바로 계산이 끝나는 시험 실행기라 값이 있다").containsExactly("S");

        new FacetWarmer(f, categories, subs, 5).warmAll();
        verify(q).sizesBySubcategory(4L);
        verify(q).colorsBySubcategory(4L);
        verify(q).brandsBySubcategory(4L);
        verify(q).detailsBySubcategory(4L);
        assertThat(f.knownSubcategorySizes(4L)).containsExactly("250", "260");

        SearchParamsRequest p = new SearchParamsRequest() { };
        p.setCategory("1");
        p.setSubCategory("4");
        p.setIncludeFilters(true);
        SearchResultDto menu = f.attach(empty(), p);
        assertThat(menu.getSizes()).as("하위를 고르면 그 하위의 사이즈 — 카테고리의 M 은 없다").containsExactly("250", "260");
        assertThat(menu.getColors()).containsExactly("Black");
        assertThat(menu.getBrandsDB()).as("브랜드도 그 하위의 것").containsExactly("Kalu");
        assertThat(menu.getDetails()).extracting(ProductDetailsDto::getValue).as("상세도 그 하위의 것").containsExactly("Cotton");
        assertThat(f.knownSubcategoryBrands(4L)).containsExactly("Kalu");
        assertThat(f.knownSubcategoryDetailValues(4L)).containsExactly("Cotton");
        p.setSubCategory(null);
        assertThat(f.attach(empty(), p).getSizes()).as("하위를 고르지 않으면 카테고리 전체").containsExactly("M", "250");
    }

    @Test
    @DisplayName("🔴 전역 메뉴(카테고리 없는 검색 — 키 all)도 채운다 — 2026-12-08 운영: 목록에 없어 첫 손님이 무거운 집계 넷(67초)을 불러냈다")
    void warmsTheGlobalMenu() {
        when(categories.findAllCategoryIds()).thenReturn(List.of(1L));
        when(q.allBrands()).thenReturn(List.of("Kalu"));
        when(q.colors(null)).thenReturn(List.of("Red"));
        SearchFilterFacets f = facets();

        new FacetWarmer(f, categories, 5).warmAll();
        verify(q).allBrands();
        verify(q).colors(null);
        verify(q).sizes(null);
        verify(q).details(null);

        SearchParamsRequest p = new SearchParamsRequest() { };
        p.setIncludeFilters(true);
        SearchResultDto menu = f.attach(empty(), p);
        assertThat(menu.getBrandsDB()).as("카테고리를 고르지 않은 검색의 메뉴 — 이미 채워져 있다").containsExactly("Kalu");
        assertThat(menu.getColors()).containsExactly("Red");
        verify(q, times(1)).allBrands();
    }

    @Test
    @DisplayName("🔴 미리 채우기는 손님 문턱보다 먼저 다시 계산한다 — 손님 요청이 재계산을 부르지 않는다(refresh-after 6시간 · ahead 2시간 → 4시간)")
    void warmerRefreshesBeforeCustomersSeeStale() {
        when(categories.findAllCategoryIds()).thenReturn(List.of(1L));
        SearchFilterFacets f = facets();
        FacetWarmer warmer = new FacetWarmer(f, categories, 5);
        warmer.warmAll();
        verify(q, times(1)).allBrands();
        verify(q, times(1)).brands(1L);

        SearchParamsRequest p = new SearchParamsRequest() { };
        p.setIncludeFilters(true);
        now.addAndGet(Duration.ofHours(5).toMillis());   // 손님 문턱(6시간) 안 · 미리 채우기 문턱(4시간) 밖 [JA] 客のしきい値(6 時間)内 · 事前計算のしきい値(4 時間)外
        f.attach(empty(), p);
        verify(q, times(1)).allBrands();   // 손님은 새것으로 본다 — 다시 계산 없음 [JA] 客は新しいと見る — 再計算なし

        warmer.warmAll();
        verify(q, times(2)).allBrands();   // warmer 는 먼저 다시 계산 [JA] warmer は先に再計算
        verify(q, times(2)).brands(1L);

        now.addAndGet(Duration.ofHours(2).toMillis());   // 처음부터 7시간 — 옛 계산이었다면 손님이 불러냈을 시각 [JA] 最初から 7 時間 — 以前の計算なら客が呼び出した時刻
        f.attach(empty(), p);
        verify(q, times(2)).allBrands();   // warmer 가 2시간 전에 새로 했다 — 손님은 부르지 않는다 [JA] warmer が 2 時間前に新しくした — 客は呼ばない
    }

    @Test
    @DisplayName("미리 채우기 문턱은 refresh-after 의 절반 아래로 내려가지 않는다 · 음수는 거절")
    void warmThresholdIsBounded() {
        SearchFilterFacets f = facets();
        assertThat(f.warmThresholdMillis()).isEqualTo(Duration.ofHours(4).toMillis());
        assertThat(f.warmAhead(Duration.ofHours(5)).warmThresholdMillis()).isEqualTo(Duration.ofHours(3).toMillis());
        assertThat(f.warmAhead(Duration.ZERO).warmThresholdMillis()).as("0 이면 예전처럼 같은 문턱").isEqualTo(Duration.ofHours(6).toMillis());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> f.warmAhead(Duration.ofHours(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("한 바퀴가 손님보다 먼저 계산하는 폭(2시간)보다 길면 경고 — 그 폭이 조용히 사라지지 않게")
    void warnsWhenACycleOutlastsTheLead() {
        when(categories.findAllCategoryIds()).thenReturn(List.of(1L));
        SearchFilterFacets f = facets();
        FacetWarmer warmer = new FacetWarmer(f, categories, 5);
        warmer.warmAll();
        assertThat(warmer.slowCycles()).as("빠른 한 바퀴").isZero();

        now.addAndGet(Duration.ofHours(7).toMillis());   // 모두 낡게 — 다시 계산하는 한 바퀴 [JA] すべて古く — 再計算する一周
        when(q.brands(1L)).thenAnswer(inv -> {
            now.addAndGet(Duration.ofHours(2).toMillis());   // 한 칸이 2시간 — 한 바퀴가 폭을 넘는다 [JA] 一枠が 2 時間 — 一周が幅を超える
            return List.of("a");
        });
        warmer.warmAll();
        assertThat(warmer.slowCycles()).isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 손님 쪽 문턱은 그대로(refresh-after) — 미리 채우기 문턱(4시간)과 손님 문턱(6시간) 사이의 요청은 재계산을 맡기지도 않는다")
    void customerThresholdIsNotPulledEarlier() {
        when(categories.findAllCategoryIds()).thenReturn(List.of());
        java.util.concurrent.atomic.AtomicInteger submitted = new java.util.concurrent.atomic.AtomicInteger();
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
        SearchFilterFacets f = new SearchFilterFacets(q, caches, r -> { submitted.incrementAndGet(); r.run(); },
                Duration.ofHours(6), Duration.ofMillis(500), clock);
        new FacetWarmer(f, categories, 5).warmAll();
        int afterWarm = submitted.get();
        assertThat(afterWarm).as("전역 메뉴 넷").isEqualTo(4);

        SearchParamsRequest p = new SearchParamsRequest() { };
        p.setIncludeFilters(true);
        now.addAndGet(Duration.ofHours(5).toMillis());
        f.attach(empty(), p);
        assertThat(submitted.get()).as("5시간 — 손님에게는 새것: 실행기 · 맡기를 건드리지 않는다").isEqualTo(afterWarm);
        now.addAndGet(Duration.ofHours(2).toMillis());
        f.attach(empty(), p);
        assertThat(submitted.get()).as("7시간 — 손님 문턱을 넘었다: 그때는 맡긴다").isEqualTo(afterWarm + 4);
    }
}
