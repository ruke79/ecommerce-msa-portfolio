package com.project.order_service.coupon;

import java.util.Locale;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import com.project.common.grpc.GrpcClientChannels;
import com.project.common.grpc.GrpcTls;
import com.project.common.grpc.GrpcUpstreamFailures;
import com.project.order_service.client.CouponServiceClient;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcClientInterceptor;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 쿠폰 견적 전송 스위치 — {@code coupon.rpc.transport}(COUPON_RPC_TRANSPORT) = {@code http}(기본) | {@code grpc} (docs/66 §11).
 *
 * <p>되돌리기는 설정 하나다: ConfigMap 의 값을 http 로 바꾸고 {@code ops/28 --config-only}. 두 전송은 coupon 의 같은 서비스
 * 메서드에 닿으므로 깎이는 금액 · 거절 사유가 바뀌지 않는다.
 *
 * <p>gRPC 채널은 grpc 일 때만 만든다(http 면 Netty 스레드도 열지 않는다). 채널은 오래 쓰는 객체다 — 호출마다 만들지 않고, HTTP/2
 * 연결 하나 위에 호출을 다중화한다. 컨텍스트가 닫히면 {@code shutdown} 으로 닫는다.
 *
 * <p>재고 예약 채널({@code stockReservationChannel})과 <b>따로</b> 둔다 — 대상 서비스가 다르고(서버 인증서의 dnsNames 도 다르다),
 * 하나를 되돌릴 때 다른 하나가 함께 바뀌면 안 된다.
 */
// [JA] クーポン見積の伝送スイッチ — coupon.rpc.transport = http(既定) | grpc。戻すのは設定ひとつ(ConfigMap を http にして
//      ops/28 --config-only)。gRPC チャネルは grpc のときだけ作り、在庫予約のチャネルとは別に持つ(宛先も証明書の dnsNames も違う)。
@Slf4j
@Configuration
public class CouponQuoteTransportConfig {

    @Bean
    public CouponQuotePort couponQuotePort(CouponServiceClient coupon,
            @Value("${coupon.rpc.transport:http}") String transport,
            @Qualifier("couponQuoteChannel") ObjectProvider<ManagedChannel> channel,
            @Value("${coupon.grpc.deadline-ms:3000}") long deadlineMillis,
            @Autowired(required = false) MeterRegistry meters) {
        String t = transport == null ? "http" : transport.trim().toLowerCase(Locale.ROOT);
        switch (t) {
            case "grpc" -> {
                log.info("쿠폰 견적 전송: grpc (기한 {}ms)", deadlineMillis);
                return GrpcUpstreamFailures.withBreaker(CouponQuotePort.class,
                        new GrpcCouponQuotePort(channel.getObject(), deadlineMillis), "order-coupon-grpc", meters);
            }
            case "http" -> {
                log.info("쿠폰 견적 전송: http");
                return new FeignCouponQuotePort(coupon);
            }
            default -> throw new IllegalStateException("coupon.rpc.transport 는 http · grpc 중 하나여야 한다: " + transport);
        }
    }

    /**
     * coupon 으로 가는 gRPC 채널. {@link ObjectProvider} 로 받으므로 http 면 만들어지지 않는다(프로토타입이 아니라 싱글턴 —
     * 한 번 만들면 계속 쓴다).
     */
    // [JA] coupon へ行く gRPC チャネル。ObjectProvider で受け取るので http なら作られない(プロトタイプではなくシングルトン)。
    @Bean(destroyMethod = "shutdown")
    @Lazy
    public ManagedChannel couponQuoteChannel(ObservationRegistry observations,
            @Value("${coupon.grpc.target:dns:///localhost:9095}") String target,
            @Value("${coupon.grpc.tls.key-store:${javax.net.ssl.keyStore:}}") String keyStore,
            @Value("${coupon.grpc.tls.key-store-password:${javax.net.ssl.keyStorePassword:}}") String keyStorePassword,
            @Value("${internal-auth.ca-cert:${LOCAL_CACERT_PATH:}}") String ca) throws Exception {
        NettyChannelBuilder builder = GrpcClientChannels.balanced(target)
                .intercept(new ObservationGrpcClientInterceptor(observations));
        boolean tls = GrpcTls.configured(keyStore, ca);
        if (tls) {
            builder.sslContext(GrpcTls.client(keyStore, keyStorePassword, ca));
        } else {
            // 평문 — 로컬 개발. 운영(coupon 이 enforce)에서 이리로 오면 모든 호출이 UNAUTHENTICATED 로 거절된다(로그에 남는다).
            // [JA] 平文 — ローカル開発。本番(coupon が enforce)でここに来ると、すべての呼び出しが UNAUTHENTICATED で拒否される(ログに残る)。
            log.warn("쿠폰 견적 gRPC 채널이 평문이다 — TLS 키스토어/CA 가 없다(keyStore={}, ca={})", keyStore, ca);
            builder.usePlaintext();
        }
        log.info("쿠폰 견적 gRPC 채널: target={} tls={} 정책={}", target, tls, GrpcClientChannels.POLICY);
        return builder.build();
    }

    /**
     * 이름 다시 풀기 — 전송이 grpc 일 때만 만든다. 없으면 HPA 가 늘린 파드가 트래픽을 받지 못한다
     * ({@link GrpcClientChannels#rediscover} 의 설명).
     */
    // [JA] 名前の引き直し — 伝送が grpc のときだけ作る。無いと HPA が増やしたポッドはトラフィックを受け取らない。
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "coupon.rpc.transport", havingValue = "grpc")
    public AutoCloseable couponQuoteRediscover(@Qualifier("couponQuoteChannel") ManagedChannel channel,
            @Value("${coupon.grpc.refresh-ms:60000}") long refreshMillis) {
        return GrpcClientChannels.rediscover(channel, refreshMillis, "쿠폰 견적");
    }
}
