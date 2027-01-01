package com.project.catalog_service.understanding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.catalog_service.service.SearchService;
import com.project.common.dto.ProductDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.EvaluationContext;

@DisplayName("0건 검색의 재시도 — 0건일 때만 · 손님이 고른 조건은 그대로")
class ZeroHitRescueTest {

    static class Params extends SearchParamsRequest {
        Params(String search) {
            super();
            setSearch(search);
            setPage(1);
            setPageSize(10);
        }
    }

    private final Client flags = mock(Client.class);
    private final QueryUnderstandingService understanding = mock(QueryUnderstandingService.class);
    private final SearchService search = mock(SearchService.class);
    private final ZeroHitRescue rescue = new ZeroHitRescue(flags, understanding, search);
    private final QueryUnderstanding redShoes = new QueryUnderstanding(List.of("Running Shoes"), List.of("Red", "Pink"), List.of("270"), null,
            new BigDecimal("37"));

    private static SearchResultDto result(int n) {
        List<ProductDto> items = java.util.stream.IntStream.range(0, n).mapToObj(i -> mock(ProductDto.class)).toList();
        return SearchResultDto.builder().totalProducts(n).product(new PageImpl<>(items, PageRequest.of(0, 10), n)).build();
    }

    private void flag(String variant) {
        when(flags.getStringValue(eq(ZeroHitRescue.FLAG), eq("off"), any(EvaluationContext.class))).thenReturn(variant);
    }

    @BeforeEach
    void on() {
        flag("on");
        when(understanding.available()).thenReturn(true);
        when(understanding.understand(anyString(), anyBoolean())).thenReturn(Optional.of(redShoes));
        when(search.searchViaEs(any())).thenReturn(result(3));
    }

    @Test
    @DisplayName("🔴 해석한 조건으로 다시 찾고, 그 조건을 응답에 싣는다 — 원래 요청은 바뀌지 않는다")
    void rescues() {
        Params p = new Params("5만원 이하 빨간 러닝화");
        SearchResultDto r = rescue.rescue(result(0), p);

        assertThat(r.getProduct().getContent()).hasSize(3);
        assertThat(r.getUnderstood()).isEqualTo(redShoes);
        ArgumentCaptor<SearchParamsRequest> again = ArgumentCaptor.forClass(SearchParamsRequest.class);
        verify(search).searchViaEs(again.capture());
        assertThat(again.getValue().understoodTypes()).containsExactly("Running Shoes");
        assertThat(again.getValue().getColorFamily()).isEqualTo("Red|Pink");
        assertThat(again.getValue().getSize()).isEqualTo("270");
        assertThat(again.getValue().getHighPrice()).isEqualByComparingTo("37");
        assertThat(p.understoodTypes()).isEmpty();
        assertThat(p.getColorFamily()).isNull();
    }

    @Test
    @DisplayName("🔴 결과가 있던 검색 · 검색어 없는 목록 · 키 없는 배포 · 플래그 off 는 해석하지 않는다")
    void onlyZeroHits() {
        SearchResultDto some = result(1);
        assertThat(rescue.rescue(some, new Params("shoes"))).isSameAs(some);
        SearchResultDto none = result(0);
        assertThat(rescue.rescue(none, new Params(null))).isSameAs(none);
        flag("off");
        assertThat(rescue.rescue(none, new Params("shoes"))).isSameAs(none);
        verify(understanding, never()).understand(any(), anyBoolean());

        org.mockito.Mockito.clearInvocations(flags);
        when(understanding.available()).thenReturn(false);
        assertThat(rescue.rescue(none, new Params("shoes"))).isSameAs(none);
        verifyNoInteractions(flags);
    }

    @Test
    @DisplayName("🔴 손님이 고른 색 · 사이즈 · 가격은 해석이 덮지 않는다 — 가격은 한쪽만 골라도 해석을 섞지 않는다")
    void ownFiltersWin() {
        Params p = new Params("빨간 러닝화");
        p.setColor("^#1D4ED8");
        p.setSize("^260");
        p.setLowPrice(new BigDecimal("50"));
        SearchParamsRequest a = ZeroHitRescue.apply(p, redShoes);
        assertThat(a.getColor()).isEqualTo("^#1D4ED8");
        assertThat(a.getColorFamily()).isNull();
        assertThat(a.getSize()).isEqualTo("^260");
        assertThat(a.getLowPrice()).isEqualByComparingTo("50");
        assertThat(a.getHighPrice()).isNull();

        assertThat(rescue.rescue(result(0), p).getUnderstood()).as("쓰지 않은 해석은 화면에 보이지 않는다")
                .isEqualTo(new QueryUnderstanding(List.of("Running Shoes"), null, null, null, null));
    }

    @Test
    @DisplayName("🔴 손님이 해석을 껐으면(exact) 해석하지 않는다 — 0건 그대로")
    void exactSearch() {
        Params p = new Params("빨간 러닝화");
        p.setExact(true);
        SearchResultDto none = result(0);
        assertThat(rescue.rescue(none, p)).isSameAs(none);
        verifyNoInteractions(flags);
        verify(understanding, never()).understand(any(), anyBoolean());
    }

    @Test
    @DisplayName("🔴 상점에 없는 물건 · 다시 찾아도 0건 · ES 가 못 맡음 · 예외 — 원래 답 그대로")
    void keepsTheOriginalAnswer() {
        SearchResultDto none = result(0);
        when(search.searchViaEs(any())).thenReturn(result(0));
        assertThat(rescue.rescue(none, new Params("shoes"))).isSameAs(none);
        when(search.searchViaEs(any())).thenReturn(null);
        assertThat(rescue.rescue(none, new Params("shoes"))).isSameAs(none);
        when(search.searchViaEs(any())).thenThrow(new IllegalStateException("boom"));
        assertThat(rescue.rescue(none, new Params("shoes"))).isSameAs(none);

        org.mockito.Mockito.clearInvocations(search);
        when(understanding.understand(anyString(), anyBoolean())).thenReturn(Optional.of(new QueryUnderstanding(List.of(), List.of("Red"), null, null, null)));
        assertThat(rescue.rescue(none, new Params("unicorn"))).isSameAs(none);
        verify(search, never()).searchViaEs(any());
    }

    @Test
    @DisplayName("🔴 2쪽부터는 모델을 부르지 않는다 — 해석은 캐시에서만")
    void laterPagesUseTheCache() {
        Params p = new Params("빨간 러닝화");
        p.setPage(2);
        rescue.rescue(result(0), p);
        verify(understanding).understand(anyString(), eq(false));
    }

    @Test
    @DisplayName("🔴 해석을 얹은 복사본은 나머지 칸을 모두 옮긴다 — 새 칸을 더하고 복사를 빠뜨리면 여기서 걸린다")
    void copyKeepsEveryField() throws Exception {
        Params p = new Params("shoes");
        for (java.lang.reflect.Field f : SearchParamsRequest.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            f.setAccessible(true);
            if (f.getType() == String.class) {
                f.set(p, "v-" + f.getName());
            } else if (f.getType() == BigDecimal.class) {
                f.set(p, BigDecimal.valueOf(f.getName().hashCode()));
            } else if (f.getType() == int.class) {
                f.set(p, 7);
            } else if (f.getType() == float.class) {
                f.set(p, 3f);
            } else if (f.getType() == boolean.class) {
                f.set(p, !f.getBoolean(p));
            }
        }
        SearchParamsRequest c = p.understoodAs(List.of("Tent"), p.getColorFamily(), p.getSize(), p.getLowPrice(), p.getHighPrice());
        for (java.lang.reflect.Field f : SearchParamsRequest.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType() == List.class) {
                continue;   // 펼친 색은 검색 직전에 다시 펼친다 · 상품 종류는 새로 준 값
                // [JA] 展開した色は検索の直前にもう一度展開する · 商品種類は新しく渡した値
            }
            f.setAccessible(true);
            assertThat(f.get(c)).as(f.getName()).isEqualTo(f.get(p));
        }
        assertThat(c.understoodTypes()).containsExactly("Tent");
    }
}
