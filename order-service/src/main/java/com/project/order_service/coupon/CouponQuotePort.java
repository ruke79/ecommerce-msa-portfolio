package com.project.order_service.coupon;

import com.project.common.dto.CartDto;
import com.project.common.grpc.NotUpstreamCall;
import com.project.order_service.client.CouponServiceClient;

/**
 * coupon 의 쿠폰 견적을 부르는 입구 — 전송(HTTP · gRPC)을 {@code OrderPricing} 에서 떼어 놓는다(docs/66 §11).
 *
 * <p>구현은 둘이고 설정 {@code coupon.rpc.transport}(COUPON_RPC_TRANSPORT)로 고른다 — {@code http}(기본) · {@code grpc}.
 * 둘 다 coupon 의 같은 서비스 메서드에 닿으므로 깎이는 금액은 같다.
 *
 * <p>결과 모양은 {@link CouponServiceClient.Quote} 를 그대로 쓴다 — 전송을 바꾸는 일이 부르는 쪽의 타입까지 바꾸지 않게. 쿠폰
 * <b>사용 처리</b>({@code claimForPayment})는 이 입구에 없다(견적만 gRPC 로 옮겼다 — docs/66 §11).
 */
// [JA] coupon のクーポン見積を呼ぶ入口 — 伝送(HTTP・gRPC)を OrderPricing から切り離す。設定 coupon.rpc.transport で選ぶ。
public interface CouponQuotePort {

    /**
     * @param cart 주문이 읽은 그 장바구니 — coupon 은 이것으로 계산한다(CP1: coupon 이 다시 읽으면 그 사이 바뀐 금액이 청구된다).
     * @throws RuntimeException coupon 에 닿지 못했거나 거절당했다 — 부르는 쪽이 주문을 거절한다(금액을 정할 수 없다).
     */
    // [JA] cart は注文が読んだそのカート。coupon に届かないか拒否されたら、呼ぶ側が注文を拒否する(金額を決められない)。
    CouponServiceClient.Quote quote(Long userId, String couponName, CartDto cart);

    /** 지금 쓰는 전송(로그 · 시험용). */
    // [JA] 今使っている伝送(ログ · テスト用)。
    @NotUpstreamCall
    String transport();
}
