package com.project.common.grpc;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;
import com.project.common.grpc.coupon.v1.Cart;
import com.project.common.grpc.coupon.v1.Line;
import com.project.common.grpc.coupon.v1.QuoteRequest;
import com.project.common.grpc.coupon.v1.QuoteResponse;

/**
 * 쿠폰 견적의 DTO ↔ proto 변환 — 서버(coupon)와 클라이언트(order)가 <b>같은 변환</b>을 쓴다(docs/66 §11).
 *
 * <p>HTTP 경로와 gRPC 경로가 같은 서비스 메서드({@code CouponService.quote(couponName, userId, cart)})에 닿게 하는 것이 목적이다.
 * 그래야 {@code COUPON_RPC_TRANSPORT} 를 바꿔도 깎이는 금액이 같다 — 전송만 바뀐다.
 *
 * <p><b>금액은 문자열이다.</b> {@code BigDecimal.toPlainString()} ↔ {@code new BigDecimal(String)} — Avro 의 금액과 같은 규칙이다
 * (PaymentRequest.avsc). double 로 보내면 왕복에서 끝자리가 흔들리고, 그 값이 결제 검증의 기준 금액이 된다. 지수 표기({@code 1E+2})가
 * 섞이지 않게 {@code toPlainString()} 을 쓴다 — 받는 쪽은 둘 다 읽지만, 로그 · DB 에 그대로 남는 값이라 모양을 하나로 둔다.
 *
 * <p>proto3 에는 null 이 없다. 기본값(빈 문자열 · 0)을 어떻게 읽는지가 두 경로의 차이를 만들 수 있는 자리라 여기서 정한다:
 * <ul>
 *   <li>금액 빈 문자열 → null. HTTP 의 null 과 같다 — {@code totalAfterDiscount} 가 null 이면 order 가 (기준 금액 − 할인액)으로 계산한다.</li>
 *   <li>{@code productId} 빈 문자열 → null. 상품 id 가 없는 줄은 카테고리 대상이 아닌 것으로 취급된다(저쪽의 null 과 같은 길).</li>
 *   <li>{@code message} 는 그대로 — 빈 문자열이 "적용됐다" 는 뜻이다(HTTP 도 같다).</li>
 * </ul>
 *
 * <p>나르는 것은 견적 계산이 장바구니에서 읽는 것뿐이다(총액 · 줄의 상품 id · 단가 · 수량). 장바구니 DTO 에 필드가 늘면
 * 가드 B-73 ⑤ 가 울려 proto 를 다시 보게 한다 — 조용히 한쪽 전송만 모르는 필드로 계산하지 않도록.
 */
// [JA] クーポン見積の DTO ↔ proto 変換 — サーバー(coupon)とクライアント(order)が同じ変換を使う。金額は文字列
//      (BigDecimal.toPlainString() ↔ new BigDecimal(String)) — double にすると往復で末尾が揺れ、その値が決済検証の
//      基準金額になる。proto3 に null はないので、既定値の読み方(金額の空文字列 → null、productId の空文字列 → null、
//      message はそのまま)をここで決める。運ぶのは見積計算がカートから読むものだけ(合計 · 行の商品 id · 単価 · 数量)。
public final class CouponQuoteMapping {

    private CouponQuoteMapping() {
    }

    // ── 클라이언트(order) → 서버(coupon) ──────────────────────────────
    // [JA] クライアント(order) → サーバー(coupon)

    public static QuoteRequest toProto(Long userId, String couponName, CartDto cart) {
        QuoteRequest.Builder b = QuoteRequest.newBuilder()
                .setUserId(userId == null ? 0L : userId)
                .setCouponName(couponName == null ? "" : couponName);
        if (cart != null) {
            b.setCart(toProto(cart));
        }
        return b.build();
    }

    private static Cart toProto(CartDto cart) {
        Cart.Builder b = Cart.newBuilder().setTotal(money(cart.getCartTotal()));
        if (cart.getProducts() != null) {
            for (CartProductDto item : cart.getProducts()) {
                if (item == null) {
                    continue;
                }
                b.addLines(Line.newBuilder()
                        .setProductId(item.getProductId() == null ? "" : item.getProductId())
                        .setPrice(money(item.getPrice()))
                        .setQty(item.getQty())
                        .build());
            }
        }
        return b.build();
    }

    /** 서버 쪽 — proto 요청에서 계산용 장바구니를 만든다. 계산이 읽지 않는 필드는 채우지 않는다. */
    // [JA] サーバー側 — proto のリクエストから計算用のカートを作る。計算が読まないフィールドは埋めない。
    public static CartDto cartOf(QuoteRequest request) {
        if (!request.hasCart()) {
            // HTTP 의 "본문 없음" 과 같다 — coupon 이 cart-service 에서 직접 읽는다.
            // [JA] HTTP の「本文なし」と同じ — coupon が cart-service から直接読む。
            return null;
        }
        Cart cart = request.getCart();
        List<CartProductDto> products = new ArrayList<>();
        for (Line line : cart.getLinesList()) {
            products.add(CartProductDto.builder()
                    .productId(line.getProductId().isEmpty() ? null : line.getProductId())
                    .price(amount(line.getPrice()))
                    .qty(line.getQty())
                    .build());
        }
        return CartDto.builder()
                .cartTotal(amount(cart.getTotal()))
                .products(products)
                .build();
    }

    // ── 서버(coupon) → 클라이언트(order) ──────────────────────────────
    // [JA] サーバー(coupon) → クライアント(order)

    public static QuoteResponse toProto(BigDecimal totalAfterDiscount, BigDecimal discountAmount, String message) {
        return QuoteResponse.newBuilder()
                .setTotalAfterDiscount(money(totalAfterDiscount))
                .setDiscountAmount(money(discountAmount))
                .setMessage(message == null ? "" : message)
                .build();
    }

    public static BigDecimal totalAfterDiscount(QuoteResponse response) {
        return amount(response.getTotalAfterDiscount());
    }

    public static BigDecimal discountAmount(QuoteResponse response) {
        return amount(response.getDiscountAmount());
    }

    // ── 금액 ─────────────────────────────────────────────────────────
    // [JA] 金額

    /** null → 빈 문자열(proto3 의 "없음"). 지수 표기를 만들지 않는다. */
    // [JA] null → 空文字列(proto3 の「なし」)。指数表記は作らない。
    private static String money(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }

    /**
     * 빈 문자열 → null. 숫자가 아니면 {@link IllegalArgumentException} — 조용히 0 으로 읽으면 "할인 0원" 이 아니라
     * "공짜" 가 될 수 있는 자리다(기준 금액도 같은 길로 온다). 서버 입구에서 INVALID_ARGUMENT 로 바뀐다.
     */
    // [JA] 空文字列 → null。数値でなければ IllegalArgumentException — 黙って 0 として読むと「割引 0 円」ではなく
    //      「無料」になりうる場所だ(基準金額も同じ道で来る)。サーバーの入口で INVALID_ARGUMENT に変わる。
    private static BigDecimal amount(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("금액이 숫자가 아니다");
        }
    }
}
