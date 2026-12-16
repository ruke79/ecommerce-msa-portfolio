package com.project.userservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.dto.ReviewDto;
import com.project.userservice.model.Review;
import com.project.userservice.model.ReviewStyle;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.ReviewRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.request.ReviewRequest;
import com.project.userservice.service.ReviewLikeService.LikeSnapshot;

/**
 * 리뷰 등록/삭제의 <b>분기</b>를 고정한다.
 *
 * <p>여기서 잡으려는 것은 하나다: "이 상품에 리뷰가 있는가"와 "내가 썼는가"는 다른
 * 질문이라는 것. 둘을 혼동하면 남이 먼저 리뷰를 쓴 상품에는 아무도 리뷰를 못 쓰게 된다.
 *
 * <p>[JA] レビュー登録/削除の<b>分岐</b>を固定する。
 * ここで捕まえたいのは一つ: 「この商品にレビューがあるか」と「自分が書いたか」は別の質問だということ。
 * 二つを混同すると、他人が先にレビューを書いた商品には誰もレビューを書けなくなる。
 */
@DisplayName("리뷰 등록·삭제")
class ReviewServiceTest {

    private static final Long PRODUCT_ID = 42L;

    private UserRepository userRepository;
    private ReviewRepository reviewRepository;
    private ImageService imageService;
    private CatalogServiceClient catalogServiceClient;
    private ReviewLikeService reviewLikeService;
    private com.project.userservice.client.OrderServiceClient orderServiceClient;
    private ReviewService service;
    private RecordingTxManager txManager;

    /** 트랜잭션이 열려 있는지 기록하는 가짜 — 외부 호출이 그 밖에서 일어나는지 본다. */
    // [JA] トランザクションが開いているかを記録する偽物 — 外部呼び出しがその外で起きるかを見る。
    static final class RecordingTxManager extends org.springframework.transaction.support.AbstractPlatformTransactionManager {
        boolean active;
        int commits;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
            active = true;
        }

        @Override
        protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
            active = false;
            commits++;
        }

        @Override
        protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {
            active = false;
        }
    }

    private User me;
    private User someoneElse;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        reviewRepository = mock(ReviewRepository.class);
        imageService = mock(ImageService.class);
        catalogServiceClient = mock(CatalogServiceClient.class);
        reviewLikeService = mock(ReviewLikeService.class);
        orderServiceClient = mock(com.project.userservice.client.OrderServiceClient.class);
        // 기본은 받은 상품 — 자격 검사는 아래 전용 테스트가 본다.
        // [JA] デフォルトは受け取った商品 — 資格検査は下の専用テストが見る。
        when(orderServiceClient.purchased(anyLong(), anyLong())).thenReturn(java.util.Map.of("purchased", true));

        when(reviewLikeService.snapshot(any(), any())).thenReturn(LikeSnapshot.EMPTY);

        me = user(1L, "me");
        someoneElse = user(2L, "other");
        when(userRepository.findByUsername("me")).thenReturn(Optional.of(me));

        txManager = new RecordingTxManager();
        service = new ReviewService(userRepository, reviewRepository, imageService,
                catalogServiceClient, reviewLikeService, orderServiceClient,
                new org.springframework.transaction.support.TransactionTemplate(txManager));
    }

    private static User user(Long id, String username) {
        User u = new User(username, username + "@example.com", "pw");
        u.setUserId(id);
        return u;
    }

    private static Review reviewBy(Long reviewId, User author, float rating) {
        return Review.builder()
                .reviewId(reviewId)
                .rating(rating)
                .review("좋아요")
                .size("M")
                .fit("True to size")
                .productId(PRODUCT_ID)
                .reviewedBy(author)
                .style(ReviewStyle.builder().color("black").image("img").build())
                .build();
    }

    private static ReviewRequest request(float rating) {
        ReviewRequest r = new ReviewRequest();
        r.setRating(rating);
        r.setReview("내 리뷰");
        r.setSize("L");
        r.setFit("Large");
        com.project.userservice.dto.ReviewStyleDto style =
                com.project.userservice.dto.ReviewStyleDto.builder()
                        .color("white").image("img2").build();
        r.setStyle(style);
        return r;
    }

    /** 이 상품의 리뷰 — 저장소 가짜가 읽고 쓴다(저장 · 삭제가 쪽 · 내 리뷰 · 별점별 수에 바로 보인다). */
    // [JA] この商品のレビュー — リポジトリの偽物が読み書きする(保存 · 削除がページ · 自分のレビュー · 評点ごとの件数にすぐ見える)。
    private List<Review> store;

    /**
     * 저장소를 메모리 목록으로 흉내 낸다 — 서비스가 쪽(findPageByProductId) · 내 리뷰(findMine) · 별점별 수(countByRating)를
     * 어떻게 섞어 쓰든 실제 DB 처럼 같은 행을 본다.
     * [JA] リポジトリをメモリの一覧で真似る — サービスがページ · 自分のレビュー · 評点ごとの件数をどう混ぜて使っても、実 DB のように同じ行を見る。
     */
    private void givenExistingReviews(Review... reviews) {
        store = new ArrayList<>(List.of(reviews));
        when(reviewRepository.findMine(eq(PRODUCT_ID), anyLong())).thenAnswer(inv -> {
            Long uid = inv.getArgument(1);
            return store.stream().filter(r -> uid.equals(r.getReviewedBy().getUserId())).findFirst();
        });
        when(reviewRepository.findPageByProductId(eq(PRODUCT_ID), any())).thenAnswer(inv -> {
            org.springframework.data.domain.Pageable pg = inv.getArgument(1);
            return store.stream()
                    .sorted(java.util.Comparator.comparing((Review r) -> r.getReviewId() == null ? Long.MAX_VALUE : r.getReviewId())
                            .reversed())
                    .skip(pg.getOffset()).limit(pg.getPageSize()).toList();
        });
        when(reviewRepository.countByRating(PRODUCT_ID)).thenAnswer(inv -> {
            java.util.Map<Float, Long> byRating = new java.util.TreeMap<>();
            store.forEach(r -> byRating.merge(r.getRating(), 1L, Long::sum));
            List<Object[]> rows = new ArrayList<>();
            byRating.forEach((k, v) -> rows.add(new Object[] {k, v}));
            return rows;
        });
        when(reviewRepository.save(any(Review.class))).thenAnswer(inv -> {
            Review r = inv.getArgument(0);
            if (!store.contains(r)) {
                store.add(r);
            }
            return r;
        });
        org.mockito.Mockito.doAnswer(inv -> {
            Long id = inv.getArgument(0);
            store.removeIf(r -> id.equals(r.getReviewId()));
            return null;
        }).when(reviewRepository).deleteById(anyLong());
    }

    @Test
    @DisplayName("남이 먼저 쓴 상품에도 리뷰를 쓸 수 있다 — 예전에는 여기서 터졌다")
    void secondReviewerCanWrite() throws Exception {
        givenExistingReviews(reviewBy(100L, someoneElse, 4F));

        List<ReviewDto> result = service.addReview("me", PRODUCT_ID, request(5F), null);

        ArgumentCaptor<Review> saved = ArgumentCaptor.forClass(Review.class);
        verify(reviewRepository).save(saved.capture());
        assertThat(saved.getValue().getReviewedBy()).isEqualTo(me);
        // 남의 리뷰 + 내 리뷰 = 2건이 응답에 담긴다
        // [JA] 他人のレビュー + 自分のレビュー = 2 件が応答に入る
        assertThat(result).hasSize(2);
    }

    @Test
    @DisplayName("내가 이미 쓴 리뷰는 새로 만들지 않고 덮어쓴다")
    void ownReviewIsUpdatedInPlace() throws Exception {
        Review mine = reviewBy(100L, me, 2F);
        givenExistingReviews(mine, reviewBy(101L, someoneElse, 4F));

        List<ReviewDto> result = service.addReview("me", PRODUCT_ID, request(5F), null);

        assertThat(mine.getRating()).isEqualTo(5F);
        assertThat(mine.getReview()).isEqualTo("내 리뷰");
        assertThat(result).hasSize(2);   // 늘어나지 않는다 ／ [JA] 増えない
    }

    @Test
    @DisplayName("🔴 리뷰를 고쳐도 스타일 행은 그대로 고쳐 쓴다 — 예전엔 새 행으로 바꿔 끼워 옛 review_style 이 주인 없이 남았다")
    void editKeepsTheSameStyleRow() throws Exception {
        Review mine = reviewBy(100L, me, 2F);
        ReviewStyle before = mine.getStyle();
        givenExistingReviews(mine);

        service.addReview("me", PRODUCT_ID, request(5F), null);

        assertThat(mine.getStyle()).isSameAs(before);
        assertThat(before.getColor()).isEqualTo("white");
        assertThat(before.getImage()).isEqualTo("img2");
    }

    @Test
    @DisplayName("첫 리뷰의 평점은 NaN 이 아니다 — 빈 목록으로 나누던 자리")
    void firstReviewProducesRealRating() throws Exception {
        givenExistingReviews();

        service.addReview("me", PRODUCT_ID, request(5F), null);

        ArgumentCaptor<Float> rating = ArgumentCaptor.forClass(Float.class);
        verify(catalogServiceClient).updateRating(eq(PRODUCT_ID), rating.capture());
        assertThat(Float.isNaN(rating.getValue())).isFalse();
        assertThat(rating.getValue()).isEqualTo(5F);
    }

    @Test
    @DisplayName("🔴 catalog 에 평점 반영이 실패해도 리뷰는 저장된다 — 평점은 다시 계산할 수 있는 파생 값 (docs/57 §3)")
    void ratingFailureDoesNotLoseTheReview() throws Exception {
        givenExistingReviews();
        org.mockito.Mockito.doThrow(new RuntimeException("catalog 401"))
                .when(catalogServiceClient).updateRating(anyLong(), org.mockito.ArgumentMatchers.anyFloat());

        List<ReviewDto> result = service.addReview("me", PRODUCT_ID, request(5F), null);

        assertThat(result).hasSize(1);
        verify(reviewRepository).save(any(Review.class));
    }

    @Test
    @DisplayName("평점은 방금 쓴 리뷰까지 포함해 계산한다")
    void ratingIncludesTheNewReview() throws Exception {
        givenExistingReviews(reviewBy(100L, someoneElse, 3F));

        service.addReview("me", PRODUCT_ID, request(5F), null);

        ArgumentCaptor<Float> rating = ArgumentCaptor.forClass(Float.class);
        verify(catalogServiceClient).updateRating(eq(PRODUCT_ID), rating.capture());
        assertThat(rating.getValue()).isEqualTo(4F);   // (3 + 5) / 2
    }

    @Test
    @DisplayName("이미지를 새로 올리지 않으면 기존 이미지를 지우지 않는다")
    void omittedImagesAreKept() throws Exception {
        Review mine = reviewBy(100L, me, 2F);
        mine.setImages(List.of("keep-me"));
        givenExistingReviews(mine);

        service.addReview("me", PRODUCT_ID, request(5F), null);

        assertThat(mine.getImages()).containsExactly("keep-me");
    }

    @Test
    @DisplayName("🔴 내 리뷰가 없으면 삭제는 '없다' 고 말한다 — 예전에는 200 이라 화면이 '삭제되었습니다' 를 띄웠다")
    void deletingWithoutOwnReviewSaysSo() {
        givenExistingReviews(reviewBy(100L, someoneElse, 4F));

        assertThatThrownBy(() -> service.deleteReview("me", PRODUCT_ID))
                .isInstanceOf(java.util.NoSuchElementException.class)
                .hasMessage(com.project.common.constants.StatusMessages.REVIEW_NOT_FOUND);

        verify(reviewRepository, never()).deleteById(anyLong());
        // 남의 리뷰 평점을 건드릴 이유도 없다
        // [JA] 他人のレビューの評価に触れる理由もない
        verify(catalogServiceClient, never()).updateRating(anyLong(), org.mockito.ArgumentMatchers.anyFloat());
    }

    @Test
    @DisplayName("리뷰마다 '내 리뷰인가' 를 알려 준다 — 화면이 삭제 버튼을 그릴지 정한다")
    void mineFlag() throws Exception {
        givenExistingReviews(reviewBy(100L, someoneElse, 4F));

        List<ReviewDto> result = service.addReview("me", PRODUCT_ID, request(5F), null);

        assertThat(result).extracting(ReviewDto::isMine).containsExactlyInAnyOrder(false, true);
    }

    @Test
    @DisplayName("필수 항목이 빠지면 무엇이 빠졌는지 말한다 — 예전에는 style 이 없으면 NPE 로 일반 실패였다")
    void validation() {
        ReviewRequest noStyle = request(5F);
        noStyle.setStyle(null);
        assertThatThrownBy(() -> service.addReview("me", PRODUCT_ID, noStyle, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("스타일(색상)을 선택해 주세요.");

        ReviewRequest noRating = request(0F);
        assertThatThrownBy(() -> service.addReview("me", PRODUCT_ID, noRating, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("별점을 0.5~5 사이로 선택해 주세요.");

        verify(reviewRepository, never()).save(any());
    }

    @Test
    @DisplayName("🔴 사이즈 없는 상품(식품 등)도 리뷰를 쓸 수 있다 — 사이즈·착용감 없이. 예전에는 사이즈가 필수라 막혔다")
    void sizelessProductCanBeReviewed() throws Exception {
        givenExistingReviews();
        ReviewRequest noSize = request(5F);
        noSize.setSize(null);
        noSize.setFit(null);   // 사이즈가 없으면 착용감도 묻지 않는다 ／ [JA] サイズがなければ着用感も尋ねない

        service.addReview("me", PRODUCT_ID, noSize, null);

        ArgumentCaptor<Review> saved = ArgumentCaptor.forClass(Review.class);
        verify(reviewRepository).save(saved.capture());
        assertThat(saved.getValue().getSize()).isEmpty();
        assertThat(saved.getValue().getFit()).isEmpty();
    }

    @Test
    @DisplayName("사이즈를 골랐으면 착용감은 여전히 필수다")
    void fitRequiredWhenSized() {
        ReviewRequest noFit = request(5F);
        noFit.setFit(" ");
        assertThatThrownBy(() -> service.addReview("me", PRODUCT_ID, noFit, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("착용감을 선택해 주세요.");
        verify(reviewRepository, never()).save(any());
    }

    @Test
    @DisplayName("마지막 리뷰를 지우면 평점이 0 이 된다")
    void deletingTheLastReviewResetsRating() {
        givenExistingReviews(reviewBy(100L, me, 4F));

        List<ReviewDto> result = service.deleteReview("me", PRODUCT_ID);

        verify(reviewRepository).deleteById(100L);
        verify(catalogServiceClient).updateRating(PRODUCT_ID, 0.0F);
        assertThat(result).isEmpty();
    }

    // ── 리뷰 자격 — 받은 상품만(docs/57 §13) ────────────────────────────────────
    // [JA] ── レビュー資格 — 受け取った商品だけ(docs/57 §13) ──

    @Test
    @DisplayName("🔴 받지 않은 상품에는 새 리뷰를 쓸 수 없다 — 저장도 평점 반영도 없다")
    void notPurchasedIsRejected() {
        givenExistingReviews();
        when(orderServiceClient.purchased(1L, PRODUCT_ID)).thenReturn(java.util.Map.of("purchased", false));

        assertThatThrownBy(() -> service.addReview("me", PRODUCT_ID, request(5), null))
                .isInstanceOf(ReviewNotAllowedException.class)
                .satisfies(e -> assertThat(((ReviewNotAllowedException) e).isUnavailable()).isFalse());
        verify(reviewRepository, never()).save(any());
        verify(catalogServiceClient, never()).updateRating(anyLong(), org.mockito.ArgumentMatchers.anyFloat());
    }

    @Test
    @DisplayName("🔴 구매 여부를 확인하지 못하면 받지 않는다(503) — 모르면 평점을 움직이지 않는다")
    void checkUnavailableIsRejected() {
        givenExistingReviews();
        when(orderServiceClient.purchased(anyLong(), anyLong())).thenThrow(new RuntimeException("down"));

        assertThatThrownBy(() -> service.addReview("me", PRODUCT_ID, request(5), null))
                .isInstanceOf(ReviewNotAllowedException.class)
                .satisfies(e -> assertThat(((ReviewNotAllowedException) e).isUnavailable()).isTrue());
        verify(reviewRepository, never()).save(any());
    }

    @Test
    @DisplayName("이미 쓴 리뷰를 고치는 것은 다시 묻지 않는다")
    void editingOwnReviewSkipsCheck() throws Exception {
        givenExistingReviews(reviewBy(10L, me, 3));
        when(orderServiceClient.purchased(anyLong(), anyLong())).thenThrow(new RuntimeException("down"));

        assertThatCode(() -> service.addReview("me", PRODUCT_ID, request(4), null)).doesNotThrowAnyException();
    }

    /**
     * 🐛 예전: 클래스 전체가 @Transactional 이라 구매 확인(order) · 업로드(S3) · 평점(catalog)이 모두 DB 커넥션을 쥔 채 돌았다 — 풀 5개라
     * S3 가 느리면 로그인까지 모든 DB 요청이 멈췄다. 평점은 커밋 전에 나갔다.
     *
     * <p>[JA] 🐛 以前: クラス全体が @Transactional だったので、購入確認(order)・アップロード(S3)・評価(catalog)がすべて DB コネクションを握ったまま動いていた — プールが 5 つなので
     * S3 が遅いとログインまですべての DB リクエストが止まった。評価はコミット前に送られていた。
     */
    @Test
    @DisplayName("🔴 구매 확인 · 이미지 업로드 · 평점 반영은 트랜잭션 밖 — 평점은 커밋 뒤")
    void externalCallsHappenOutsideTheTransaction() throws Exception {
        givenExistingReviews(reviewBy(100L, someoneElse, 4F));
        List<String> seen = new ArrayList<>();
        when(orderServiceClient.purchased(anyLong(), anyLong())).thenAnswer(inv -> {
            seen.add("purchased tx=" + txManager.active);
            return java.util.Map.of("purchased", true);
        });
        when(imageService.upload(any(), any())).thenAnswer(inv -> {
            seen.add("upload tx=" + txManager.active);
            return "https://cdn/x.png";
        });
        org.mockito.Mockito.doAnswer(inv -> {
            seen.add("rating tx=" + txManager.active + " commits=" + txManager.commits);
            return null;
        }).when(catalogServiceClient).updateRating(anyLong(), org.mockito.ArgumentMatchers.anyFloat());

        org.springframework.mock.web.MockMultipartFile png = new org.springframework.mock.web.MockMultipartFile(
                "images", "a.png", "image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10});
        service.addReview("me", PRODUCT_ID, request(5F), List.of(png));

        assertThat(seen).containsExactly("purchased tx=false", "upload tx=false", "rating tx=false commits=2");
    }

    /** 🐛 예전: 키가 난수 하나뿐(images/ 접두사 · 확장자 없음) — 공개 읽기 정책 밖이라 화면에서 403(깨진 이미지)이었다. */
    // [JA] 🐛 以前: キーが乱数一つだけ(images/ 接頭辞・拡張子なし) — 公開読み取りポリシーの外なので画面で 403(壊れた画像)だった。
    @Test
    @DisplayName("🔴 리뷰 이미지 키는 images/review/… + 확장자 — 버킷의 공개 읽기 정책(images/*) 안")
    void reviewImageKeyIsPublic() throws Exception {
        givenExistingReviews();
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        when(imageService.upload(any(), key.capture())).thenReturn("https://cdn/x.png");

        org.springframework.mock.web.MockMultipartFile jpg = new org.springframework.mock.web.MockMultipartFile(
                "images", "photo.JPG", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0});
        service.addReview("me", PRODUCT_ID, request(5F), List.of(jpg));

        assertThat(key.getValue()).matches("images/review/[0-9a-f]{32}\\.jpg");
    }

    // ── 리뷰 목록 쪽 나눔(docs/122 R1 · R2 · R3) ────────────────────────────────────
    // ── [JA] レビュー一覧のページ分け(docs/122 R1 · R2 · R3) ──

    private Review[] manyReviews(int n) {
        Review[] all = new Review[n];
        for (int i = 0; i < n; i++) {
            all[i] = reviewBy(1_000L + i, user(10_000L + i, "u" + i), (i % 5) + 1);
        }
        return all;
    }

    @Test
    @DisplayName("🔴 쪽 크기는 서버가 자른다 — size=100000 을 달라고 해도 MAX_PAGE_SIZE 건(크기를 손님이 정하면 다시 전부를 읽는다)")
    void pageSizeIsClamped() {
        givenExistingReviews(manyReviews(120));

        var page = service.getReviewPage(PRODUCT_ID, null, 0, 100_000);

        assertThat(page.reviews()).hasSize(ReviewService.MAX_PAGE_SIZE);
        assertThat(page.size()).isEqualTo(ReviewService.MAX_PAGE_SIZE);
        assertThat(page.total()).isEqualTo(120);
        ArgumentCaptor<org.springframework.data.domain.Pageable> asked =
                ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        verify(reviewRepository).findPageByProductId(eq(PRODUCT_ID), asked.capture());
        assertThat(asked.getValue().getPageSize()).isEqualTo(ReviewService.MAX_PAGE_SIZE);
        // 음수 · 0 도 막는다
        // [JA] 負数 · 0 も止める
        assertThat(service.getReviewPage(PRODUCT_ID, null, -3, 0).reviews()).hasSize(1);
    }

    @Test
    @DisplayName("쪽은 최신순 · 총수 · 평균 · 별점 분포는 쪽이 아니라 상품 전체로")
    void pageCarriesWholeProductSummary() {
        givenExistingReviews(manyReviews(12));   // 별점 1,2,3,4,5,1,2,… → 1·2 가 셋씩, 3·4·5 가 둘씩
        // [JA] 評点 1,2,3,4,5,1,2,… → 1·2 が三つずつ、3·4·5 が二つずつ

        var second = service.getReviewPage(PRODUCT_ID, null, 1, 5);

        assertThat(second.reviews()).extracting(ReviewDto::getReviewId).containsExactly(1_006L, 1_005L, 1_004L, 1_003L, 1_002L);
        assertThat(second.total()).isEqualTo(12);
        assertThat(second.average()).isEqualTo((3 * 1 + 3 * 2 + 2 * 3 + 2 * 4 + 2 * 5) / 12F);
        assertThat(second.starCounts()).containsExactly(0, 3, 3, 2, 2, 2);
        assertThat(second.mine()).isNull();   // 비로그인
        // [JA] 未ログイン
    }

    @Test
    @DisplayName("🔴 내 리뷰는 어느 쪽에 있든 함께 싣는다 — 쓰기 폼이 고칠 대상을 첫 쪽에서만 찾으면 '새로 쓰기' 로 보인다")
    void mineComesWithEveryPage() {
        Review[] others = manyReviews(30);
        Review mine = reviewBy(1L, me, 2F);   // 가장 오래된 리뷰 — 첫 쪽 밖
        // [JA] 最も古いレビュー — 最初のページの外
        Review[] all = java.util.Arrays.copyOf(others, 31);
        all[30] = mine;
        givenExistingReviews(all);

        var first = service.getReviewPage(PRODUCT_ID, "me", 0, 10);

        assertThat(first.reviews()).extracting(ReviewDto::getReviewId).doesNotContain(1L);
        assertThat(first.mine()).isNotNull();
        assertThat(first.mine().getReviewId()).isEqualTo(1L);
        assertThat(first.mine().isMine()).isTrue();
    }

    @Test
    @DisplayName("🔴 옛 목록 경로는 최신 LEGACY_LIMIT 건까지만 · num_reviews 는 총수 — 전부를 실으면 5,000건 상품에 OOMKilled(docs/122 §9-1)")
    void legacyListIsCapped() {
        givenExistingReviews(manyReviews(ReviewService.LEGACY_LIMIT + 50));

        var legacy = service.getReviews(PRODUCT_ID, null);

        assertThat(legacy.getReviews()).hasSize(ReviewService.LEGACY_LIMIT);
        assertThat(legacy.getNum_reviews()).isEqualTo(ReviewService.LEGACY_LIMIT + 50);
        assertThat(legacy.getReviews().get(0).getReviewId()).isEqualTo(1_000L + ReviewService.LEGACY_LIMIT + 49);   // 최신부터
        // [JA] 新しいものから
    }

    @Test
    @DisplayName("🔴 리뷰 쓰기 · 지우기는 상품 리뷰를 전부 읽지 않는다 — 내 리뷰는 한 행, 응답은 첫 쪽(docs/122 R3)")
    void writesDoNotReadWholeProduct() throws Exception {
        givenExistingReviews(manyReviews(200));

        List<ReviewDto> added = service.addReview("me", PRODUCT_ID, request(5F), null);
        List<ReviewDto> afterDelete = service.deleteReview("me", PRODUCT_ID);

        assertThat(added).hasSize(ReviewService.DEFAULT_PAGE_SIZE);
        assertThat(afterDelete).hasSize(ReviewService.DEFAULT_PAGE_SIZE);
        ArgumentCaptor<org.springframework.data.domain.Pageable> asked =
                ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        verify(reviewRepository, org.mockito.Mockito.atLeastOnce()).findPageByProductId(eq(PRODUCT_ID), asked.capture());
        assertThat(asked.getAllValues()).allSatisfy(p -> assertThat(p.getPageSize()).isLessThanOrEqualTo(ReviewService.DEFAULT_PAGE_SIZE));
        verify(reviewRepository, org.mockito.Mockito.atLeastOnce()).findMine(PRODUCT_ID, 1L);
    }

    @Test
    @DisplayName("별점 분포의 칸 — 0.5 는 칸 0, 4.5 는 칸 4, 5 는 칸 5 · 리뷰가 없으면 평균 0(NaN 아님)")
    void ratingSummaryBuckets() {
        var s = ReviewService.RatingSummary.of(List.of(
                new Object[] {0.5F, 1L}, new Object[] {4.5F, 2L}, new Object[] {5F, 1L}));
        assertThat(s.starCounts()).containsExactly(1, 0, 0, 0, 2, 1);
        assertThat(s.total()).isEqualTo(4);
        assertThat(s.average()).isEqualTo((0.5F + 9F + 5F) / 4);

        var none = ReviewService.RatingSummary.of(List.of());
        assertThat(none.average()).isZero();
        assertThat(none.total()).isZero();
    }
}
