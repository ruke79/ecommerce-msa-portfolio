package com.project.catalog_service.searchlog;

/**
 * 토픽 {@code search-performed} 의 값 — 검색 한 번(세션당 10분에 한 표, {@link SearchLogIngest}).
 *
 * <p>사용자 id · IP · 세션 id 는 없다. {@code origin} 은 주마다 바뀌는 소금의 해시({@link SearchOriginHasher}),
 * {@code zero} 는 화면이 보고한 '결과 0건' — 위조할 수 있어 0건률 통계에만 쓰고 제안 후보는 서버가 다시 확인한다.
 * 새 DTO 는 이 하나만(docs/104 의 Jackson 3 목록을 늘리지 않게 — record 라 판 올림 때 손볼 것이 없다).
 *
 * <p>[JA] search-performed の値 — 検索一回。ユーザー id · IP · セッション id はない。zero は画面の報告(偽造できる)で
 * ゼロ件率の統計にだけ使い、提案候補はサーバーが確かめ直す。
 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
public record SearchPerformedEvent(String term, String origin, boolean zero, long at, String id) {

    /** id 없는 레코드 — 옛 발행자의 모양(컨슈머는 거르지 못하고 그대로 더한다). */
    // [JA] id のないレコード — 古い発行者の形(コンシューマは弾けず、そのまま足す)。
    public SearchPerformedEvent(String term, String origin, boolean zero, long at) {
        this(term, origin, zero, at, null);
    }
}
