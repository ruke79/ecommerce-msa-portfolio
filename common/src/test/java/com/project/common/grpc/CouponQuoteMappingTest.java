package com.project.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;
import com.project.common.grpc.coupon.v1.QuoteRequest;
import com.project.common.grpc.coupon.v1.QuoteResponse;

/**
 * 쿠폰 견적의 DTO ↔ proto 변환 (docs/66 §11).
 *
 * <p>여기서 보는 것은 <b>금액이 왕복에서 변하지 않는가</b> 하나다. 이 값이 주문 총액이 되고, 결제 검증은 결제액과 주문 총액이 같은지만
 * 보므로, 끝자리가 흔들리면 결제가 통째로 막히거나(불일치) 틀린 금액이 청구된다.
 */
// [JA] クーポン見積の DTO ↔ proto 変換。見るのは「金額が往復で変わらないか」。この値が注文総額になる。
@DisplayName("쿠폰 견적 — DTO ↔ proto 변환")
class CouponQuoteMappingTest {

    private static CartDto cart(BigDecimal total, CartProductDto... products) {
        return CartDto.builder().cartTotal(total).products(List.of(products)).build();
    }

    private static CartProductDto line(String productId, String price, int qty) {
        return CartProductDto.builder().productId(productId)
                .price(price == null ? null : new BigDecimal(price)).qty(qty).build();
    }

    @Test
    @DisplayName("🔴 금액은 끝자리까지 왕복한다 — 소수 둘 · 0 으로 끝나는 자리 · 큰 수(지수 표기 금지)")
    void moneySurvivesTheRoundTrip() {
        for (String amount : List.of("59.97", "6.00", "0.01", "1200000000.00", "0")) {
            QuoteRequest request = CouponQuoteMapping.toProto(7L, "WELCOME10",
                    cart(new BigDecimal(amount), line("10", amount, 1)));

            assertThat(request.getCart().getTotal()).as(amount + " 가 그대로").isEqualTo(amount);
            assertThat(request.getCart().getLines(0).getPrice()).isEqualTo(amount);
            // 되돌려도 자릿수가 같다(6.00 → 6 이 되지 않는다)
            // [JA] 戻しても桁数が同じ(6.00 → 6 にならない)
            assertThat(CouponQuoteMapping.cartOf(request).getCartTotal().toPlainString()).isEqualTo(amount);
        }
    }

    @Test
    @DisplayName("🔴 응답의 금액 없음은 null 로 돌아온다 — 빈 문자열을 0 으로 읽으면 '할인 0원' 이 아니라 '공짜' 가 된다")
    void missingAmountsAreNullNotZero() {
        QuoteResponse rejected = CouponQuoteMapping.toProto(null, null, "사용 기간이 지난 쿠폰입니다.");

        assertThat(rejected.getTotalAfterDiscount()).isEmpty();
        assertThat(rejected.getDiscountAmount()).isEmpty();
        assertThat(CouponQuoteMapping.totalAfterDiscount(rejected)).isNull();
        assertThat(CouponQuoteMapping.discountAmount(rejected)).isNull();
        assertThat(rejected.getMessage()).isEqualTo("사용 기간이 지난 쿠폰입니다.");

        QuoteResponse applied = CouponQuoteMapping.toProto(new BigDecimal("53.97"), new BigDecimal("6.00"), "");
        assertThat(CouponQuoteMapping.totalAfterDiscount(applied).toPlainString()).isEqualTo("53.97");
        assertThat(CouponQuoteMapping.discountAmount(applied).toPlainString()).isEqualTo("6.00");
        assertThat(applied.getMessage()).isEmpty();
    }

    @Test
    @DisplayName("🔴 금액이 숫자가 아니면 거절한다 — 조용히 0 으로 읽지 않는다(서버 입구에서 INVALID_ARGUMENT)")
    void nonNumericMoneyIsRejected() {
        QuoteRequest bad = CouponQuoteMapping.toProto(7L, "W", cart(new BigDecimal("1")))
                .toBuilder()
                .setCart(com.project.common.grpc.coupon.v1.Cart.newBuilder().setTotal("59,97"))
                .build();

        assertThatThrownBy(() -> CouponQuoteMapping.cartOf(bad))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("59,97");   // 값은 메시지에 싣지 않는다
        // [JA] 値はメッセージに載せない
    }

    @Test
    @DisplayName("장바구니가 없으면 null — HTTP 의 '본문 없음' 과 같다(coupon 이 직접 읽는다)")
    void noCartMeansNull() {
        QuoteRequest request = CouponQuoteMapping.toProto(7L, "WELCOME10", null);

        assertThat(request.hasCart()).isFalse();
        assertThat(CouponQuoteMapping.cartOf(request)).isNull();
    }

    @Test
    @DisplayName("빈 값 — 상품 id 빈 문자열은 null 로, 단가 없는 줄 · null 줄 · 상품 없는 장바구니도 깨지지 않는다")
    void emptyValues() {
        CartDto withHoles = CartDto.builder()
                .cartTotal(null)
                .products(Arrays.asList(line(null, null, 0), null))
                .build();

        QuoteRequest request = CouponQuoteMapping.toProto(null, null, withHoles);

        assertThat(request.getUserId()).isZero();
        assertThat(request.getCouponName()).isEmpty();
        assertThat(request.getCart().getTotal()).isEmpty();
        assertThat(request.getCart().getLinesCount()).isEqualTo(1);   // null 줄은 빠진다
        // [JA] null の行は外れる

        CartDto rebuilt = CouponQuoteMapping.cartOf(request);
        assertThat(rebuilt.getCartTotal()).isNull();
        assertThat(rebuilt.getProducts()).singleElement().satisfies(p -> {
            assertThat(p.getProductId()).isNull();
            assertThat(p.getPrice()).isNull();
            assertThat(p.getQty()).isZero();
        });

        QuoteRequest empty = CouponQuoteMapping.toProto(7L, "W", CartDto.builder().build());
        assertThat(CouponQuoteMapping.cartOf(empty).getProducts()).isEmpty();
    }
}
