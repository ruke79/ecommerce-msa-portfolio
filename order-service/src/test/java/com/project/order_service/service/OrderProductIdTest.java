package com.project.order_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;

/**
 * 주문 품목의 상품 id 는 장바구니 <b>줄</b> id 가 아니라 <b>상품</b> id 다.
 *
 * <p>🐛 예전에는 {@code CartProductDto.id}(장바구니 줄 TSID)를 상품 id 로 저장했다. 어느 상품도 가리키지 않는 값이라 재고 예약은
 * "품절", 결제 뒤 차감은 "상품 없음 → 전량 부족 → 자동 환불", 장바구니 비우기는 불일치, 리뷰는 "구매하지 않음" 이 됐다.
 *
 * <p>[JA] 注文品目の商品 id はカートの<b>行</b> id ではなく<b>商品</b> id である。
 *
 * <p>🐛 以前は {@code CartProductDto.id}(カート行の TSID)を商品 id として保存していた。
 * どの商品も指さない値なので、在庫予約は「品切れ」、決済後の差し引きは「商品なし → 全量不足 → 自動返金」、カートの空化は不一致、
 * レビューは「購入していない」になった。
 */
@DisplayName("주문 품목 — 상품 id")
class OrderProductIdTest {

    private static CartProductDto line(String lineId, String productId) {
        return CartProductDto.builder().id(lineId).productId(productId).name("Italian Olive Oil").size("").qty(1).build();
    }

    @Test
    @DisplayName("🔴 줄 id 가 아니라 상품 id 를 쓴다")
    void usesProductIdNotLineId() {
        assertThat(OrderDataService.requireProductId(line("786912345678901234", "1"))).isEqualTo(1L);
    }

    @Test
    @DisplayName("상품 id 가 없으면 주문을 만들지 않는다 — 줄 id 로 대신하지 않는다")
    void missingProductIdRefuses() {
        assertThatThrownBy(() -> OrderDataService.requireProductId(line("786912345678901234", null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> OrderDataService.requireProductId(line("786912345678901234", " ")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("🔴 상품 id 가 없는 줄이 섞이면 이유를 말하고 거절한다 — cart 에 되묻지 않는다")
    void refusesLinesWithoutProductId() {
        for (String missing : new String[] {null, "", " "}) {
            CartDto cart = CartDto.builder().products(List.of(line("11", "95"), line("12", missing))).build();
            assertThatThrownBy(() -> OrderService.requireProductIds(cart))
                    .isInstanceOf(com.project.order_service.domain.exception.OrderDomainException.class)
                    .hasMessage(OrderService.MISSING_PRODUCT_MESSAGE);
        }
        OrderService.requireProductIds(CartDto.builder().products(List.of(line("11", "95"))).build());
    }
}
