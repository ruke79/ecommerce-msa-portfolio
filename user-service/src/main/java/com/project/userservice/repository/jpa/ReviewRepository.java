package com.project.userservice.repository.jpa;

import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;

import com.project.userservice.model.Review;

import jakarta.transaction.Transactional;
import java.util.Optional;

@Repository
public interface ReviewRepository extends JpaRepository<Review, Long> {

    // --- 비관적 잠금 적용 ---
    // 리뷰를 조회하여 수정 또는 삭제할 때 락을 걸어 다른 트랜잭션을 차단합니다.
    //@Lock(LockModeType.PESSIMISTIC_WRITE)
    // [JA] --- 悲観ロックの適用 ---
    //      レビューを照会して修正・削除するときにロックをかけて他のトランザクションを遮断する。
    Optional<Review> findById(Long id);
    
    // 한 상품의 리뷰를 전부 읽는 메서드(findByProductId)는 지웠다 — 리뷰 5,000건 상품에 OOMKilled(docs/122 §9-1). 목록은 쪽으로
    // (findPageByProductId), 내 리뷰는 한 행(findMine), 평균 · 총수는 별점별 수(countByRating)로. 작성자 · 스타일은 join fetch 로
    // 함께 읽는다(예전 파생 쿼리는 리뷰마다 LAZY 를 따로 불러 300건에 쿼리 약 600개였다 — ReviewQueryCountTest).
    // [JA] 商品のレビューを全部読むメソッドは削除した(5,000 件で OOMKilled)。一覧はページ、自分のレビューは一行、平均は評点ごとの件数で。

    /**
     * 한 상품의 리뷰 한 쪽 — 최신순(TSID 는 만든 순서라 review_id 내림차순 = 최신순). 작성자 · 스타일은 to-one 이라 join fetch 와
     * 페이지 나눔이 함께 SQL 의 LIMIT/OFFSET 으로 간다(메모리에서 자르지 않는다).
     *
     * <p>🐛 예전: 목록이 {@link #findByProductId} 하나뿐이라 리뷰 5,000건짜리 상품 한 번에 2MB 응답을 만들다 user-service 파드
     * 두 개가 OOMKilled 됐다(2026-12-16 실습, docs/122 §9-1).
     */
    // [JA] 一商品のレビュー一ページ — 新しい順。以前は全件を読み、5,000 件の商品で user-service が OOMKilled した(docs/122 §9-1)。
    @Query("select r from Review r join fetch r.reviewedBy join fetch r.style where r.productId = :productId "
            + "order by r.reviewId desc")
    List<Review> findPageByProductId(@Param("productId") Long productId, Pageable pageable);

    /**
     * 내가 이 상품에 쓴 리뷰 — (user_id, product_id) 유일 인덱스(V18)로 한 행. 등록 · 삭제가 내 리뷰를 찾으려고 그 상품 리뷰를
     * 전부 읽던 자리(docs/122 R3).
     */
    // [JA] 自分のレビュー — 一意インデックス(V18)で一行。以前は商品のレビューを全部読んで探していた(docs/122 R3)。
    @Query("select r from Review r join fetch r.reviewedBy join fetch r.style "
            + "where r.productId = :productId and r.reviewedBy.userId = :userId")
    Optional<Review> findMine(@Param("productId") Long productId, @Param("userId") Long userId);

    /**
     * 한 상품의 별점별 리뷰 수 — 행: [rating(Float), count(Long)]. 별점은 0.5 단위라 많아야 열 줄이다. 총수 · 평균 · 분포를 모두
     * 여기서 계산한다(리뷰를 읽지 않는다).
     */
    // [JA] 評点ごとの件数 — 多くて十行。総数 · 平均 · 分布をここから計算する。
    @Query("select r.rating, count(r) from Review r where r.productId = :productId group by r.rating")
    List<Object[]> countByRating(@Param("productId") Long productId);

    @Modifying
    @Query("delete from Review where reviewId = :id")
    void deleteById(@Param("id") Long id);

    /** 상품별 평균 평점 — 평점 대사(ReviewRatingReconciler)가 매일 다시 보낸다. 행: [productId(Long), avg(Double)]. */
    // [JA] 商品別の平均評価 — 評価の突き合わせ(ReviewRatingReconciler)が毎日送り直す。行: [productId(Long), avg(Double)]。
    @Query("select r.productId, avg(r.rating) from Review r where r.productId is not null group by r.productId")
    List<Object[]> averageRatingByProduct();
}
