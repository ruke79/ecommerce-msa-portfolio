package com.project.order_service.coupon;

import com.project.common.dto.CartDto;
import com.project.order_service.client.CouponServiceClient;

import lombok.RequiredArgsConstructor;

/**
 * HTTP(Feign) — 지금까지의 쿠폰 견적 경로({@code /api/coupon/internal/quote}).
 *
 * <p>서킷 브레이커로 감싼 클라이언트를 그대로 받는다({@code UpstreamCircuitBreakerConfig} 의 {@code order-coupon}) — 이 경로의
 * 동작은 전송 스위치가 생기기 전과 한 글자도 다르지 않다.
 */
// [JA] HTTP(Feign) — これまでのクーポン見積の経路。サーキットブレーカーで包んだクライアントをそのまま受け取る。
@RequiredArgsConstructor
public class FeignCouponQuotePort implements CouponQuotePort {

    private final CouponServiceClient coupon;

    @Override
    public CouponServiceClient.Quote quote(Long userId, String couponName, CartDto cart) {
        return coupon.quote(userId, couponName, cart);
    }

    @Override
    public String transport() {
        return "http";
    }
}
