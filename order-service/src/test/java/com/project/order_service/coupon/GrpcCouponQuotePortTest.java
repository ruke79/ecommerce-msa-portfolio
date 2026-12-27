package com.project.order_service.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;
import com.project.common.grpc.CouponQuoteMapping;
import com.project.common.grpc.coupon.v1.CouponQuoteGrpc;
import com.project.common.grpc.coupon.v1.QuoteRequest;
import com.project.common.grpc.coupon.v1.QuoteResponse;
import com.project.order_service.client.CouponServiceClient;

import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

/**
 * 쿠폰 견적의 gRPC 전송 — order 쪽 (docs/66 §11).
 *
 * <p>가장 중요한 것은 <b>동등성</b>이다: 같은 coupon 응답이면 HTTP 로 받든 gRPC 로 받든 주문 금액이 같아야 전송 스위치
 * (COUPON_RPC_TRANSPORT)를 안심하고 바꿀 수 있다. 금액이 걸린 호출이라 <b>끝자리까지</b> 같아야 한다 — proto 의 금액이 문자열인
 * 까닭이다. coupon 은 메모리 안 gRPC 서버(in-process)로 흉내 낸다 — 판정 · TLS 는 coupon 의
 * {@code CouponQuoteGrpcServerTest} 가 실제 Netty 로 본다.
 */
// [JA] クーポン見積の gRPC 伝送 — order 側。同等性(同じ応答なら HTTP でも gRPC でも注文金額が同じ)を最優先で見る。
@DisplayName("쿠폰 견적 — gRPC 전송")
class GrpcCouponQuotePortTest {

    private Server server;
    private ManagedChannel channel;

    @AfterEach
    void stop() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** 주문이 읽은 장바구니 — 끝자리가 살아 있어야 하는 금액으로 만든다(19.99 × 3 + 0.50). */
    // [JA] 注文が読んだカート — 端数が残るべき金額で作る(19.99 × 3 + 0.50)。
    private static CartDto cart() {
        return CartDto.builder()
                .cartTotal(new BigDecimal("59.97"))
                .products(List.of(
                        CartProductDto.builder().productId("10").price(new BigDecimal("19.99")).qty(3)
                                .name("러닝화").size("270").shipping(new BigDecimal("0.50")).build(),
                        CartProductDto.builder().productId("11").price(new BigDecimal("0.01")).qty(1).build()))
                .build();
    }

    /** coupon 흉내(gRPC) — 받은 요청을 주면 줄 응답을 정한다. HTTP 흉내와 같은 함수를 쓴다(동등성 비교). */
    // [JA] coupon の模擬(gRPC) — 受け取ったリクエストから返す応答を決める。HTTP の模擬と同じ関数を使う(同等性の比較)。
    private GrpcCouponQuotePort grpcCoupon(Function<QuoteRequest, QuoteResponse> coupon, long deadlineMillis)
            throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new CouponQuoteGrpc.CouponQuoteImplBase() {
                    @Override
                    public void quote(QuoteRequest req, StreamObserver<QuoteResponse> out) {
                        QuoteResponse response = coupon.apply(req);
                        if (response == null) {
                            out.onError(Status.INVALID_ARGUMENT.withDescription("user_id is required").asRuntimeException());
                            return;
                        }
                        out.onNext(response);
                        out.onCompleted();
                    }
                }).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        return new GrpcCouponQuotePort(channel, deadlineMillis);
    }

    private static CouponQuotePort httpCoupon(CouponServiceClient.Quote quote) {
        CouponServiceClient feign = mock(CouponServiceClient.class);
        when(feign.quote(anyLong(), anyString(), any())).thenReturn(quote);
        return new FeignCouponQuotePort(feign);
    }

    @Test
    @DisplayName("🔴 동등성 — 적용됐을 때: HTTP 와 gRPC 의 견적이 끝자리까지 같다")
    void appliedQuoteIsTheSameOverBothTransports() throws Exception {
        CouponServiceClient.Quote answer = new CouponServiceClient.Quote(
                new BigDecimal("53.97"), new BigDecimal("6.00"), "");

        var overHttp = httpCoupon(answer).quote(7L, "WELCOME10", cart());
        var overGrpc = grpcCoupon(req -> CouponQuoteMapping.toProto(
                answer.totalAfterDiscount(), answer.discountAmount(), answer.message()), 3000)
                .quote(7L, "WELCOME10", cart());

        assertThat(overGrpc).isEqualTo(overHttp);
        assertThat(overGrpc.applied()).isTrue();
        // 🔴 끝자리 — 6.00 이 6 으로 줄어들면 주문 총액이 1원씩 어긋난다(문자열로 나르는 까닭)
        // [JA] 🔴 端数 — 6.00 が 6 に縮むと注文総額がずれる(文字列で運ぶ理由)
        assertThat(overGrpc.discountAmount().toPlainString()).isEqualTo("6.00");
        assertThat(overGrpc.totalAfterDiscount().toPlainString()).isEqualTo("53.97");
    }

    @Test
    @DisplayName("🔴 coupon 이 받는 장바구니 — 계산이 읽는 것(총액 · 상품 id · 단가 · 수량)이 그대로 간다")
    void theCartTheCouponSeesCarriesWhatTheQuoteReads() throws Exception {
        AtomicReference<QuoteRequest> seen = new AtomicReference<>();
        grpcCoupon(req -> {
            seen.set(req);
            return CouponQuoteMapping.toProto(new BigDecimal("53.97"), new BigDecimal("6.00"), "");
        }, 3000).quote(7L, "WELCOME10", cart());

        QuoteRequest request = seen.get();
        assertThat(request.getUserId()).isEqualTo(7L);
        assertThat(request.getCouponName()).isEqualTo("WELCOME10");
        assertThat(request.getCart().getTotal()).isEqualTo("59.97");
        assertThat(request.getCart().getLinesList()).extracting("productId", "price", "qty")
                .containsExactly(org.assertj.core.groups.Tuple.tuple("10", "19.99", 3),
                        org.assertj.core.groups.Tuple.tuple("11", "0.01", 1));

        // 서버 쪽 변환을 지나도 계산이 읽는 값이 같다(coupon 의 CouponService.quote 가 받는 그 장바구니)
        // [JA] サーバー側の変換を通しても計算が読む値は同じ(coupon の CouponService.quote が受け取るカート)
        CartDto rebuilt = CouponQuoteMapping.cartOf(request);
        assertThat(rebuilt.getCartTotal()).isEqualByComparingTo("59.97");
        assertThat(rebuilt.getProducts()).extracting(CartProductDto::getProductId).containsExactly("10", "11");
        assertThat(rebuilt.getProducts().get(0).getPrice()).isEqualByComparingTo("19.99");
        assertThat(rebuilt.getProducts().get(0).getQty()).isEqualTo(3);
    }

    @Test
    @DisplayName("🔴 동등성 — 적용되지 않았을 때: 사유가 오류가 아니라 결과로 온다(주문 거절 문구가 같다)")
    void rejectionIsTheSameOverBothTransports() throws Exception {
        CouponServiceClient.Quote answer = new CouponServiceClient.Quote(null, null, "사용 기간이 지난 쿠폰입니다.");

        var overHttp = httpCoupon(answer).quote(7L, "OLD", cart());
        var overGrpc = grpcCoupon(req -> CouponQuoteMapping.toProto(null, null, "사용 기간이 지난 쿠폰입니다."), 3000)
                .quote(7L, "OLD", cart());

        assertThat(overGrpc).isEqualTo(overHttp);
        assertThat(overGrpc.applied()).isFalse();
        // 금액 없음은 null 로 온다(빈 문자열이 0 으로 읽히면 "공짜" 가 된다)
        // [JA] 金額なしは null で来る(空文字列が 0 と読まれると「無料」になる)
        assertThat(overGrpc.totalAfterDiscount()).isNull();
        assertThat(overGrpc.discountAmount()).isNull();
        assertThat(overGrpc.message()).isEqualTo("사용 기간이 지난 쿠폰입니다.");
    }

    /**
     * 기한은 <b>서버로 전파된다</b> — coupon 은 order 가 포기한 호출을 안다(Context 취소). 제약 있는 쿠폰의 견적은 catalog 왕복을
     * 더하므로, 쓰이지 않을 계산을 시작하지 않는 것이 값이 있다. HTTP 의 읽기 제한은 클라이언트만 포기하고 서버는 끝까지 일한다.
     */
    // [JA] 期限はサーバーへ伝わる — coupon は order が諦めた呼び出しを知る(Context の取り消し)。HTTP の読み取り制限は
    //      クライアントだけが諦め、サーバーは最後まで働く。
    @Test
    @DisplayName("🔴 기한이 지나면 DEADLINE_EXCEEDED 로 던지고, coupon 쪽 호출도 취소된다(기한 전파)")
    void deadlinePropagates() throws Exception {
        CountDownLatch cancelled = new CountDownLatch(1);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .addService(new CouponQuoteGrpc.CouponQuoteImplBase() {
                    @Override
                    public void quote(QuoteRequest req, StreamObserver<QuoteResponse> out) {
                        // 느린 coupon — 응답하지 않고, 호출이 취소되는지만 본다
                        // [JA] 遅い coupon — 応答せず、呼び出しが取り消されるかだけを見る
                        Context.current().addListener(ctx -> cancelled.countDown(), Runnable::run);
                    }
                }).build().start();
        channel = InProcessChannelBuilder.forName(name).build();

        // 기한은 서버 메서드가 시작될 만큼 준다 — 시작 전에 끝나면 리스너가 등록되지 않아 아무리 기다려도 통지가 없다
        // (100ms 는 병렬 실행 부하에서 거듭 실패했고, 1ms 로 줄이면 단독으로도 재현된다).
        // [JA] 期限はサーバーメソッドが始まるだけの長さにする — 始まる前に切れるとリスナーが登録されず、いくら待っても通知は来ない。
        assertThatThrownBy(() -> new GrpcCouponQuotePort(channel, 3000).quote(7L, "WELCOME10", cart()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED));
        // 취소 통지는 서버 스레드에서 온다 — 전체 실행 부하에서는 몇 초 늦는다(order 의 재고 예약 쪽 같은 시험이
        // 2초 대기라 간헐 실패했다 '알려진 불안정'). 기다리는 시간을 늘려도 검사는 약해지지 않는다.
        // [JA] キャンセル通知はサーバースレッドから来る — 全体実行の負荷では数秒遅れる。待ち時間を延ばしても検査は弱くならない。
        assertThat(cancelled.await(15, TimeUnit.SECONDS)).as("coupon 쪽 Context 가 기한으로 취소된다").isTrue();
    }

    @Test
    @DisplayName("거절(INVALID_ARGUMENT)은 상태 코드를 가진 채 던진다 — 부르는 쪽이 주문을 거절한다")
    void rejectionsKeepTheirStatus() throws Exception {
        GrpcCouponQuotePort port = grpcCoupon(req -> null, 3000);

        assertThatThrownBy(() -> port.quote(7L, "WELCOME10", cart()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
    }

    @Test
    @DisplayName("전송 스위치 — http(기본) · grpc, 그 밖의 값은 기동을 멈춘다(오타가 조용히 http 가 되지 않게)")
    @SuppressWarnings("unchecked")
    void transportSwitch() throws Exception {
        var config = new CouponQuoteTransportConfig();
        CouponServiceClient feign = mock(CouponServiceClient.class);
        ObjectProvider<ManagedChannel> channels = mock(ObjectProvider.class);
        channel = InProcessChannelBuilder.forName("unused").build();
        when(channels.getObject()).thenReturn(channel);

        CouponQuotePort http = config.couponQuotePort(feign, "http", channels, 3000, null);
        CouponQuotePort grpc = config.couponQuotePort(feign, " GRPC ", channels, 3000, null);
        assertThat(http.transport()).isEqualTo("http");
        assertThat(grpc.transport()).isEqualTo("grpc");
        assertThatThrownBy(() -> config.couponQuotePort(feign, "grcp", channels, 3000, null))
                .isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verify(channels, org.mockito.Mockito.times(1)).getObject();   // http 면 채널을 만들지 않는다
        // [JA] http ならチャネルを作らない

        // gRPC 경로는 서킷 브레이커 프록시 뒤에 있다(docs/66 §11-7 ① — order-coupon-grpc). http 는 Feign 클라이언트가
        // 이미 브레이커 뒤라 다시 감싸지 않는다.
        // [JA] gRPC の経路はサーキットブレーカーのプロキシの後ろにある。http は Feign クライアントが既にブレーカーの
        //      後ろなので二重に包まない。
        assertThat(java.lang.reflect.Proxy.isProxyClass(grpc.getClass()))
                .as("gRPC 포트가 브레이커로 감싸이지 않았다 — coupon 가 아픈 동안 주문마다 기한만큼 기다린다").isTrue();
        assertThat(http).isInstanceOf(FeignCouponQuotePort.class);

        // 이름 다시 풀기는 **grpc 일 때만** 만들어야 한다 — http 에서도 만들면 쓰지도 않을 채널을 깨우고 Netty 스레드가 뜬다
        // (docs/66 §11-9). 조건이 사라지면 여기가 운다.
        // [JA] 名前の引き直しは grpc のときだけ作る — http でも作ると使わないチャネルを起こし、Netty のスレッドが立つ。
        var rediscover = CouponQuoteTransportConfig.class.getMethod("couponQuoteRediscover", ManagedChannel.class, long.class);
        var onProperty = rediscover
                .getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(onProperty).as("couponQuoteRediscover 에 @ConditionalOnProperty 가 없다").isNotNull();
        assertThat(onProperty.name()).containsExactly("coupon.rpc.transport");
        assertThat(onProperty.havingValue()).isEqualTo("grpc");

        // 끈 값(0)이면 티커를 만들지 않는다 — 닫아도 아무 일이 없다.
        // [JA] 0 ならティッカーを作らない。
        config.couponQuoteRediscover(channel, 0).close();
    }
}
