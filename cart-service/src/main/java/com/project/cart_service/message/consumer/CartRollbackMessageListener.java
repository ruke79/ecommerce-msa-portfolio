package com.project.cart_service.message.consumer;


import org.springframework.stereotype.Service;

import com.project.cart_service.model.Cart;
import com.project.cart_service.service.CartService;
import com.project.common.message.dto.request.CartRollbackRequest;

import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 결제 실패 보상(cart-rollback) — 장바구니의 쿠폰 적용액을 지운다.
 *
 * <p>장바구니가 없으면({@code cartRollback} 이 null) 건너뛴다 — 되돌릴 쿠폰 적용액이 없다는 뜻일 뿐이다(마지막 줄을 빼 행이
 * 지워졌거나 · 탈퇴 · 나중 주문의 cart-empty 뒤에 온 재전달). 예외로 던지면 재시도 끝에 DLT 로 가 경보가 울린다.
 *
 * <p>[JA] 決済失敗の補償 — カートのクーポン適用額を消す。カートがなければ戻すものがないだけ — 飛ばす(例外にすると DLT・警報まで行く)。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CartRollbackMessageListener {

    private final CartService cartService;

    @Transactional
    public void cartRollback(CartRollbackRequest request) {
        Cart cart = cartService.cartRollback(request);
        if (cart == null) {
            log.info("결제 실패 보상 — 장바구니가 없어 건너뛴다. userId={}", request.getUserId());
            return;
        }
        log.debug("결제 실패 보상 — 쿠폰 적용액을 지웠다. cartId={}", cart.getCartId());
    }

}
