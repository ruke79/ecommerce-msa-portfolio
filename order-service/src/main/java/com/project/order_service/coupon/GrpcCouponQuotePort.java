package com.project.order_service.coupon;

import java.util.concurrent.TimeUnit;

import com.project.common.dto.CartDto;
import com.project.common.grpc.CouponQuoteMapping;
import com.project.common.grpc.coupon.v1.CouponQuoteGrpc;
import com.project.common.grpc.coupon.v1.QuoteResponse;
import com.project.order_service.client.CouponServiceClient;

import io.grpc.Channel;
import io.grpc.StatusRuntimeException;
import lombok.extern.slf4j.Slf4j;

/**
 * gRPC — 쿠폰 견적(docs/66 §11).
 *
 * <h3>기한(deadline)</h3>
 *
 * <p>호출마다 기한을 건다(기본 3초). HTTP 의 읽기 제한(5초)과 달리 기한은 <b>서버로 전파된다</b> — coupon 은 기한이 지난 호출을 알고
 * (Context 가 취소된다) catalog 로 카테고리를 묻는 왕복을 더하지 않는다. 주문 쪽이 이미 포기한 견적을 끝까지 계산하지 않게 한다.
 *
 * <h3>실패</h3>
 *
 * <p>{@link StatusRuntimeException}(UNAVAILABLE · DEADLINE_EXCEEDED · UNAUTHENTICATED …)을 그대로 던진다 — {@code OrderPricing} 이
 * HTTP 실패와 똑같이 "쿠폰을 확인하지 못했다 → 주문 거절" 로 읽는다(금액을 정할 수 없는데 주문을 만들지 않는다). 상태 코드는 여기서 한 번
 * 남긴다(어느 쪽 문제인지 가르는 단서: UNAUTHENTICATED · PERMISSION_DENIED 면 인증서 · 경로 규칙, UNAVAILABLE 이면 연결,
 * DEADLINE_EXCEEDED 면 coupon 이 느림, INVALID_ARGUMENT 면 보낸 값).
 *
 * <p>서킷 브레이커는 이 클래스 <b>밖</b>에 있다 — {@code CouponQuoteTransportConfig} 가 이 포트를 {@code order-coupon-grpc}
 * 브레이커로 감싼다({@code GrpcUpstreamFailures.withBreaker}, docs/66 §11-7 ①). coupon 이 UNAVAILABLE · DEADLINE_EXCEEDED ·
 * INTERNAL 을 되풀이하면 열리고, 열린 동안은 기한 3초를 기다리지 않고 {@code CallNotPermittedException} 으로 바로 거절한다
 * (주문 거절이라는 결과는 같고, 기다림만 사라진다). UNAUTHENTICATED · PERMISSION_DENIED · INVALID_ARGUMENT 는 세지 않는다.
 */
// [JA] gRPC — クーポン見積。呼び出しごとに期限(既定 3 秒)をかけ、期限はサーバーへ伝播する。失敗は StatusRuntimeException の
//      まま投げ、OrderPricing が HTTP の失敗と同じく「クーポンを確認できない → 注文を拒否」と読む。サーキットブレーカーは
//      このクラスの外(CouponQuoteTransportConfig が order-coupon-grpc で包む) — 開いている間は 3 秒待たずに即拒否。
@Slf4j
public class GrpcCouponQuotePort implements CouponQuotePort {

    private final CouponQuoteGrpc.CouponQuoteBlockingStub stub;
    private final long deadlineMillis;

    public GrpcCouponQuotePort(Channel channel, long deadlineMillis) {
        this.stub = CouponQuoteGrpc.newBlockingStub(channel);
        this.deadlineMillis = deadlineMillis;
    }

    @Override
    public CouponServiceClient.Quote quote(Long userId, String couponName, CartDto cart) {
        try {
            QuoteResponse response = stub.withDeadlineAfter(deadlineMillis, TimeUnit.MILLISECONDS)
                    .quote(CouponQuoteMapping.toProto(userId, couponName, cart));
            return new CouponServiceClient.Quote(
                    CouponQuoteMapping.totalAfterDiscount(response),
                    CouponQuoteMapping.discountAmount(response),
                    response.getMessage());
        } catch (StatusRuntimeException e) {
            // 쿠폰 이름 · 사유는 남기지 않는다(사용자 입력 · 안내 문구) — 상태 코드만.
            // [JA] クーポン名 · 理由は残さない(利用者の入力 · 案内文) — ステータスコードだけ。
            log.warn("쿠폰 견적(gRPC) 실패 — userId={} status={}", userId, e.getStatus().getCode());
            throw e;
        }
    }

    @Override
    public String transport() {
        return "grpc";
    }
}
