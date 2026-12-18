package com.project.userservice.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.project.common.constants.StatusMessages;
import com.project.common.util.FileUtil;
import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.dto.ReviewDto;
import com.project.userservice.dto.ReviewStyleDto;
import com.project.userservice.dto.ReviewerDto;

import com.project.userservice.model.Review;
import com.project.userservice.model.ReviewStyle;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.ReviewRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.request.ReviewRequest;
import com.project.userservice.security.response.ReviewPageResponse;
import com.project.userservice.security.response.ReviewsResponse;
import com.project.userservice.service.ReviewLikeService.LikeSnapshot;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 리뷰 등록 · 삭제 · 조회.
 *
 * <p>🔒 <b>외부 호출(order 의 구매 확인 · S3 업로드 · catalog 의 평점)은 DB 트랜잭션 밖에서 한다.</b> 커넥션을 쥔 채 부르면
 * 풀이 5개(DB_POOL_SIZE)라 S3 가 느릴 때 로그인을 포함한 모든 DB 요청이 막힌다. 평점은 커밋 뒤에 보낸다(롤백된 리뷰가 반영되지
 * 않게). 순서는 짧은 읽기 → 외부 호출 → 짧은 쓰기 → 커밋 뒤 평점.
 */
// [JA] 外部呼び出し(購入確認 · S3 · 評点)は DB トランザクションの外で行う — 接続を握ったまま呼ぶとプール 5 本が詰まる。
//      順序は短い読み → 外部呼び出し → 短い書き → コミット後に評点。
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewService {

    private final UserRepository userRepository;

    private final ReviewRepository reviewRepository;

    private final ImageService imageService;

    private final CatalogServiceClient catalogServiceClient;

    private final ReviewLikeService reviewLikeService;

    /** 리뷰 작성 자격(받은 상품인가)을 묻는다. docs/57 §13. */
    // [JA] レビュー作成資格(受け取った商品か)を問う。docs/57 §13。
    private final com.project.userservice.client.OrderServiceClient orderServiceClient;

    /** 짧은 DB 구간 — 외부 호출을 그 밖에 두기 위해 메서드 단위 @Transactional 대신 쓴다. */
    // [JA] 短い DB 区間 — 外部呼び出しをその外に置くため、メソッド単位の @Transactional の代わりに使う。
    private final org.springframework.transaction.support.TransactionTemplate tx;

    /**
     * 받은 상품만 리뷰를 쓴다 — 켜고 끌 수 있게 둔다(시연 환경에서 배송까지 기다리기 어려울 때). 기본은 켠다.
     *
     * <p>끄면 로그인한 아무나 사지 않은 상품에 별점을 남겨 평균을 움직일 수 있다(docs/38 §1.7).
     *
     * <p>[JA] 受け取った商品だけレビューを書ける — オン/オフできるようにしておく(デモ環境で配送まで待ちにくいとき)。既定はオン。
     * オフにするとログインした誰でも買っていない商品に星を付けて平均を動かせる(docs/38 §1.7)。
     */
    @org.springframework.beans.factory.annotation.Value("${review.require-purchase:true}")
    private boolean requirePurchase = true;

    /**
     * 리뷰 → DTO 변환. <b>이 메서드 하나만</b> 존재한다.
     *
     * <p>조회·등록·삭제 모든 경로가 이것을 쓴다 — 사본을 두면 어긋난다({@code reviewedBy} 에는 요청한 사람이 아니라
     * <b>리뷰를 쓴 사람</b>이 들어가야 한다).
     *
     * <p>[JA] レビュー → DTO 変換。<b>このメソッド一つだけ</b>が存在する。
     * 照会 · 登録 · 削除のすべての経路がこれを使う — 写しを置くとずれる({@code reviewedBy} にはリクエストした人ではなく
     * <b>レビューを書いた人</b>が入るべき)。
     */
    private ReviewDto toDto(Review review, LikeSnapshot likes, Long viewerId) {
        User author = review.getReviewedBy();

        return ReviewDto.builder()
                .reviewId(review.getReviewId())
                .fit(review.getFit())
                .images(review.getImages())
                .rating(review.getRating())
                .review(review.getReview())
                .style(ReviewStyleDto.builder()
                        .color(review.getStyle().getColor())
                        .image(review.getStyle().getImage()).build())
                .size(review.getSize())
                .reviewedBy(new ReviewerDto(author.getUsername(), author.getImage()))
                .likeCount(likes.count(review.getReviewId()))
                .likedByMe(likes.likedBy(review.getReviewId()))
                .mine(viewerId != null && author != null && viewerId.equals(author.getUserId()))
                .build();
    }

    /**
     * 목록 변환. 좋아요는 리뷰마다 세지 않고 {@link ReviewLikeService#snapshot} 으로 한 번에
     * 모아 온다 — 리뷰 수만큼 쿼리가 늘어나지 않게 하려는 것이다.
     *
     * <p>[JA] 一覧変換。いいねはレビューごとに数えず ReviewLikeService#snapshot で一度に集める — レビュー数だけクエリが増えないようにするため。
     *
     *
     *
     * @param viewerId 비로그인 조회면 null
     *     [JA] 未ログインの閲覧なら null
     */
    private List<ReviewDto> toDtos(List<Review> reviews, Long viewerId) {
        List<Long> reviewIds = new ArrayList<>(reviews.size());
        for (Review r : reviews) {
            reviewIds.add(r.getReviewId());
        }

        LikeSnapshot likes = reviewLikeService.snapshot(reviewIds, viewerId);

        List<ReviewDto> dtos = new ArrayList<>(reviews.size());
        for (Review r : reviews) {
            dtos.add(toDto(r, likes, viewerId));
        }
        return dtos;
    }

    /**
     * 리뷰의 필수 항목. 화면도 같은 것을 먼저 막지만, 서버가 믿을 것은 아니다 — style 이 빠지면
     * 뒤에서 NPE 가 나므로 여기서 이유를 말한다.
     *
     * <p>[JA] レビューの必須項目。画面も先に同じものを止めるが、サーバーが頼るものではない — style が抜けると
     * 後ろで NPE が出るのでここで理由を言う。
     */
    static void validate(ReviewRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("리뷰 내용을 입력해 주세요.");
        }
        // 사이즈는 비어 있어도 된다 — 사이즈 없는 상품(식품 등)은 고를 사이즈가 없다. 사이즈가 있는 상품은 화면이 고르게 한다.
        // [JA] サイズは空でもよい — サイズのない商品(食品など)は選ぶサイズがない。サイズがある商品は画面が選ばせる。
        if (request.getSize() == null) {
            request.setSize("");
        }
        if (request.getStyle() == null || request.getStyle().getColor() == null || request.getStyle().getColor().isBlank()) {
            throw new IllegalArgumentException("스타일(색상)을 선택해 주세요.");
        }
        // 착용감은 사이즈가 있을 때만 묻는다 — 사이즈 없는 상품(올리브오일)에 "정사이즈" 는 말이 되지 않는다. 사이즈를
        // 골랐으면 여전히 필수다.
        // [JA] 着用感はサイズがあるときだけ問う — サイズのない商品(オリーブオイル)に「ジャストサイズ」は意味をなさない。サイズを選んだなら依然として必須。
        if (request.getFit() == null || request.getFit().isBlank()) {
            if (!request.getSize().isBlank()) {
                throw new IllegalArgumentException("착용감을 선택해 주세요.");
            }
            request.setFit("");
        }
        if (request.getRating() < 0.5F || request.getRating() > 5F) {
            throw new IllegalArgumentException("별점을 0.5~5 사이로 선택해 주세요.");
        }
        if (request.getReview() == null || request.getReview().isBlank()) {
            throw new IllegalArgumentException("리뷰 내용을 입력해 주세요.");
        }
        if (request.getReview().length() > 2000) {
            throw new IllegalArgumentException("리뷰는 2,000자까지 쓸 수 있습니다.");
        }
    }

    /** 한 쪽 기본 크기 — 화면이 크기를 주지 않을 때 · 등록 · 삭제 응답의 목록. */
    // [JA] 一ページの既定サイズ — 画面がサイズを渡さないとき · 登録 · 削除の応答の一覧。
    public static final int DEFAULT_PAGE_SIZE = 10;

    /** 한 쪽 상한 — 요청이 더 크게 달라고 해도 여기서 자른다(docs/122 R1: 크기를 손님이 정하면 다시 전부를 읽을 수 있다). */
    // [JA] 一ページの上限 — もっと大きく求められてもここで切る(docs/122 R1: サイズを客が決めると再び全件を読める)。
    public static final int MAX_PAGE_SIZE = 50;

    /**
     * 옛 목록 경로({@link #getReviews})가 싣는 리뷰 상한 — 한 릴리스 동안 옛 화면(배포 중 열려 있던 탭)을 위해 두는 경로라, 전부가
     * 아니라 최신 이만큼만 — 전부 실으면 리뷰가 많은 상품에서 메모리가 넘친다(docs/122 §9-1).
     */
    // [JA] 旧一覧の上限 — 旧画面のために一リリース残すが、全件ではなく最新のこの件数だけ。
    public static final int LEGACY_LIMIT = 100;

    /**
     * 별점별 리뷰 수에서 총수 · 평균 · 분포를 만든다 — 리뷰를 읽지 않는다.
     *
     * <p>등록 · 삭제마다 리뷰 목록을 읽지 않는다(docs/122 R3). 리뷰가 없으면 0 이다(0 으로 나눠 NaN 을 catalog 에 보내지 않는다).
     */
    // [JA] 評点ごとの件数から総数 · 平均 · 分布を作る — レビューを読まない。レビューがなければ 0(NaN を送らない)。
    record RatingSummary(long total, float average, long[] starCounts) {
        static RatingSummary of(List<Object[]> rows) {
            long total = 0;
            double sum = 0;
            long[] stars = new long[6];
            for (Object[] row : rows) {
                float rating = ((Number) row[0]).floatValue();
                long n = ((Number) row[1]).longValue();
                total += n;
                sum += (double) rating * n;
                stars[Math.max(0, Math.min(5, (int) Math.floor(rating)))] += n;
            }
            return new RatingSummary(total, total == 0 ? 0F : (float) (sum / total), stars);
        }
    }

    private RatingSummary summaryOf(Long productId) {
        return RatingSummary.of(reviewRepository.countByRating(productId));
    }

    /** 최신순 한 쪽. 크기는 부르는 쪽이 정한 상수이거나 {@link #clampSize} 를 거친 값이다 — 손님 값을 그대로 넘기지 않는다. */
    // [JA] 新しい順の一ページ。サイズは呼ぶ側が決めた定数か clampSize を通した値 — 客の値をそのまま渡さない。
    private List<Review> pageOf(Long productId, int page, int size) {
        return reviewRepository.findPageByProductId(productId,
                org.springframework.data.domain.PageRequest.of(page, size));
    }

    static int clampSize(int size) {
        return Math.max(1, Math.min(MAX_PAGE_SIZE, size));
    }

    /**
     * 내가 이 상품에 쓴 리뷰. 없으면 null — 한 행(V18 유일 인덱스).
     *
     * <p>상품 리뷰를 전부 읽어 찾지 않는다(docs/122 R3). 남이 먼저 리뷰를 쓴 상품에 내가 처음 쓰는 것도 정상이므로 없으면
     * 예외가 아니라 null 이다.
     *
     * <p>[JA] この商品に自分が書いたレビュー。なければ null — 一行(V18 の一意インデックス)。
     * 商品レビューを全部読んで探さない(docs/122 R3)。他人が先にレビューを書いた商品に自分が初めて書くのも正常なので、
     * なければ例外ではなく null。
     */
    private Review findMine(Long productId, User user) {
        return reviewRepository.findMine(productId, user.getUserId()).orElse(null);
    }

    /** 커밋 뒤에 부른다 — 롤백될 리뷰의 평점을 먼저 보내지 않게. */
    // [JA] コミット後に呼ぶ — ロールバックされるレビューの評価を先に送らないように。
    private void publishRating(Long productId, float rating) {
        try {
            catalogServiceClient.updateRating(productId, rating);
        } catch (RuntimeException e) {
            log.warn("상품 평점 반영 실패 — 리뷰는 저장한다. productId={} ({})", productId, e.getClass().getSimpleName());
        }
    }

    /** 쓰기 구간의 결과 — 커밋 뒤 보낼 평점과 응답. */
    // [JA] 書き込み区間の結果 — コミット後に送る評価と応答。
    private record Written(float rating, List<ReviewDto> dtos) {
    }

    /**
     * 받은 상품인가 — 아니면 403, 확인하지 못하면 503(모르면 받지 않는다: 평점은 사지 않은 사람이 움직이면 안 되는 값이다).
     *
     * <p>[JA] 受け取った商品か — でなければ 403、確認できなければ 503(分からなければ受け付けない: 評価は買っていない人が動かしてはならない値である)。
     */
    private void requireReceived(Long userId, Long productId) {
        Boolean purchased;
        try {
            purchased = orderServiceClient.purchased(userId, productId).get("purchased");
        } catch (RuntimeException e) {
            log.warn("리뷰 자격 확인 실패 — 받지 않는다. userId={} productId={} ({})",
                    userId, productId, e.getClass().getSimpleName());
            throw ReviewNotAllowedException.checkUnavailable();
        }
        if (!Boolean.TRUE.equals(purchased)) {
            throw ReviewNotAllowedException.notPurchased();
        }
    }

    /** 업로드된 이미지를 저장하고 URL 목록을 돌려준다. 이미지가 없으면 null(= 기존 값 유지). */
    // [JA] アップロードされた画像を保存し URL 一覧を返す。画像がなければ null(= 既存の値を維持)。
    private List<String> uploadImages(List<MultipartFile> images) throws IOException {
        if (null == images || images.isEmpty()) {
            return null;
        }
        List<String> imageUrls = new ArrayList<>(images.size());
        for (MultipartFile image : images) {
            // 키는 images/ 접두사 + 확장자 — 버킷의 공개 읽기 정책(images/*) 밖이면 화면에서 403(깨진 이미지)이다.
            //    프로필 이미지와 같은 규칙으로(확장자 검사 포함).
            // [JA] キーは images/ 接頭辞 + 拡張子 — バケットの公開読み取りポリシー(images/*)の外だと画面で 403(壊れた画像)になる。
            //      プロフィール画像と同じ規則で(拡張子チェック含む)。
            String key = FileUtil.getFilePath(image, "review/" + FileUtil.getRandomFilename(), "images");
            imageUrls.add(imageService.upload(image, key));
        }
        return imageUrls;
    }

    /**
     * 내 리뷰를 지운다.
     *
     * <p>지울 것이 없으면 그렇다고 말한다(404, "삭제할 리뷰가 없습니다.") — 200 이면 화면이 <b>"리뷰가 삭제되었습니다"</b> 를
     * 띄워, 지운 적 없는 리뷰가 지워졌다고 안내한다.
     *
     * <p>[JA] 自分のレビューを消す。
     * <p>🐛 以前は自分が書いたレビューがなくても何もせず現在の一覧を 200 で返していた — 「消すものがないのはエラーではない(冪等)」という考えだったが、画面は 200 を受けて
     * <b>「レビューが削除されました」</b>を表示した。客は消したことのないレビューが消されたと案内される。消すものがなければそう言う(404、「削除するレビューがありません。」)。
     *
     *
     *
     * @throws NoSuchElementException 회원이 없거나, 이 상품에 내 리뷰가 없다
     *     [JA] 会員がいないか、この商品に自分のレビューがない
     */
    public List<ReviewDto> deleteReview(String username, Long id) {
        Written w = tx.execute(status -> {
            User user = userRepository.findByUsername(username)
                    .orElseThrow(() -> new NoSuchElementException(StatusMessages.USER_NOT_FOUND));

            Review mine = findMine(id, user);
            if (mine == null) {
                throw new NoSuchElementException(StatusMessages.REVIEW_NOT_FOUND);
            }

            reviewRepository.deleteById(mine.getReviewId());
            // 응답은 첫 쪽만 — 새 화면은 이 뒤에 목록을 다시 읽는다, 옛 화면은 이것으로 목록을 바꾼다.
            // [JA] 応答は最初のページだけ — 新しい画面はこの後一覧を読み直す、古い画面はこれで一覧を差し替える。
            return new Written(summaryOf(id).average(),
                    toDtos(pageOf(id, 0, DEFAULT_PAGE_SIZE), user.getUserId()));
        });
        publishRating(id, w.rating());
        return w.dtos();
    }

    /**
     * @param viewerUsername 로그인한 사람의 사용자명. 비로그인 조회면 null — 리뷰는 누구나
     *                       볼 수 있고, 그때는 "내가 눌렀는지"를 물을 대상이 없으므로
     *                       {@code likedByMe} 가 전부 false 로 내려간다.
     *     [JA] ログインした人のユーザー名。未ログインの閲覧なら null — レビューは誰でも見られ、そのときは「自分が押したか」を問う対象がないので likedByMe が全部 false で返る。
     */
    @Transactional(readOnly = true)
    public ReviewsResponse getReviews(Long id, String viewerUsername) {

        Long viewerId = viewerIdOf(viewerUsername);

        // 옛 경로 — 전부가 아니라 최신 LEGACY_LIMIT 건까지. 총수는 목록의 길이가 아니라 따로 센다.
        // [JA] 古い経路 — 全部ではなく最新 LEGACY_LIMIT 件まで。総数は一覧の長さではなく別に数える。
        List<ReviewDto> dtos = toDtos(pageOf(id, 0, LEGACY_LIMIT), viewerId);

        ReviewsResponse result = new ReviewsResponse();
        result.setNum_reviews(summaryOf(id).total());
        result.setReviews(dtos);

        return result;
    }

    private Long viewerIdOf(String viewerUsername) {
        return viewerUsername == null ? null
                : userRepository.findByUsername(viewerUsername).map(User::getUserId).orElse(null);
    }

    /**
     * 리뷰 목록 한 쪽(docs/122 R1 · R2) — 최신순, 크기는 1 ~ {@link #MAX_PAGE_SIZE}. 좋아요 집계도 이 쪽의 리뷰 id 만 묻는다.
     *
     * @param viewerUsername 비로그인이면 null — 그때 {@code mine} 은 null, {@code likedByMe} 는 모두 false
     */
    // [JA] レビュー一覧の一ページ — 新しい順、サイズは 1 ~ MAX_PAGE_SIZE。いいね集計もこのページの id だけ。
    @Transactional(readOnly = true)
    public ReviewPageResponse getReviewPage(Long id, String viewerUsername, int page, int size) {
        Long viewerId = viewerIdOf(viewerUsername);
        int p = Math.max(0, page);
        int s = clampSize(size);

        List<ReviewDto> dtos = toDtos(pageOf(id, p, s), viewerId);
        RatingSummary summary = summaryOf(id);

        ReviewDto mine = null;
        if (viewerId != null) {
            mine = reviewRepository.findMine(id, viewerId)
                    .map(r -> toDtos(List.of(r), viewerId).get(0))
                    .orElse(null);
        }
        return new ReviewPageResponse(dtos, p, s, summary.total(), summary.average(), summary.starCounts(), mine);
    }


    /**
     * 리뷰 등록/수정. 한 사람이 한 상품에 남기는 리뷰는 하나이므로, 이미 썼으면 덮어쓴다.
     *
     * <p><b>분기 기준은 "상품에 리뷰가 있는가"가 아니라 "내가 썼는가"다</b> — 남이 이미 리뷰를 쓴 상품에 내가 처음 쓰면
     * 새로 만든다({@link #findMine} 주석 참조).
     *
     * <p>[JA] レビューの登録/修正。一人が一商品に残すレビューは一つなので、すでに書いていれば上書きする。
     * <b>分岐基準は「商品にレビューがあるか」ではなく「自分が書いたか」</b> — 他人がすでにレビューを書いた商品に自分が初めて書くなら
     * 新しく作る({@link #findMine} のコメント参照)。
     */
    public List<ReviewDto> addReview(String username, Long id, ReviewRequest request, List<MultipartFile> images)
            throws IOException {

        validate(request);

        // ① 짧은 읽기 — 누구인가, 이미 썼는가.
        // [JA] ① 短い読み取り — 誰か、既に書いたか。
        Long[] who = tx.execute(status -> {
            User user = userRepository.findByUsername(username)
                    .orElseThrow(() -> new NoSuchElementException(StatusMessages.USER_NOT_FOUND));
            Review mine = findMine(id, user);
            return new Long[] {user.getUserId(), mine == null ? null : mine.getReviewId()};
        });
        Long userId = who[0];
        boolean isNew = who[1] == null;

        // ② 트랜잭션 밖 — 자격 확인(order) · 이미지 업로드(S3). 새 리뷰만 묻는다 — 이미 쓴 리뷰를 고치는 것은 그때 이미 자격을
        //    확인했다. 이미지를 올리기 전에 본다(거절될 것을 올리지 않는다).
        // [JA] ② トランザクションの外 — 資格確認(order) · 画像アップロード(S3)。新しいレビューだけ問う — 既に書いたレビューの修正はそのとき既に資格を確認した。
        //      画像を上げる前に見る(拒否されるものを上げない)。
        if (isNew && requirePurchase) {
            requireReceived(userId, id);
        }
        // 이미지를 새로 올리지 않았으면 null 이고, 그때는 기존 이미지를 그대로 둔다.
        // [JA] 画像を新しく上げていなければ null で、そのときは既存の画像をそのまま置く。
        List<String> imageUrls = uploadImages(images);

        // ③ 짧은 쓰기.
        // [JA] ③ 短い書き込み。
        Written w = tx.execute(status -> {
            User user = userRepository.findByUsername(username)
                    .orElseThrow(() -> new NoSuchElementException(StatusMessages.USER_NOT_FOUND));
            Review mine = findMine(id, user);
            if (mine == null && !isNew && requirePurchase) {
                // ①과 ③ 사이에 내 리뷰가 지워졌다 — 새 리뷰가 되는데 자격은 확인하지 않았다. 드문 경합이라 다시 하게 한다.
                // [JA] ① と ③ の間に自分のレビューが消された — 新しいレビューになるのに資格は確認していない。稀な競合なのでやり直させる。
                throw ReviewNotAllowedException.checkUnavailable();
            }

            ReviewStyle style = ReviewStyle.builder()
                    .color(request.getStyle().getColor())
                    .image(request.getStyle().getImage())
                    .build();

            if (null != mine) {

                mine.setProductId(id);
                mine.setReview(request.getReview());
                mine.setFit(request.getFit());
                mine.setSize(request.getSize());
                mine.setRating(request.getRating());
                // 스타일 행이 있으면 고쳐 쓴다 — 새 ReviewStyle 로 바꿔 끼우면 옛 review_style 행이 주인 없이 남는다(cascade 가 PERSIST 뿐).
                // [JA] スタイル行があれば書き直す — 新しい ReviewStyle に差し替えると古い review_style 行が持ち主なしで残る(cascade が PERSIST だけ)。
                if (mine.getStyle() != null) {
                    mine.getStyle().setColor(style.getColor());
                    mine.getStyle().setImage(style.getImage());
                } else {
                    mine.setStyle(style);
                }

                if (null != imageUrls) {
                    mine.setImages(imageUrls);
                }

                reviewRepository.save(mine);

            } else {

                Review.ReviewBuilder<?, ?> rBuilder = Review.builder()
                        .fit(request.getFit())
                        .rating(request.getRating())
                        .review(request.getReview())
                        .style(style)
                        .size(request.getSize())
                        .reviewedBy(user)
                        .productId(id);

                if (null != imageUrls) {
                    rBuilder.images(imageUrls);
                }

                Review created = rBuilder.build();

                user.getReviews().add(created);

                reviewRepository.save(created);

                // 방금 쓴 리뷰가 평균 계산과 응답 목록에 들어가야 한다 — 아래 flush 뒤 질의가 DB 에서 센다(빠지면
                // 쓴 직후 화면에 자기 리뷰가 보이지 않고 평점도 갱신 전 값으로 계산된다).
                // [JA] 今書いたレビューが平均計算と応答一覧に入らなければならない — 下の flush 後のクエリが DB で数える(抜けると
                //      書いた直後に画面に自分のレビューが見えず、評価も更新前の値で計算される)。
            }
            // 평균은 별점별 수로(방금 쓴 리뷰도 든다 — 질의 전에 Hibernate 가 flush 한다), 응답은 첫 쪽만.
            // [JA] 平均は評点ごとの件数で(今書いたレビューも入る — クエリの前に Hibernate が flush する)、応答は最初のページだけ。
            reviewRepository.flush();
            return new Written(summaryOf(id).average(),
                    toDtos(pageOf(id, 0, DEFAULT_PAGE_SIZE), user.getUserId()));
        });

        // ④ 커밋 뒤 — 평점(catalog).
        // [JA] ④ コミット後 — 評価(catalog)。
        publishRating(id, w.rating());
        return w.dtos();
    }

}
