package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.netflix.appinfo.ApplicationInfoManager;
import com.netflix.appinfo.InstanceInfo;
import com.netflix.appinfo.InstanceInfo.InstanceStatus;
import com.project.catalog_service.model.Category;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 기동 때 검색 데우기(SearchWarmup) — 무엇을 데우는가 · 시간 상한 · 실패해도 뜬다 · <b>무엇이 실패하든 Eureka UP</b>.
 * UP 을 빠뜨리면 catalog 가 STARTING 으로 남아 게이트웨이 · cart · order 가 catalog 를 찾지 못한다(옛 파드가 내려가면 전부 실패).
 * [JA] 起動時の検索ウォームアップ — 何を温めるか · 時間上限 · 失敗しても起動する · 何が失敗しても Eureka を UP に。
 */
@DisplayName("기동 때 검색 데우기 — 계획 · 시간 상한 · 실패 · Eureka UP")
class SearchWarmupTest {

    private final SearchService search = mock(SearchService.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final ApplicationInfoManager aim = mock(ApplicationInfoManager.class);
    private final InstanceInfo info = mock(InstanceInfo.class);
    private final List<Long> slept = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private SearchWarmup warmup(boolean enabled, boolean withEureka) {
        ObjectProvider<ApplicationInfoManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(withEureka ? aim : null);
        when(aim.getInfo()).thenReturn(info);
        when(info.getStatus()).thenReturn(InstanceStatus.STARTING);
        List<Category> all = List.of(cat(9L), cat(2L), cat(5L), cat(1L));
        when(categories.findAll()).thenReturn(all);
        SearchWarmup w = new SearchWarmup(search, categories, provider, enabled, Duration.ofSeconds(60), Duration.ofSeconds(45), 3,
                List.of("shirt", " shoes ", ""));
        w.sleeper = slept::add;
        return w;
    }

    private static Category cat(long id) {
        Category c = mock(Category.class);
        when(c.getCategoryId()).thenReturn(id);
        return c;
    }

    @Test
    @DisplayName("계획 — 번호가 작은 카테고리 셋 × (목록 · 가격 0 ~ 300 · 성별 Men · 사이즈 M) + 이름 검색어(빈 것 빼고) · 메뉴 없이 · 캐시 없는 경로로")
    void planCoversSlowShapes() {
        SearchWarmup w = warmup(true, true);
        List<SearchParamsRequest> plan = w.plan();
        assertThat(plan).hasSize(3 * 4 + 2);
        assertThat(plan.stream().map(SearchParamsRequest::getCategory).filter(java.util.Objects::nonNull).distinct())
                .containsExactly("1", "2", "5");
        assertThat(plan).anySatisfy(p -> {
            assertThat(p.getLowPrice()).isZero();
            assertThat(p.getHighPrice()).isEqualByComparingTo("300");
        });
        assertThat(plan).anySatisfy(p -> assertThat(p.getGender()).isEqualTo("^Men"));
        assertThat(plan).anySatisfy(p -> assertThat(p.getSize()).isEqualTo("^M"));
        assertThat(plan).extracting(SearchParamsRequest::getSearch).contains("shirt", "shoes");
        assertThat(plan).allSatisfy(p -> assertThat(p.isIncludeFilters()).isFalse());

        w.run(null);
        verify(search, times(14)).searchUncached(any());
        verify(search, never()).searchProducts(any(), any());
    }

    @Test
    @DisplayName("🔴 시간 상한 — 넘으면 남은 검색은 건너뛴다(준비가 끝없이 늦어지지 않게)")
    void stopsAtBudget() {
        SearchWarmup w = warmup(true, true);
        AtomicLong now = new AtomicLong();
        w.nanoClock = now::get;
        when(search.searchUncached(any())).thenAnswer(i -> {
            now.addAndGet(Duration.ofSeconds(25).toNanos());
            return null;
        });
        SearchWarmup.Result r = w.warm();
        assertThat(r.ran()).isEqualTo(3);
        assertThat(r.skipped()).isEqualTo(14 - 3);
    }

    @Test
    @DisplayName("실패는 무엇이었는지 한 줄로 — 카테고리 · 가격 · 성별 · 사이즈 · 검색어(2026-12-05 운영: '실패 2' 만 남아 SQL 취소 시각으로 거꾸로 맞췄다)")
    void failureLineNamesTheSearch() {
        SearchWarmup w = warmup(true, true);
        List<String> lines = w.plan().stream().map(SearchWarmup::describe).toList();
        assertThat(lines).contains("카테고리 1", "카테고리 1 · 가격 0~300", "카테고리 2 · 성별 ^Men", "카테고리 5 · 사이즈 ^M", "검색어 shirt");
        assertThat(lines).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("🔴 데우기가 모두 실패해도 뜨고, Eureka 는 UP 이 된 뒤 게이트웨이가 알 시간을 기다린다")
    void failuresStillMarkUp() {
        SearchWarmup w = warmup(true, true);
        when(search.searchUncached(any())).thenThrow(new IllegalStateException("db down"));
        when(categories.findAll()).thenThrow(new IllegalStateException("db down"));
        w.run(null);
        verify(aim).setInstanceStatus(InstanceStatus.UP);
        assertThat(slept).containsExactly(45_000L);
    }

    @Test
    @DisplayName("끄면 데우지 않지만 UP 은 한다 · 이미 UP 이면 기다리지 않는다 · Eureka 가 없으면(시험 · 단독) 데우기만")
    void disabledAlreadyUpAndNoEureka() {
        SearchWarmup off = warmup(false, true);
        off.run(null);
        verify(search, never()).searchUncached(any());
        verify(aim).setInstanceStatus(InstanceStatus.UP);

        slept.clear();
        SearchWarmup up = warmup(true, true);
        when(info.getStatus()).thenReturn(InstanceStatus.UP);
        up.run(null);
        assertThat(slept).isEmpty();

        SearchWarmup none = warmup(true, false);
        none.run(null);
        assertThat(slept).isEmpty();
    }
}
