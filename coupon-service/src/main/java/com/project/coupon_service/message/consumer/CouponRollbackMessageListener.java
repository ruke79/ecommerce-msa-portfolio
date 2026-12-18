package com.project.coupon_service.message.consumer;


import org.springframework.stereotype.Service;

import com.project.common.message.dto.request.CouponRollbackRequest;
import com.project.coupon_service.model.Coupon;
import com.project.coupon_service.service.CouponService;

import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class CouponRollbackMessageListener {

    private final CouponService couponService;

    @Transactional
    public void couponRollback(CouponRollbackRequest request) {

        Coupon coupon = couponService.couponRollback(request);

        if (coupon == null) {
            // 되돌릴 것이 없다 — 쓰이지 않았거나(결제 전 취소 · 결제 실패) 다른 주문이 썼다. 정상이다.
            // 던지지 않는다 — 다시 시도해도 결과가 같고, 던지면 결제 실패마다 DLT 한 건과 경보(KafkaDeadLetterPublished)가 생긴다.
            //    [JA] 戻すものがない — 正常。例外にすると再試行の後 DLT に行くだけ。
            log.info("쿠폰 보상 — 되돌릴 것 없음. orderId={}", request.getOrderId());
            return;
        }
        log.info("Coupon is rollbacked in coupon database with id: {}", coupon.getCouponId());
    }
}
