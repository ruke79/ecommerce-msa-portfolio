package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.project.catalog_service.dto.ContentDtos.BannerRequest;
import com.project.catalog_service.dto.ContentDtos.BannerSlot;
import com.project.catalog_service.dto.ContentDtos.BannerView;
import com.project.catalog_service.model.Banner;
import com.project.catalog_service.repository.jpa.data.BannerRepository;

/**
 * 공개 배너 캐시 — DB 질의는 줄이되 손님이 보는 결과는 캐시가 없을 때와 같아야 한다(docs/91 §4-2-2).
 * 노출 시작 · 끝은 요청마다 판정하고(캐시가 정각을 늦추지 않는다), 관리자 변경은 커밋 뒤 비운다.
 *
 * <p>[JA] 公開バナーのキャッシュ — DB 照会は減らすが、客に見える結果はキャッシュなしと同じでなければならない。
 * 開始 · 終了は要求ごとに判定し、管理者の変更はコミット後に消す。
 */
@DisplayName("공개 배너 캐시")
class BannerCacheTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 12, 0);

    private final AtomicLong ids = new AtomicLong();
    private BannerRepository repository;
    private CacheManager caches;
    private BannerService service;

    @BeforeEach
    void setUp() {
        repository = mock(BannerRepository.class);
        caches = new ConcurrentMapCacheManager(BannerService.CACHE);
        service = new BannerService(repository, caches);
        ReflectionTestUtils.setField(service, "maxVisible", 10);
    }

    @AfterEach
    void clearSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private Banner banner(String title, LocalDateTime from, LocalDateTime to) {
        return Banner.builder().bannerId(ids.incrementAndGet()).title(title).imageUrl("i")
                .published(true).startsAt(from).endsAt(to).build();
    }

    private List<String> titles(List<BannerView> views) {
        return views.stream().map(BannerView::title).toList();
    }

    @Test
    @DisplayName("두 번째 요청부터는 DB 를 읽지 않는다")
    void secondRequestIsServedFromCache() {
        when(repository.findNotEnded(any())).thenReturn(List.of(banner("상시", null, null)));

        assertThat(titles(service.visibleAt(T0))).containsExactly("상시");
        assertThat(titles(service.visibleAt(T0.plusSeconds(5)))).containsExactly("상시");

        verify(repository, times(1)).findNotEnded(any());
    }

    @Test
    @DisplayName("예약한 배너는 캐시가 있어도 시작 시각에 뜨고 끝 시각이 지나면 내려간다 — 다시 읽지 않고")
    void scheduleIsJudgedPerRequestNotAtLoad() {
        LocalDateTime start = T0.plusMinutes(1);
        LocalDateTime end = T0.plusMinutes(2);
        when(repository.findNotEnded(any())).thenReturn(List.of(banner("기획전", start, end)));

        assertThat(service.visibleAt(T0)).as("시작 전 — 캐시에 담겼지만 보이지 않는다").isEmpty();
        assertThat(titles(service.visibleAt(start))).as("시작 정각").containsExactly("기획전");
        assertThat(titles(service.visibleAt(end))).as("끝 정각까지 포함").containsExactly("기획전");
        assertThat(service.visibleAt(end.plusSeconds(1))).as("끝난 뒤").isEmpty();

        verify(repository, times(1)).findNotEnded(any());
    }

    @Test
    @DisplayName("상한은 지금 보이는 것 가운데서 센다 — 시작 전 배너가 자리를 차지하지 않는다")
    void capCountsOnlyCurrentlyVisible() {
        ReflectionTestUtils.setField(service, "maxVisible", 2);
        when(repository.findNotEnded(any())).thenReturn(List.of(
                banner("예약", T0.plusDays(1), null), banner("A", null, null), banner("B", null, null),
                banner("C", null, null)));

        assertThat(titles(service.visibleAt(T0))).containsExactly("A", "B");
    }

    @Test
    @DisplayName("관리자가 고치면 커밋 뒤에 비운다 — 커밋 전에는 비우지 않는다")
    void adminChangeEvictsAfterCommitOnly() {
        Banner b = banner("옛 이름", null, null);
        when(repository.findNotEnded(any())).thenReturn(List.of(b));
        when(repository.findById(b.getBannerId())).thenReturn(Optional.of(b));
        service.visibleAt(T0);

        TransactionSynchronizationManager.initSynchronization();
        service.update(b.getBannerId(), new BannerRequest("새 이름", "i", null, null, true, null, null));
        assertThat(caches.getCache(BannerService.CACHE).get(BannerService.KEY))
                .as("커밋 전 — 아직 비우지 않는다(비우면 다른 요청이 옛 값을 다시 담는다)").isNotNull();

        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        syncs.forEach(TransactionSynchronization::afterCommit);
        assertThat(caches.getCache(BannerService.CACHE).get(BannerService.KEY)).as("커밋 뒤 비움").isNull();

        assertThat(titles(service.visibleAt(T0))).containsExactly("새 이름");
        verify(repository, times(2)).findNotEnded(any());
    }

    @Test
    @DisplayName("만들기 · 지우기도 캐시를 비운다(트랜잭션이 없으면 바로)")
    void createAndDeleteEvict() {
        when(repository.findNotEnded(any())).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(repository.existsById(7L)).thenReturn(true);
        Cache cache = caches.getCache(BannerService.CACHE);

        service.visibleAt(T0);
        service.create(new BannerRequest("새", "i", null, null, true, null, null));
        assertThat(cache.get(BannerService.KEY)).as("만들기").isNull();

        service.visibleAt(T0);
        service.delete(7L);
        assertThat(cache.get(BannerService.KEY)).as("지우기").isNull();
    }

    @Test
    @DisplayName("캐시가 실패하면 DB 에서 읽는다 — 홈이 멈추지 않는다")
    void cacheFailureFallsBackToDatabase() {
        CacheManager broken = mock(CacheManager.class);
        Cache cache = mock(Cache.class);
        when(broken.getCache(BannerService.CACHE)).thenReturn(cache);
        when(cache.get(any(), any(java.util.concurrent.Callable.class))).thenThrow(new IllegalStateException("redis down"));
        when(repository.findNotEnded(any())).thenReturn(List.of(banner("상시", null, null)));

        BannerService s = new BannerService(repository, broken);
        ReflectionTestUtils.setField(s, "maxVisible", 10);

        assertThat(titles(s.visibleAt(T0))).containsExactly("상시");
    }

    @Test
    @DisplayName("공개 목록의 기간 판정은 엔티티의 노출 판정과 같다 — 경계 포함")
    void slotPeriodMatchesEntityRule() {
        LocalDateTime[] times = {T0.minusSeconds(1), T0, T0.plusSeconds(1)};
        LocalDateTime[] bounds = {null, T0.minusSeconds(1), T0, T0.plusSeconds(1)};
        for (LocalDateTime from : bounds) {
            for (LocalDateTime to : bounds) {
                Banner b = banner("x", from, to);
                for (LocalDateTime now : times) {
                    assertThat(BannerSlot.of(b).inPeriod(now))
                            .as("from=%s to=%s now=%s", from, to, now).isEqualTo(b.isVisibleAt(now));
                }
            }
        }
    }
}
