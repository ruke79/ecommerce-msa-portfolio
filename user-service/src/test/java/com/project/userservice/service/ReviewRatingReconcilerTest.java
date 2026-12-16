package com.project.userservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.client.CatalogServiceClient.RatingBatchResult;
import com.project.userservice.client.CatalogServiceClient.RatingUpdate;
import com.project.userservice.repository.jpa.ReviewRepository;

/**
 * 평점 대사 — 리뷰에서 평균을 다시 계산해 보낸다. 반영이 한 번 실패한 상품도 다음 날에는 맞는다(docs/57 §13).
 *
 * <p>🐛 예전: 상품마다 한 번씩 순서대로 불러 431,011개에 한 회차 66분 57초 — 임대 1시간보다 길었다(docs/122 §9-1). 이제 묶음.
 */
// [JA] 評点の突合 — 以前は商品ごとに一回ずつ(67 分、リース 1 時間より長い)。今は BATCH 件ずつの一括。
@DisplayName("평점 대사")
class ReviewRatingReconcilerTest {

    private static List<Object[]> averages(int n) {
        List<Object[]> rows = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rows.add(new Object[] { 1_000L + i, (double) (i % 5) + 1 });
        }
        return rows;
    }

    @Test
    @DisplayName("🔴 상품마다가 아니라 BATCH 개씩 묶어 보낸다 — 모든 상품이 한 번씩, 묶음은 catalog 상한(1,000) 아래")
    void sendsInBatches() {
        ReviewRepository repo = mock(ReviewRepository.class);
        CatalogServiceClient catalog = mock(CatalogServiceClient.class);
        int n = ReviewRatingReconciler.BATCH * 2 + 201;
        when(repo.averageRatingByProduct()).thenReturn(averages(n));
        List<Integer> sizes = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        when(catalog.updateRatings(any())).thenAnswer(inv -> {
            List<RatingUpdate> u = inv.getArgument(0);
            sizes.add(u.size());
            u.forEach(x -> seen.add(x.id()));
            return new RatingBatchResult(u.size(), 3, 0);
        });

        ReviewRatingReconciler.Result r = new ReviewRatingReconciler(repo, catalog, mock(SchedulerLease.class)).reconcile();

        assertThat(sizes).containsExactly(ReviewRatingReconciler.BATCH, ReviewRatingReconciler.BATCH, 201);
        assertThat(ReviewRatingReconciler.BATCH).isLessThanOrEqualTo(1_000);
        assertThat(seen).hasSize(n);
        assertThat(r.sent()).isEqualTo(n);
        assertThat(r.changed()).isEqualTo(9);
        assertThat(r.failed()).isZero();
        verify(catalog, never()).updateRating(anyLong(), anyFloat());
    }

    @Test
    @DisplayName("🔴 한 묶음의 실패가 나머지를 막지 않는다 · catalog 가 거절한 항목은 실패로 센다 — 다음 회차가 다시 보낸다")
    void survivesBatchFailure() {
        ReviewRepository repo = mock(ReviewRepository.class);
        CatalogServiceClient catalog = mock(CatalogServiceClient.class);
        int n = ReviewRatingReconciler.BATCH * 3;
        when(repo.averageRatingByProduct()).thenReturn(averages(n));
        int[] call = {0};
        when(catalog.updateRatings(any())).thenAnswer(inv -> {
            List<RatingUpdate> u = inv.getArgument(0);
            if (call[0]++ == 1) {
                throw new RuntimeException("catalog down");
            }
            return new RatingBatchResult(u.size(), 0, 2);
        });

        ReviewRatingReconciler.Result r = new ReviewRatingReconciler(repo, catalog, mock(SchedulerLease.class)).reconcile();

        assertThat(call[0]).isEqualTo(3);
        assertThat(r.failed()).isEqualTo(ReviewRatingReconciler.BATCH + 4);
        assertThat(r.sent()).isEqualTo(2 * ReviewRatingReconciler.BATCH - 4);
    }

    @Test
    @DisplayName("🔴 회차 임대는 실습에서 잰 한 회차(66분 57초)보다 길고 하루보다 짧다 — 짧으면 다른 파드가 같은 회차를 다시 잡는다")
    void leaseOutlivesARun() {
        assertThat(ReviewRatingReconciler.LEASE_FOR).isGreaterThan(Duration.ofMinutes(67).multipliedBy(2));
        assertThat(ReviewRatingReconciler.LEASE_FOR).isLessThan(Duration.ofHours(23));
    }
}
