package com.project.coupon_service.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.SmartLifecycle;

import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;
import com.project.common.grpc.GrpcTls;
import com.project.common.grpc.coupon.v1.Cart;
import com.project.common.grpc.coupon.v1.CouponQuoteGrpc;
import com.project.common.grpc.coupon.v1.Line;
import com.project.common.grpc.coupon.v1.QuoteRequest;
import com.project.common.grpc.coupon.v1.QuoteResponse;
import com.project.common.security.InternalCallerFilter;
import com.project.common.security.TestPki;
import com.project.coupon_service.dto.response.CouponResponse;
import com.project.coupon_service.service.CouponService;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.micrometer.observation.ObservationRegistry;

/**
 * 쿠폰 견적 gRPC 서버 — 운영과 같은 조립({@link CouponQuoteGrpcServerConfig})을 <b>실제 Netty · TLS</b> 위에 띄워 본다(docs/66 §11).
 *
 * <p>확인하는 것: ① HTTP 입구와 같은 서비스 메서드에 닿고 장바구니 · 금액이 끝자리까지 오간다 ② "적용되지 않았다" 는 오류가 아니다
 * ③ 잘못된 요청은 INVALID_ARGUMENT, 그 밖의 실패는 INTERNAL(내부 메시지 없이) ④ 경로 규칙이 걸린다(order-service 만)
 * ⑤ enforce 인데 TLS 가 없으면 서버를 띄우지 않는다.
 */
// [JA] クーポン見積 gRPC サーバー — 本番と同じ組み立てを実際の Netty · TLS の上で起動して確かめる。
@DisplayName("쿠폰 견적 gRPC 서버 (Netty · mTLS)")
class CouponQuoteGrpcServerTest {

    static Path dir;
    static String ca;
    static String couponStore;
    static String orderStore;
    static String cartStore;

    private final CouponService couponService = mock(CouponService.class);
    private SmartLifecycle lifecycle;
    private ManagedChannel channel;

    @BeforeAll
    static void pki() throws Exception {
        dir = Files.createTempDirectory("coupon-grpc");
        TestPki pki = new TestPki(dir);
        ca = pki.ca("ca", "internal-ca").toString();
        couponStore = pki.identity("ca", "coupon", "coupon-service").toString();
        orderStore = pki.identity("ca", "order", "order-service").toString();
        cartStore = pki.identity("ca", "cart", "cart-service").toString();
    }

    @AfterEach
    void stop() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        if (lifecycle != null) {
            lifecycle.stop();
        }
    }

    /** 운영 조립 그대로 — enforce, 경로 규칙은 ConfigMap 과 같은 모양. */
    private int startServer(String keyStore, String caPath) throws Exception {
        InternalCallerFilter policy = new InternalCallerFilter(InternalCallerFilter.Mode.ENFORCE,
                new TestPki(dir).read(Path.of(ca)), Set.of(), List.of(),
                List.of(new InternalCallerFilter.PathRule("/ecommerce.coupon.v1.CouponQuote/", Set.of("order-service"))),
                InternalCallerFilter.Mode.ENFORCE);
        CouponQuoteGrpcServerConfig config = new CouponQuoteGrpcServerConfig();
        lifecycle = config.couponQuoteGrpcServer(config.couponQuoteGrpcService(couponService),
                new FilterRegistrationBean<>(policy), ObservationRegistry.NOOP, 0, keyStore, TestPki.PASSWORD,
                caPath, "enforce");
        lifecycle.start();
        return ((com.project.common.grpc.GrpcServerLifecycle) lifecycle).port();
    }

    private CouponQuoteGrpc.CouponQuoteBlockingStub client(int port, String identity) throws Exception {
        channel = NettyChannelBuilder.forAddress("localhost", port)
                .sslContext(GrpcTls.client(identity, TestPki.PASSWORD, ca))
                .build();
        return CouponQuoteGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    private static QuoteRequest request() {
        return QuoteRequest.newBuilder().setUserId(7L).setCouponName("WELCOME10")
                .setCart(Cart.newBuilder()
                        .setTotal("59.97")
                        .addLines(Line.newBuilder().setProductId("10").setPrice("19.99").setQty(3))
                        .addLines(Line.newBuilder().setProductId("").setPrice("0.01").setQty(1)))   // 상품 id 없는 줄
                .build();
    }

    @Test
    @DisplayName("🔴 HTTP 입구와 같은 서비스 메서드에 닿는다 — 장바구니 · 금액이 끝자리까지 그대로 오간다")
    void quoteReachesTheSameServiceMethod() throws Exception {
        when(couponService.quote(anyString(), anyLong(), any())).thenReturn(CouponResponse.builder()
                .totalAfterDiscount(new BigDecimal("53.97"))
                .discountAmount(new BigDecimal("6.00"))
                .message("")
                .build());

        QuoteResponse res = client(startServer(couponStore, ca), orderStore).quote(request());

        // 🔴 끝자리 — 6.00 이 6 으로 줄어들면 주문 총액이 어긋난다
        assertThat(res.getTotalAfterDiscount()).isEqualTo("53.97");
        assertThat(res.getDiscountAmount()).isEqualTo("6.00");
        assertThat(res.getMessage()).isEmpty();

        ArgumentCaptor<CartDto> cart = ArgumentCaptor.forClass(CartDto.class);
        verify(couponService).quote(org.mockito.ArgumentMatchers.eq("WELCOME10"),
                org.mockito.ArgumentMatchers.eq(7L), cart.capture());
        assertThat(cart.getValue().getCartTotal()).isEqualByComparingTo("59.97");
        assertThat(cart.getValue().getProducts()).extracting(CartProductDto::getProductId)
                .containsExactly("10", null);   // 빈 문자열은 null 로 — 저쪽의 "상품 id 없음" 과 같은 길
        assertThat(cart.getValue().getProducts().get(0).getPrice()).isEqualByComparingTo("19.99");
        assertThat(cart.getValue().getProducts().get(0).getQty()).isEqualTo(3);
    }

    @Test
    @DisplayName("'적용되지 않았다' 는 오류가 아니다 — 사유가 message 로 오고 금액은 빈 문자열(HTTP 도 200)")
    void notAppliedIsAResultNotAnError() throws Exception {
        when(couponService.quote(anyString(), anyLong(), any()))
                .thenReturn(CouponResponse.builder().message("사용 기간이 지난 쿠폰입니다.").build());

        QuoteResponse res = client(startServer(couponStore, ca), orderStore).quote(request());

        assertThat(res.getMessage()).isEqualTo("사용 기간이 지난 쿠폰입니다.");
        assertThat(res.getTotalAfterDiscount()).isEmpty();
        assertThat(res.getDiscountAmount()).isEmpty();
    }

    @Test
    @DisplayName("잘못된 요청은 INVALID_ARGUMENT(id · 이름 · 금액 모양), 그 밖의 실패는 INTERNAL — 내부 예외 메시지는 싣지 않는다")
    void errorsAreMapped() throws Exception {
        var stub = client(startServer(couponStore, ca), orderStore);

        // 사용자 id 가 없다 — 0 은 "안 보냈다" 와 구별되지 않는다(금액이 걸린 호출이라 거절 사유로 바꾸지 않는다)
        assertThatThrownBy(() -> stub.quote(request().toBuilder().setUserId(0L).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThatThrownBy(() -> stub.quote(request().toBuilder().setCouponName("").build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        // 금액이 숫자가 아니다 — 조용히 0 으로 읽으면 "할인 0원" 이 아니라 "공짜" 가 될 수 있다
        assertThatThrownBy(() -> stub.quote(request().toBuilder()
                .setCart(request().getCart().toBuilder().setTotal("59,97")).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        org.mockito.Mockito.verifyNoInteractions(couponService);

        when(couponService.quote(anyString(), anyLong(), any()))
                .thenThrow(new IllegalStateException("could not obtain connection to coupon_db#77"));
        assertThatThrownBy(() -> stub.quote(request())).isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
            assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
            assertThat(e.getStatus().getDescription()).doesNotContain("coupon_db");
        });
    }

    @Test
    @DisplayName("🔴 경로 규칙 — 같은 CA 의 cart-service 는 PERMISSION_DENIED, 서비스 메서드에 닿지 않는다")
    void onlyOrderServiceMayCall() throws Exception {
        var stub = client(startServer(couponStore, ca), cartStore);

        assertThatThrownBy(() -> stub.quote(request())).isInstanceOfSatisfying(StatusRuntimeException.class,
                e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
        org.mockito.Mockito.verifyNoInteractions(couponService);
    }

    @Test
    @DisplayName("🔴 호출자가 이미 포기했으면 계산을 시작하지 않는다(기한 전파 — catalog 왕복을 더하지 않는다)")
    void doesNotStartWorkForAnAbandonedCall() {
        io.grpc.Context.CancellableContext cancelled = io.grpc.Context.current().withCancellation();
        cancelled.cancel(null);
        assertThat(CouponQuoteGrpcService.deadlinePassed(cancelled)).isTrue();

        assertThat(CouponQuoteGrpcService.deadlinePassed(io.grpc.Context.ROOT)).isFalse();

        var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        io.grpc.Context.CancellableContext soon = io.grpc.Context.current().withDeadlineAfter(100, TimeUnit.MILLISECONDS, scheduler);
        io.grpc.Context.CancellableContext later = io.grpc.Context.current().withDeadlineAfter(60, TimeUnit.SECONDS, scheduler);
        try {
            assertThat(CouponQuoteGrpcService.deadlinePassed(soon)).as("남은 기한이 응답 여유(200ms)도 안 된다").isTrue();
            assertThat(CouponQuoteGrpcService.deadlinePassed(later)).isFalse();
        } finally {
            soon.cancel(null);
            later.cancel(null);
            scheduler.shutdownNow();
        }
    }

    @Test
    @DisplayName("enforce 인데 TLS 키스토어가 없으면 서버를 띄우지 않는다 — coupon 은 계속 뜨고 HTTP 입구는 그대로")
    void enforceWithoutTlsDoesNotStart() throws Exception {
        int port = startServer("", ca);

        assertThat(port).isEqualTo(-1);
        assertThat(lifecycle.isRunning()).isTrue();   // 컨텍스트 기동을 막지 않는다
        assertThat(new File(ca)).exists();
    }
}
