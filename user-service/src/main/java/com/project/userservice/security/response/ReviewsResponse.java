package com.project.userservice.security.response;

import java.util.List;

import com.project.userservice.dto.ReviewDto;

import lombok.Getter;
import lombok.Setter;

/**
 * 옛 리뷰 목록 응답 — 한 릴리스 동안만 둔다(docs/122 §8). 새 화면은 {@link ReviewPageResponse}.
 *
 * <p>{@code reviews} 는 최신 {@code LEGACY_LIMIT} 건까지만, {@code num_reviews} 는 총수다 — 예전에는 둘이 같았다(전부를 실었다).
 */
// [JA] 旧レスポンス — 一リリースだけ残す。reviews は最新の上限件数まで、num_reviews は総数。
@Getter
@Setter
public class ReviewsResponse {

    private List<ReviewDto> reviews;
    private long num_reviews;

}
