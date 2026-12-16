package com.project.userservice.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.repository.jpa.ReviewRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 상품 평점 대사 — 매일 리뷰에서 평균을 다시 계산해 catalog 에 보낸다 (docs/57 §13).
 *
 * <p>평점은 리뷰가 바뀔 때 {@code ReviewService.publishRating} 이 보낸다. 그 호출이 실패하면 리뷰는 남기고 경고만 남기므로
 * (docs/57 §3), <b>그 뒤로 리뷰가 없는 상품은 평점이 어긋난 채 남는다.</b> 평점은 리뷰에서 언제든 다시 계산할 수 있는 파생
 * 값이라, 주기적으로 전부 다시 보내는 것이 가장 단순한 복구다.
 *
 * <p>레플리카가 여럿이어도 회차 임대로 한 파드만 돈다(SchedulerLease). 🐛 예전에는 파드마다 같은 시각에 돌아 catalog 에 상품마다 같은
 * 값을 두 번 보냈다 — 멱등이라 결과는 같았지만 호출이 파드 수만큼 늘었다. 리뷰가 하나도 남지 않은 상품은
 * 여기서 보이지 않는다 — 마지막 리뷰를 지울 때 0 을 보내고(ReviewService.deleteReview), 그것이 실패한 경우만 남는다.
 *
 * <p>[JA] 商品評価の突き合わせ — 毎日レビューから平均を計算し直して catalog に送る(docs/57 §13)。
 * <p>評価はレビューが変わるとき ReviewService.publishRating が送る。その呼び出しが失敗するとレビューは残して警告だけ残すので(docs/57 §3)、<b>その後レビューのない商品は評価がずれたまま残る。</b>
 * 評価はレビューからいつでも再計算できる派生値なので、定期的に全部送り直すのが最も単純な復旧である。
 * <p>レプリカが複数でも回のリースで一つのポッドだけが回る(SchedulerLease)。🐛 以前はポッドごとに同じ時刻に回り catalog に商品ごと同じ値を二回送っていた — 冪等なので結果は同じだったが呼び出しがポッド数だけ増えた。
 * レビューが一つも残っていない商品はここでは見えない — 最後のレビューを消すとき 0 を送り(ReviewService.deleteReview)、それが失敗した場合だけ残る。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewRatingReconciler {

    private final ReviewRepository reviewRepository;
    private final CatalogServiceClient catalogServiceClient;
    private final SchedulerLease lease;

    /**
     * 회차 임대(V17 users.scheduler_lock) — 레플리카가 여럿이어도 하루 한 번은 한 파드만 돈다. <b>끝나도 풀지 않는다</b>: 풀면 시계가
     * 몇 초 늦은 다른 파드가 같은 회차를 다시 돈다. 여섯 시간 뒤 저절로 풀리고, 다음 회차는 하루 뒤라 겹치지 않는다.
     *
     * <p>🐛 예전: 한 시간이었다 — 2026-12-16 실습에서 상품 431,011개 한 회차가 66분 57초라 회차가 임대보다 길었다(다른 파드가 그 사이
     * 회차를 다시 잡을 수 있었다, docs/122 §9-1). 이제 묶음이라 몇 분이지만, 임대는 회차 길이보다 넉넉히 둔다 — 하루보다는 짧게.
     */
    // [JA] 回のリース — 終わっても解放しない。以前は 1 時間で、実習の一回(67 分)より短かった。今は一括で数分だが、リースは回より十分長く(一日より短く)。
    static final String LEASE = "review-rating-reconcile";
    static final java.time.Duration LEASE_FOR = java.time.Duration.ofHours(6);

    /** 한 번에 보내는 상품 수 — catalog 의 상한(RatingBatchService.MAX_BATCH = 1,000)보다 작게. */
    // [JA] 一度に送る商品数 — catalog の上限(RatingBatchService.MAX_BATCH = 1,000)より小さく。
    static final int BATCH = 500;

    @Value("${review.rating-reconcile.enabled:true}")
    private boolean enabled = true;

    /**
     * @param sent    catalog 가 받은 상품 수
     * @param failed  보내지 못한 상품 수(묶음째 실패) — 다음 회차가 다시 보낸다
     * @param changed 그중 catalog 의 별점이 실제로 바뀐 수(같은 값은 쓰지 않는다)
     * [JA] sent: catalog が受け取った商品数 · failed: 送れなかった商品数(束ごとの失敗) — 次の回がまた送る ·
     * changed: そのうち catalog の評点が実際に変わった数(同じ値は書かない)
     */
    public record Result(int sent, int failed, int changed) {}

    @Scheduled(cron = "${review.rating-reconcile.cron:0 40 18 * * *}", zone = "UTC")
    public void scheduled() {
        if (!enabled || !acquired()) {
            return;
        }
        try {
            Result r = reconcile();
            if (r.failed() > 0) {
                log.warn("평점 대사: 보냄={} 바뀜={} 실패={} — 다음 회차에 다시 보낸다", r.sent(), r.changed(), r.failed());
            } else {
                log.info("평점 대사: 보냄={} 바뀜={}", r.sent(), r.changed());
            }
        } catch (Exception e) {
            // 예외로 스케줄러 스레드가 죽으면 이후 회차가 사라진다.
            // [JA] 例外でスケジューラスレッドが死ぬと以降の回が消える。
            log.error("평점 대사 실패: {}", e.toString());
        }
    }

    /** 임대를 못 잡거나(다른 파드가 이 회차를 돈다) 임대 확인이 실패하면 건너뛴다 — 다음 회차가 같은 일을 한다. */
    // [JA] リースを取れないか(別のポッドがこの回を回す)リース確認が失敗したら飛ばす — 次の回が同じ仕事をする。
    private boolean acquired() {
        try {
            if (lease.tryAcquire(LEASE, LEASE_FOR)) {
                return true;
            }
            log.info("평점 대사 — 다른 파드가 이 회차를 돈다. 건너뛴다.");
        } catch (Exception e) {
            log.warn("평점 대사 임대를 확인하지 못했다 — 이번 회차는 건너뛴다: {}", e.toString());
        }
        return false;
    }

    /**
     * 리뷰가 있는 모든 상품의 평균을 {@link #BATCH} 개씩 묶어 catalog 에 보낸다. 한 묶음의 실패가 나머지를 막지 않는다.
     *
     * <p>🐛 예전: 상품마다 {@code updateRating} 한 번씩, 순서대로 — 431,011개에 66분 57초(초당 약 107, docs/122 §9-1).
     */
    // [JA] レビューのある全商品の平均を BATCH 件ずつまとめて送る。一つの束の失敗が残りを止めない。以前は商品ごとに一回(67 分)。
    public Result reconcile() {
        List<Object[]> rows = reviewRepository.averageRatingByProduct();
        int sent = 0;
        int failed = 0;
        int changed = 0;
        for (int from = 0; from < rows.size(); from += BATCH) {
            List<Object[]> chunk = rows.subList(from, Math.min(rows.size(), from + BATCH));
            List<CatalogServiceClient.RatingUpdate> updates = new ArrayList<>(chunk.size());
            for (Object[] row : chunk) {
                float rating = row[1] == null ? 0F : ((Number) row[1]).floatValue();
                updates.add(new CatalogServiceClient.RatingUpdate((Long) row[0], rating));
            }
            try {
                CatalogServiceClient.RatingBatchResult r = catalogServiceClient.updateRatings(updates);
                sent += r.received() - r.rejected();
                failed += r.rejected();
                changed += r.changed();
            } catch (RuntimeException e) {
                failed += updates.size();
                log.warn("평점 대사 묶음 실패: {}개 ({})", updates.size(), e.getClass().getSimpleName());
            }
        }
        return new Result(sent, failed, changed);
    }
}
