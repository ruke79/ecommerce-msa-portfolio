package com.project.userservice.security.response;

import java.util.List;

import com.project.userservice.dto.ReviewDto;

/**
 * 리뷰 목록 한 쪽(docs/122 R1 · R2). 화면이 리뷰 전부를 받아 직접 세던 것(총수 · 평균 · 별점 분포 · 내 리뷰)을 서버가 집계해 함께
 * 보낸다 — 리뷰가 몇 건이든 응답 크기는 한 쪽 크기로 묶인다.
 *
 * @param reviews    이 쪽의 리뷰(최신순)
 * @param page       0 부터
 * @param size       한 쪽 크기(서버가 1 ~ {@code MAX_PAGE_SIZE} 로 자른 값)
 * @param total      이 상품의 리뷰 총수
 * @param average    평균 별점(리뷰가 없으면 0)
 * @param starCounts 별점별 리뷰 수 — 칸 n 은 별점 n 이상 n+1 미만(0.5 는 칸 0, 5 는 칸 5), 길이 6
 * @param mine       조회한 사람이 이 상품에 쓴 리뷰 — 어느 쪽에 있든 늘 싣는다(쓰기 폼이 고칠 대상). 비로그인 · 없으면 null
 */
// [JA] レビュー一覧の一ページ。総数 · 平均 · 分布 · 自分のレビューはサーバーが集計する — 件数に関係なく応答は一ページ分。
public record ReviewPageResponse(
        List<ReviewDto> reviews,
        int page,
        int size,
        long total,
        float average,
        long[] starCounts,
        ReviewDto mine) {
}
