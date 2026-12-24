package com.project.coupon_service.message.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.coupon_service.config.WelcomeCouponProperties;
import com.project.coupon_service.controller.CouponControllerAccess;
import com.project.coupon_service.service.CouponService;

/**
 * docs/133 §5-3 — 합성 고객은 가입 쿠폰도 기획전 쿠폰도 받지 않는다.
 * [JA] docs/133 §5-3 — 合成顧客は加入クーポンもイベントクーポンも受け取らない。
 */
@DisplayName("docs/133 P1-2 — 합성 고객 쿠폰")
class SyntheticCouponTest {

    @Test
    @DisplayName("🔴 합성 가입(user-created synthetic=true)에는 가입 쿠폰을 만들지 않는다 — 보통 가입은 그대로")
    void noWelcomeCouponForSynthetic() {
        CouponService coupons = mock(CouponService.class);
        UserMessageListener listener = new UserMessageListener(coupons, new WelcomeCouponProperties());

        listener.userCreated(UserCreatedRequest.builder().userId(9001L).synthetic(true).build());
        verify(coupons, never()).create(any());

        listener.userCreated(UserCreatedRequest.builder().userId(7L).build());
        verify(coupons).create(any());
    }

    @Test
    @DisplayName("🔴 합성 고객(User-Synthetic)은 기획전 쿠폰을 받지 않는다 — 고객군 ALL 은 세그먼트를 묻지 않으므로 여기서 막는다")
    void noEventCouponForSynthetic() {
        CouponService coupons = mock(CouponService.class);
        when(coupons.claimEventCoupon(anyString(), anyLong())).thenReturn(CouponService.ClaimResult.alreadyOwned());

        ResponseEntity<?> res = CouponControllerAccess.claim(coupons, "autumn", 9001L, "true");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((Map<?, ?>) res.getBody()).get("status")).isEqualTo("NOT_ELIGIBLE");
        verify(coupons, never()).claimEventCoupon(anyString(), anyLong());

        CouponControllerAccess.claim(coupons, "autumn", 7L, null);
        verify(coupons).claimEventCoupon("autumn", 7L);
    }
}
