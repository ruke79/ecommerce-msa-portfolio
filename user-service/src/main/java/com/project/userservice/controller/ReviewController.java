package com.project.userservice.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import com.project.common.exception.ClientMessage;

import java.io.IOException;
import java.util.List;


import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.project.common.constants.StatusMessages;
import com.project.common.response.MessageResponse;
import com.project.userservice.dto.ReviewDto;

import com.project.userservice.security.request.ReviewRequest;
import com.project.userservice.security.response.ReviewsResponse;
import com.project.userservice.service.ReviewLikeService;
import com.project.userservice.service.ReviewService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("api/review")
@RequiredArgsConstructor
public class ReviewController {


    private final ReviewService reviewService;

    private final ReviewLikeService reviewLikeService;

    private final io.micrometer.core.instrument.MeterRegistry meterRegistry;

    /** 옛 목록 경로가 불린 수 — 0 으로 머물면 다음 릴리스에서 그 경로를 지운다. */
    // [JA] 旧一覧パスが呼ばれた回数 — 0 のままなら次のリリースでそのパスを消す。
    static final String LEGACY_LIST_COUNTER = "review.list.legacy.requests";

    
    /**
     * 리뷰 목록. 로그인하지 않아도 볼 수 있다.
     *
     * <p>{@code userDetails} 는 <b>있으면 쓰고 없으면 만다</b>. 로그인 상태라면 각 리뷰에
     * "내가 좋아요를 눌렀는지"({@code likedByMe})가 함께 내려가고, 비로그인이면 그 값이
     * 전부 false 다. 이 값이 없으면 프론트가 버튼을 빈 상태로만 그리게 되고, 새로고침할
     * 때마다 다시 누를 수 있는 것처럼 보인다.
     *
     * <p>[JA] レビュー一覧。ログインしなくても見られる。
     * {@code userDetails} は<b>あれば使い、なければ使わない</b>。ログイン状態なら各レビューに「自分がいいねを押したか」
     * ({@code likedByMe})が一緒に返り、未ログインならその値はすべて false。この値がないとフロントがボタンを空の状態でしか
     * 描けず、リロードのたびにまた押せるように見える。
     */
    @Operation(summary = "商品のレビュー一覧(旧)",
            description = "件数が多いときは /reviews/{productId}/page を使う。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = com.project.userservice.security.response.ReviewsResponse.class)))
    @ApiResponse(responseCode = "400", description = "読めなかった")
    @GetMapping("/reviews/{productId}")
    ResponseEntity<?> getReviews(@PathVariable("productId") Long productId,
            @AuthenticationPrincipal UserDetails userDetails) {

            // 옛 경로 — 한 릴리스만 둔다(docs/122 §8). 아직 불리는지 이 계수기로 보고 다음 릴리스에서 지운다.
            // [JA] 旧パス — 一リリースだけ残す。まだ呼ばれているかをこのカウンタで見て次のリリースで消す。
            meterRegistry.counter(LEGACY_LIST_COUNTER).increment();

            try {

                String viewer = userDetails == null ? null : userDetails.getUsername();

                ReviewsResponse result = reviewService.getReviews(productId, viewer);

                return new ResponseEntity<>(result, HttpStatus.OK);
            } catch(RuntimeException e) {
                // 조회 실패다(등록 실패가 아니다). 원인은 로그에 남긴다(B-69) — 리뷰 본문은 싣지 않는다.
                // [JA] 照会の失敗(登録の失敗ではない)。原因はログに残す(B-69) — レビュー本文は載せない。
                log.warn("리뷰 목록 조회 실패 productId={}", productId, e);
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new MessageResponse(StatusMessages.REVIEW_LOAD_FAILED));
            }

    }

    /**
     * 리뷰 목록 한 쪽(docs/122 R1 · R2) — 최신순, {@code size} 는 서버가 1 ~ {@link ReviewService#MAX_PAGE_SIZE} 로 자른다.
     * 총수 · 평균 · 별점 분포 · 내 리뷰를 함께 싣는다. 로그인하지 않아도 볼 수 있다(그때 {@code mine} 은 null).
     */
    // [JA] レビュー一覧の一ページ — 新しい順、size はサーバーが切る。総数 · 平均 · 分布 · 自分のレビューも載せる。
    @Operation(summary = "商品のレビュー一覧(ページ)",
            description = "新しい順。page は 0 始まり、size は 1 〜 50。average と starCounts は全レビューの集計、mine はログイン中の人のレビュー(なければ null)。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = com.project.userservice.security.response.ReviewPageResponse.class)))
    @ApiResponse(responseCode = "400", description = "読めなかった")
    @GetMapping("/reviews/{productId}/page")
    ResponseEntity<?> getReviewPage(@PathVariable("productId") Long productId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "" + ReviewService.DEFAULT_PAGE_SIZE) int size,
            @AuthenticationPrincipal UserDetails userDetails) {
        try {
            String viewer = userDetails == null ? null : userDetails.getUsername();
            return ResponseEntity.ok(reviewService.getReviewPage(productId, viewer, page, size));
        } catch (RuntimeException e) {
            log.warn("리뷰 목록 조회 실패 productId={} page={}", productId, page, e);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.REVIEW_LOAD_FAILED));
        }
    }

    /**
     * 리뷰 좋아요 토글 — 안 눌렀으면 누르고, 눌렀으면 취소한다.
     *
     * <p><b>왜 토글 하나인가.</b> 좋아요/취소를 두 엔드포인트로 나누면 클라이언트가 현재
     * 상태를 알고 있어야 올바른 쪽을 부를 수 있다. 화면이 낡은 상태를 들고 있으면(다른 탭에서
     * 이미 눌렀다든지) 요청이 엇나간다. 토글은 서버가 현재 상태를 보고 방향을 정하므로
     * 그런 어긋남이 없고, 결과로 <b>서버가 다시 센</b> 개수와 상태를 함께 돌려준다.
     *
     * <p>로그인은 필수다. 좋아요는 (리뷰, 사용자) 한 쌍으로 저장되므로 익명에게는 저장할
     * 신원이 없고, 신원 없이 허용하면 한 사람이 무한히 누를 수 있다.
     *
     * <p>[JA] レビューのいいねトグル — 押していなければ押し、押していれば取り消す。
     * <b>なぜトグル一つなのか。</b>いいね/取消を二つのエンドポイントに分けると、クライアントが現在の状態を
     * 知っていないと正しい方を呼べない。画面が古い状態を持っていると(別のタブで既に押したなど)リクエストが食い違う。
     * トグルはサーバーが現在の状態を見て方向を決めるのでそうした食い違いがなく、結果として<b>サーバーが数え直した</b>
     * 件数と状態を一緒に返す。
     * ログインは必須だ。いいねは(レビュー, ユーザー)の組で保存されるので匿名には保存する身元がなく、
     * 身元なしで許すと一人が無限に押せる。
     */
    @Operation(summary = "レビューの「いいね」を切り替える",
            description = "押すたびに付ける · 外すが入れ替わる。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = com.project.userservice.dto.ReviewLikeDto.class)))
    @ApiResponse(responseCode = "404", description = "存在しないレビュー")
    @PostMapping("/like/{reviewId}")
    ResponseEntity<?> toggleLike(@PathVariable("reviewId") Long reviewId,
            @AuthenticationPrincipal UserDetails userDetails) {

        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.LOGIN_REQUIRED));
        }

        try {
            return new ResponseEntity<>(
                    reviewLikeService.toggle(userDetails.getUsername(), reviewId), HttpStatus.OK);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }



    @Operation(summary = "レビューを書く",
            description = "multipart。review は JSON、image は省略できる。商品を受け取った人だけが書ける。すでに書いていれば更新し、image を省くと前の画像を残す。応答は商品のレビュー一覧。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = com.project.userservice.dto.ReviewDto.class))))
    @ApiResponse(responseCode = "400", description = "入力の誤り(本文 · 星 · 色など)")
    @ApiResponse(responseCode = "403", description = "この商品を受け取っていない")
    @ApiResponse(responseCode = "503", description = "受け取りの確認ができない(やり直せる)")
    @PostMapping("/add/{productId}")
    ResponseEntity<?> addReview(@PathVariable("productId") Long id, @RequestPart("review") ReviewRequest request, 
    @RequestPart(value="image", required=false) List<MultipartFile> images,    @AuthenticationPrincipal UserDetails userDetails) throws IOException  {
           
            if (null != userDetails) {
                String username = userDetails.getUsername();

                try {

                    List<ReviewDto> result = reviewService.addReview(username, id, request, images);

                    return new ResponseEntity<>(result, HttpStatus.OK);
                } catch (com.project.userservice.service.ReviewNotAllowedException e) {
                    // 받은 상품이 아니면 403, 구매 여부를 확인하지 못했으면 503(docs/57 §13).
                    // [JA] 受け取った商品でなければ 403、購入有無を確認できなければ 503(docs/57 §13)。
                    return ResponseEntity.status(e.isUnavailable() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.FORBIDDEN)
                            .body(new MessageResponse(ClientMessage.of(e)));
                } catch(RuntimeException e) {
                    // 검증 문구("사이즈를 선택해 주세요." 등)는 그대로, 그 밖의 오류는 일반 문구로(ClientMessage).
                    // [JA] 検証文言(「サイズを選択してください。」など)はそのまま、その他のエラーは一般文言で(ClientMessage)。
                    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e, StatusMessages.REVIEW_REGISTRATION_FAILED)));
                }

            }
            else {
                // 로그인하지 않은 요청은 401 + JSON 문구.
                // [JA] ログインしていないリクエストは 401 + JSON の文言。
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(new MessageResponse(StatusMessages.LOGIN_REQUIRED));
            }
            
        }

        
        @Operation(summary = "自分のレビューを消す",
                description = "応答は商品のレビュー一覧。")
        @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = com.project.userservice.dto.ReviewDto.class))))
        @ApiResponse(responseCode = "400", description = "消せなかった")
        @ApiResponse(responseCode = "404", description = "自分のレビューがない")
        @DeleteMapping("/delete/{productId}") 
        ResponseEntity<?> deleteReview( @PathVariable("productId") Long productId,
        @AuthenticationPrincipal UserDetails userDetails
        )  {
            
           
            if (null != userDetails) {
                String username = userDetails.getUsername();

                try {

                    List<ReviewDto> response = reviewService.deleteReview(username, productId);

                    return new ResponseEntity<>(response, HttpStatus.OK);

                } catch (java.util.NoSuchElementException e) {
                    // 지울 내 리뷰가 없다 — 200 이면 화면이 "삭제되었습니다" 를 띄운다.
                    // [JA] 消す自分のレビューがない — 200 だと画面が「削除しました」を出してしまう。
                    return ResponseEntity.status(HttpStatus.NOT_FOUND)
                            .body(new MessageResponse(ClientMessage.of(e, StatusMessages.REVIEW_DELETE_FAILED)));
                } catch(RuntimeException e) {
                    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.REVIEW_DELETE_FAILED));
                }

            }
            else {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(new MessageResponse(StatusMessages.LOGIN_REQUIRED));
            }
            
        }

    
}
