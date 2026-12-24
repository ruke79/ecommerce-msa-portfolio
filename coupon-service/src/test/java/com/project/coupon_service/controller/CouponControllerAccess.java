package com.project.coupon_service.controller;

import org.springframework.http.ResponseEntity;

import com.project.coupon_service.service.CouponService;

/** 시험용 — 패키지 밖에서 기획전 받기를 부른다. [JA] 試験用 — パッケージ外からイベント受け取りを呼ぶ。 */
public final class CouponControllerAccess {

    private CouponControllerAccess() {
    }

    public static ResponseEntity<?> claim(CouponService coupons, String slug, Long userId, String synthetic) {
        return new CouponController(coupons).claimEventCoupon(slug, userId, synthetic);
    }
}
