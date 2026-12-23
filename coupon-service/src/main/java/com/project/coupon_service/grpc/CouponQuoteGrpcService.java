package com.project.coupon_service.grpc;

import com.project.common.grpc.CouponQuoteMapping;
import com.project.common.grpc.coupon.v1.CouponQuoteGrpc;
import com.project.common.grpc.coupon.v1.QuoteRequest;
import com.project.common.grpc.coupon.v1.QuoteResponse;
import com.project.coupon_service.dto.response.CouponResponse;
import com.project.coupon_service.service.CouponService;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 쿠폰 견적의 gRPC 입구 — HTTP 입구({@code CouponController.quote})와 <b>같은 서비스 메서드</b>를 부른다(docs/66 §11).
 *
 * <p>두 입구가 같은 {@link CouponService#quote(String, Long, com.project.common.dto.CartDto)} 에 닿으므로 기간 검증 · 다른 주문의
 * 결제 중 판정 · 대상 상품 판정 · 할인 계산이 하나다. 다른 것은 전송과 오류의 모양뿐이다:
 * <ul>
 *   <li>적용되지 않았다 — <b>오류가 아니다</b>. {@code message} 에 사유(HTTP 도 200).</li>
 *   <li>사용자 id 가 없다 · 금액이 숫자가 아니다 — {@code INVALID_ARGUMENT}(HTTP 400 자리).</li>
 *   <li>그 밖의 실패 — {@code INTERNAL}. 예외 메시지는 싣지 않는다(내부 사정이 호출자에게 새지 않게).</li>
 * </ul>
 *
 * <p><b>기한을 먼저 본다.</b> 제약 있는 쿠폰의 견적은 catalog 로 카테고리를 한 번 묻는다 — 호출자가 이미 포기한 요청으로 그 왕복을
 * 더하지 않는다(docs/66 §5). order 는 견적을 못 받으면 주문을 거절하므로, 늦은 응답은 쓰이지도 않는다.
 */
// [JA] クーポン見積の gRPC の入口 — HTTP の入口と同じサービスメソッドを呼ぶ。「適用されなかった」はエラーではなく
//      message に理由。id なし · 金額が数値でないは INVALID_ARGUMENT、その他は INTERNAL(例外メッセージは載せない)。
//      期限を先に見る — 呼び出し側が諦めた要求で catalog への往復を足さない。
@Slf4j
@RequiredArgsConstructor
public class CouponQuoteGrpcService extends CouponQuoteGrpc.CouponQuoteImplBase {

    private final CouponService couponService;

    @Override
    public void quote(QuoteRequest request, StreamObserver<QuoteResponse> out) {
        if (deadlinePassed(io.grpc.Context.current())) {
            out.onError(Status.DEADLINE_EXCEEDED.withDescription("deadline exceeded before quote").asRuntimeException());
            return;
        }
        if (request.getUserId() == 0L) {
            // HTTP 는 userId 가 null 이면 "Failed to get coupons" 를 돌려주지만, gRPC 에서 0 은 "안 보냈다" 와 구별되지 않는다.
            // [JA] HTTP は userId が null なら "Failed to get coupons" を返すが、gRPC では 0 と「送っていない」が区別できない。
            // 금액이 걸린 호출이라 조용히 거절 사유로 바꾸지 않고 잘못된 요청으로 돌려준다.
            out.onError(Status.INVALID_ARGUMENT.withDescription("user_id is required").asRuntimeException());
            return;
        }
        if (request.getCouponName().isEmpty()) {
            out.onError(Status.INVALID_ARGUMENT.withDescription("coupon_name is required").asRuntimeException());
            return;
        }
        try {
            CouponResponse quote = couponService.quote(
                    request.getCouponName(), request.getUserId(), CouponQuoteMapping.cartOf(request));
            out.onNext(CouponQuoteMapping.toProto(
                    quote.getTotalAfterDiscount(), quote.getDiscountAmount(), quote.getMessage()));
            out.onCompleted();
        } catch (IllegalArgumentException e) {
            // 금액 문자열이 숫자가 아니다(CouponQuoteMapping.amount) — 메시지에 값은 들어 있지 않다.
            // [JA] 金額の文字列が数値でない(CouponQuoteMapping.amount) — メッセージに値は入っていない。
            out.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            log.warn("쿠폰 견적(gRPC) 실패 — userId={} ({})", request.getUserId(), e.getClass().getSimpleName());
            out.onError(Status.INTERNAL.withDescription("coupon quote failed").asRuntimeException());
        }
    }

    /** 호출자가 이미 포기했는가 — 취소됐거나 남은 기한이 응답에 쓸 여유(200ms)도 안 된다. 기한이 없으면 false. */
    // [JA] 呼び出し側がすでに諦めたか — キャンセル済みか、残りの期限が応答の余裕(200ms)にも足りない。期限がなければ false。
    static boolean deadlinePassed(io.grpc.Context context) {
        if (context.isCancelled()) {
            return true;
        }
        io.grpc.Deadline deadline = context.getDeadline();
        return deadline != null && deadline.timeRemaining(java.util.concurrent.TimeUnit.MILLISECONDS) <= 200;
    }
}
