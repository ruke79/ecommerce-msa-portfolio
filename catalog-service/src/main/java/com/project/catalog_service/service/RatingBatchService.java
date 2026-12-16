package com.project.catalog_service.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.project.catalog_service.search.SearchIndexQueue;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;

/**
 * 별점 묶음 반영 — user-service 의 매일 재조정(ReviewRatingReconciler)이 상품 수백 개의 평균을 한 번에 보낸다(docs/122 R4).
 *
 * <p>🐛 예전: 상품마다 {@code PUT /api/product/rating} 한 번씩, 순서대로 — 그때마다 UPDATE · 색인 대기열 · 캐시 맞추기 · {@code findById}.
 * 리뷰 달린 상품 431,011개에 한 회차 66분 57초(2026-12-16 실습, docs/122 §9-1) — 회차 임대 1시간보다 길었다.
 *
 * <p>이제 한 문장으로 <b>값이 바뀐 행만</b> 고치고(같은 값이면 쓰지 않는다 — 대부분의 날은 거의 그대로다), 바뀐 상품만 색인 대기열에
 * 한 문장으로 넣고 그 상품의 캐시만 지운다. 목록 · 검색 캐시를 비우지 않는 것은 한 건짜리 {@code updateRating} 과 같다(RatingCacheTest).
 */
// [JA] 評点の一括反映 — 一文で値が変わった行だけを更新し、変わった商品だけを索引キューへ入れてその商品のキャッシュだけを消す。
//      以前は商品ごとに一回ずつ呼び、431,011 商品で一回 67 分(実習、docs/122 §9-1)だった。
@Slf4j
@Service
public class RatingBatchService {

    /** 한 번에 받는 상한 — 보내는 쪽(user-service)은 500 개씩 묶는다. */
    // [JA] 一度に受け取る上限 — 送る側(user-service)は 500 件ずつまとめる。
    public static final int MAX_BATCH = 1_000;

    /** 같은 값으로 보는 차이 — float4 와 평균 계산의 반올림 차이로 매일 모든 행을 다시 쓰지 않게. */
    // [JA] 同じ値とみなす差 — float4 と平均計算の丸め差で毎日全行を書き直さないように。
    static final double SAME_WITHIN = 0.0005;

    /**
     * 바뀐 행만 고치고 그 행의 id · slug · 이름을 돌려받는다. {@code IS NULL} 은 옛 스키마의 별점 없는 행(V5 의 ADD COLUMN).
     * [JA] 変わった行だけを更新し、その行の id · slug · 名前を受け取る。IS NULL は古いスキーマの評点なしの行(V5 の ADD COLUMN)。
     */
    static final String UPDATE_CHANGED = "UPDATE product.product p SET rating = v.rating"
            + " FROM unnest(CAST(:ids AS bigint[]), CAST(:ratings AS real[])) AS v(id, rating)"
            + " WHERE p.product_id = v.id AND (p.rating IS NULL OR abs(p.rating - v.rating) > " + SAME_WITHIN + ")"
            + " RETURNING p.product_id, p.slug, p.name";

    public record RatingUpdate(Long id, float rating) {
    }

    public record Result(int received, int changed, int rejected) {
    }

    @PersistenceContext(unitName = "dataPersistenceUnit")
    private EntityManager em;

    private final TransactionTemplate tx;
    private final ObjectProvider<SearchIndexQueue> searchIndexQueue;
    private final CacheManager cacheManager;

    public RatingBatchService(PlatformTransactionManager transactionManager,
            ObjectProvider<SearchIndexQueue> searchIndexQueue, CacheManager cacheManager) {
        this.tx = new TransactionTemplate(transactionManager);
        this.searchIndexQueue = searchIndexQueue;
        this.cacheManager = cacheManager;
    }

    /** 별점으로 받을 수 있는 값인가 — 한 건짜리 경로와 같은 규칙(0 ~ 5, NaN 아님). */
    // [JA] 評点として受け取れる値か — 一件のパスと同じ規則(0 〜 5、NaN でない)。
    static boolean valid(RatingUpdate u) {
        return u != null && u.id() != null && Float.isFinite(u.rating()) && u.rating() >= 0f && u.rating() <= 5f;
    }

    /**
     * @throws IllegalArgumentException {@link #MAX_BATCH} 보다 많다
     *     [JA] MAX_BATCH より多い
     */
    public Result apply(List<RatingUpdate> updates) {
        if (updates.size() > MAX_BATCH) {
            throw new IllegalArgumentException("한 번에 " + MAX_BATCH + " 개까지 받습니다.");
        }
        List<Long> ids = new ArrayList<>(updates.size());
        List<Float> ratings = new ArrayList<>(updates.size());
        int rejected = 0;
        for (RatingUpdate u : updates) {
            if (valid(u)) {
                ids.add(u.id());
                ratings.add(u.rating());
            } else {
                rejected++;
            }
        }
        if (ids.isEmpty()) {
            return new Result(updates.size(), 0, rejected);
        }

        // 바뀐 행 · 색인 대기열을 한 트랜잭션에 — 대기열은 상품을 바꾼 그 트랜잭션 안에서 쓴다(SearchIndexQueue 의 보장).
        // [JA] 変わった行 · 索引キューを一つのトランザクションで — キューは商品を変えたそのトランザクションの中で書く(SearchIndexQueue の保証)。
        List<Object[]> changed = tx.execute(status -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(UPDATE_CHANGED)
                    .setParameter("ids", ids.toArray(new Long[0]))
                    .setParameter("ratings", ratings.toArray(new Float[0]))
                    .getResultList();
            SearchIndexQueue queue = searchIndexQueue.getIfAvailable();
            if (queue != null && !rows.isEmpty()) {
                List<Long> changedIds = new ArrayList<>(rows.size());
                for (Object[] row : rows) {
                    changedIds.add(((Number) row[0]).longValue());
                }
                queue.enqueueAll(changedIds); // 별점 필터 · 정렬
                // [JA] 評点フィルタ · 並べ替え
            }
            return rows;
        });
        if (changed == null || changed.isEmpty()) {
            return new Result(updates.size(), 0, rejected);
        }
        evictDetails(changed);
        return new Result(updates.size(), changed.size(), rejected);
    }

    /**
     * 바뀐 상품의 상세 캐시만 지운다 — id 상세(product) · slug · 이름 조회(products 의 'slug:' · 'name:'). 한 건짜리는 id 상세를 새 값으로
     * 바꿔 넣지만, 여기서는 상품마다 다시 읽지 않으려고 지우기만 한다(다음 조회가 DB 에서). 캐시가 실패해도 별점은 이미 커밋됐다 —
     * 상세 캐시는 30분 만료가 맞춘다.
     */
    // [JA] 変わった商品の詳細キャッシュだけを消す。キャッシュの失敗は評点の反映を戻さない(30 分の期限で合う)。
    private void evictDetails(List<Object[]> changed) {
        try {
            Cache product = cacheManager.getCache("product");
            Cache products = cacheManager.getCache("products");
            for (Object[] row : changed) {
                Long id = ((Number) row[0]).longValue();
                if (product != null) {
                    product.evict(id);
                }
                if (products != null) {
                    if (row[1] != null) {
                        products.evict("slug:" + row[1]);
                    }
                    if (row[2] != null) {
                        products.evict("name:" + row[2]);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("별점 묶음 — 상세 캐시 지우기 실패(별점은 반영됨, 만료가 맞춘다): {}", e.getClass().getSimpleName());
        }
    }
}
